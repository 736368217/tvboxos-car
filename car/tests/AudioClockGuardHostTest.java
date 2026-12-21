import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;

import xyz.doikki.videoplayer.exo.AudioClockGuard;

/**
 * Host regression test for r124:
 * 1) AudioClockGuard protects against B01 SA8295P AudioTrack 4.80s backward/stall clock drops
 *    while preserving healthy passthrough, pause/resume, seek/flush, speed changes, real audio
 *    starvation capping, and spontaneous raw clock recovery.
 * 2) Source invariants for GuardedAudioSink wiring, playback-page HLS prefetch toggle, and
 *    R2 publish_r2.ps1 readable notes.
 */
public final class AudioClockGuardHostTest {

    private static int checks = 0;
    private static final List<String> failures = new ArrayList<>();

    public static void main(String[] args) throws Exception {
        testHealthyPassthrough();
        testHarmlessPollJitterDoesNotEngage();
        testB01FourPointEightSecondCrossFadeDrop();
        testStalledRawClockExcessLead();
        testRealAudioStarvationCapsVideoClock();
        testPauseResumeAndSeekReset();
        testPlaybackSpeedAndRecovery();

        Path root = Paths.get(args.length > 0 ? args[0] : ".");
        testSourceWiring(root);

        if (failures.isEmpty()) {
            System.out.println("AudioClockGuardHostTest PASS (" + checks + " checks)");
        } else {
            for (String f : failures) System.out.println("FAIL: " + f);
            throw new AssertionError(failures.size() + " of " + checks + " checks failed");
        }
    }

    private static void testHealthyPassthrough() {
        List<String> logs = new ArrayList<>();
        AudioClockGuard guard = new AudioClockGuard(logs::add);
        long wall = 10_000_000L;
        guard.onPlay(wall);
        for (int i = 0; i < 200; i++) {
            long t = i * 20_000L;
            if (i % 2 == 0) {
                guard.onBufferAccepted(t + 320_000L, wall + t);
            }
            long raw = t;
            long out = guard.filterPositionUs(raw, wall + t, false);
            check(out == raw, "healthy sample " + i + " should pass through unchanged");
        }
        check(!guard.isCompensating(), "healthy playback must not engage guard");
        check(logs.isEmpty(), "healthy playback must emit zero guard logs");
    }

    private static void testHarmlessPollJitterDoesNotEngage() {
        List<String> logs = new ArrayList<>();
        AudioClockGuard guard = new AudioClockGuard(logs::add);
        long wall = 10_000_000L;
        guard.onPlay(wall);
        for (int i = 0; i <= 600; i++) { // 12s
            long t = i * 20_000L;
            if (i % 2 == 0) guard.onBufferAccepted(t + 260_000L, wall + t);
            // Simulate MuMu/HAL 10s AudioTimestamp re-poll dipping backwards by 130ms
            long raw = (i >= 500) ? (t - 130_000L) : t;
            guard.filterPositionUs(raw, wall + t, false);
        }
        check(!guard.isCompensating(), "harmless 130ms timestamp poll jitter must not engage guard");
        check(logs.isEmpty(), "harmless 130ms poll jitter must emit zero guard logs");
    }

    /**
     * Reproduces exact B01 2026-12-21 r122/r123 trace:
     * - 0.00s..4.80s: raw AudioTrack position advances cleanly at 1.0x (lead ~320ms)
     * - 4.80s..5.80s: AudioTrackPositionTracker mode-switch 1s crossfade ramps rawPos backwards from 4.80s to 1.00s
     * - 5.80s..20.00s: rawPos advances at 1.0x but permanently 4.80s behind real audio
     * - handleBuffer() keeps accepting PCM every 40ms throughout
     */
    private static void testB01FourPointEightSecondCrossFadeDrop() {
        List<String> logs = new ArrayList<>();
        AudioClockGuard guard = new AudioClockGuard(logs::add);
        long wall0 = 100_000_000L;
        guard.onPlay(wall0);

        long prevOut = -1L;
        long maxFreezeStepUs = 0L;
        long maxDesyncUs = 0L;

        for (int step = 0; step <= 1000; step++) { // 0..20.00s in 20ms steps
            long tUs = step * 20_000L;
            long nowWall = wall0 + tUs;
            if (step % 2 == 0) {
                guard.onBufferAccepted(tUs + 320_000L, nowWall);
            }
            long rawPos;
            if (tUs < 4_800_000L) {
                rawPos = tUs;
            } else if (tUs < 5_800_000L) {
                long elapsed = tUs - 4_800_000L;
                long ramp = (elapsed * 1000L) / 1_000_000L;
                long newModePos = elapsed; // jumped back to 0 at t=4.80s
                rawPos = (newModePos * ramp + tUs * (1000L - ramp)) / 1000L;
            } else {
                rawPos = tUs - 4_800_000L;
            }

            long out = guard.filterPositionUs(rawPos, nowWall, false);
            if (prevOut >= 0) {
                check(out >= prevOut, "output clock must remain monotonic at step=" + step);
                if (out == prevOut) {
                    maxFreezeStepUs += 20_000L;
                } else {
                    maxFreezeStepUs = 0L;
                }
                check(maxFreezeStepUs < 100_000L, "video clock must never freeze at step=" + step);
            }
            long desync = Math.abs(out - tUs);
            if (desync > maxDesyncUs) maxDesyncUs = desync;
            prevOut = out;
        }
        check(guard.isCompensating(), "B01 4.8s drop must engage clock guard");
        check(maxDesyncUs <= 120_000L, "A/V desync must stay <=120ms (actual=" + (maxDesyncUs / 1000L) + "ms)");
        check(!logs.isEmpty() && logs.get(0).contains("audio_clock_guard_engaged"),
                "must log audio_clock_guard_engaged");
    }

    private static void testStalledRawClockExcessLead() {
        List<String> logs = new ArrayList<>();
        AudioClockGuard guard = new AudioClockGuard(logs::add);
        long wall0 = 50_000_000L;
        guard.onPlay(wall0);
        for (int step = 0; step <= 400; step++) { // 8 seconds
            long tUs = step * 20_000L;
            long nowWall = wall0 + tUs;
            if (step % 2 == 0) guard.onBufferAccepted(tUs + 320_000L, nowWall);
            long rawPos = Math.min(tUs, 4_000_000L); // stalls flat at 4.00s without going backwards
            long out = guard.filterPositionUs(rawPos, nowWall, false);
            if (tUs >= 6_000_000L) {
                check(Math.abs(out - tUs) <= 350_000L, "stalled raw clock compensated near real time at t=" + tUs);
            }
        }
        check(guard.isCompensating(), "stalled raw clock with flowing audio must engage excess_lead guard");
        check(logs.stream().anyMatch(s -> s.contains("reason=excess_lead")), "must report reason=excess_lead");
    }

    private static void testRealAudioStarvationCapsVideoClock() {
        AudioClockGuard guard = new AudioClockGuard(null);
        long wall0 = 20_000_000L;
        guard.onPlay(wall0);
        // Play 2s, trigger guard via backward drop at 2s, then stop feeding audio at 2.5s.
        for (int step = 0; step <= 250; step++) {
            long tUs = step * 20_000L;
            long nowWall = wall0 + tUs;
            if (tUs <= 2_500_000L && step % 2 == 0) {
                guard.onBufferAccepted(tUs + 320_000L, nowWall);
            }
            long rawPos = tUs < 2_000_000L ? tUs : 500_000L;
            long out = guard.filterPositionUs(rawPos, nowWall, false);
            if (tUs >= 3_500_000L) {
                check(out <= 2_820_000L, "real audio starvation must cap clock at lastAcceptedPtsUs (out=" + out + ")");
            }
        }
    }

    private static void testPauseResumeAndSeekReset() {
        AudioClockGuard guard = new AudioClockGuard(null);
        long wall = 10_000_000L;
        guard.onPlay(wall);
        for (int i = 0; i <= 100; i++) {
            long t = i * 20_000L;
            if (i % 2 == 0) guard.onBufferAccepted(t + 320_000L, wall + t);
            guard.filterPositionUs(t, wall + t, false);
        }
        // Engage compensation at t=2.02s
        long tEng = 2_020_000L;
        guard.onBufferAccepted(tEng + 320_000L, wall + tEng);
        long beforePause = guard.filterPositionUs(100_000L, wall + tEng, false);
        check(guard.isCompensating(), "engaged before pause");

        // Pause for 5 full seconds
        guard.onPause(wall + tEng + 20_000L);
        long duringPause = guard.filterPositionUs(100_000L, wall + tEng + 2_000_000L, false);
        check(Math.abs(duringPause - beforePause) <= 30_000L, "clock must stay frozen during pause");

        // Resume at +5s: must NOT jump ahead by 5s!
        long resumeWall = wall + tEng + 5_000_000L;
        guard.onPlay(resumeWall);
        long rightAfterResume = guard.filterPositionUs(100_000L, resumeWall + 20_000L, false);
        check(Math.abs(rightAfterResume - duringPause) <= 50_000L,
                "resuming after 5s pause must not jump ahead by pause duration");

        // Flush/seek resets guard completely
        guard.onFlush();
        check(!guard.isCompensating(), "flush must reset compensating state");
    }

    private static void testPlaybackSpeedAndRecovery() {
        List<String> logs = new ArrayList<>();
        AudioClockGuard guard = new AudioClockGuard(logs::add);
        long wall0 = 30_000_000L;
        guard.onPlaybackSpeed(1.6f, wall0);
        guard.onPlay(wall0);

        for (int step = 0; step <= 200; step++) { // 4.0s wall = 6.4s media at 1.6x
            long wallDelta = step * 20_000L;
            long mediaUs = Math.round(wallDelta * 1.6);
            long nowWall = wall0 + wallDelta;
            if (step % 2 == 0) guard.onBufferAccepted(mediaUs + 320_000L, nowWall);
            long raw;
            if (wallDelta < 1_000_000L) {
                raw = mediaUs;
            } else if (wallDelta < 2_500_000L) {
                raw = mediaUs - 1_500_000L; // broken for 1.5s
            } else {
                raw = mediaUs; // spontaneously recovers!
            }
            long out = guard.filterPositionUs(raw, nowWall, false);
            check(Math.abs(out - mediaUs) <= 120_000L, "1.6x clock stays synced at step=" + step);
        }
        check(!guard.isCompensating(), "must exit compensating after raw clock recovers for 500ms");
        check(logs.stream().anyMatch(s -> s.contains("audio_clock_guard_recovered")), "must log recovery");
    }

    private static void testSourceWiring(Path root) throws Exception {
        String exo = read(root.resolve("app/src/main/java/com/github/tvbox/osc/player/ExoPlayer.java"));
        check(exo.contains("GuardedAudioSink"), "ExoPlayer must wrap DefaultAudioSink with GuardedAudioSink");
        check(exo.contains("echo-exo-diag video_stall"), "ExoPlayer must include video_stall watchdog");
        check(exo.contains("HawkConfig.HLS_PREFETCH_ENABLED"), "ExoPlayer must sync HLS_PREFETCH_ENABLED");

        String helper = read(root.resolve("player/src/main/java/xyz/doikki/videoplayer/exo/ExoMediaSourceHelper.java"));
        check(helper.contains("setHlsPrefetchEnabled") && helper.contains("isHlsPrefetchEnabled"),
                "ExoMediaSourceHelper must expose HLS prefetch toggle");

        String vod = read(root.resolve("app/src/main/java/com/github/tvbox/osc/player/controller/VodController.java"));
        String xml = read(root.resolve("app/src/main/res/layout/player_vod_control_view.xml"));
        check(xml.contains("android:id=\"@+id/play_hls_prefetch\""), "playback layout must expose play_hls_prefetch toggle");
        check(vod.contains("play_hls_prefetch") && vod.contains("toggleHlsPrefetch"),
                "VodController must wire play_hls_prefetch toggle");

        String r2Script = read(root.resolve("tools/publish_r2.ps1"));
        check(r2Script.contains("notes       = $resolvedNotes"), "publish_r2.ps1 must write resolved update notes");
        check(r2Script.contains("$NotesFile"), "publish_r2.ps1 must support -NotesFile for UTF-8 multi-line notes");
    }

    private static String read(Path path) throws Exception {
        return new String(Files.readAllBytes(path), StandardCharsets.UTF_8);
    }

    private static void check(boolean cond, String msg) {
        checks++;
        if (!cond) failures.add(msg);
    }
}
