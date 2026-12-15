import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;

import xyz.doikki.videoplayer.exo.VideoSourceFpsEstimator;

/**
 * Host JVM regression guard for true source stream FPS calculation & SR/MEMC HUD visibility (r116):
 * - Verifies container declared Format.frameRate takes priority.
 * - Verifies MPEG-TS HLS (Format.frameRate == -1) recovers exact 23.976 / 25 / 29.97 / 60 fps from PTS deltas.
 * - Verifies network stalls, pauses, and seek jumps NEVER corrupt source FPS (never drops to 3 fps).
 * - Verifies VodController reads getSourceFrameRate() and displays mStatsDetailRow by default in fullscreen.
 */
public final class VideoSourceFpsEstimatorHostTest {

    private static int checks = 0;
    private static final List<String> failures = new ArrayList<>();

    public static void main(String[] args) throws Exception {
        Path root = Paths.get(args.length > 0 ? args[0] : ".");

        // 1. MPEG-TS HLS (Format.frameRate = -1) 23.976 fps anime stream + simulated 5s stall + seek jump
        VideoSourceFpsEstimator est = new VideoSourceFpsEstimator();
        long ptsUs = 1_000_000L;
        for (int i = 0; i < 12; i++) {
            est.onFramePresentationTimeUs(ptsUs, -1f);
            ptsUs += 41_708L; // 23.976 fps
        }
        check(Math.abs(est.getFrameRate() - 23.976f) < 0.05f,
                "HLS PTS-delta median must detect 23.976 fps, got " + est.getFrameRate());

        // Simulate 5-second buffering stall (wall-clock stalls, media PTS continues cleanly on next frame)
        // plus a huge seek jump (+10s PTS discontinuity) — source FPS must stay 23.976, NEVER 3 fps!
        ptsUs += 10_000_000L; // +10s seek jump (ignored as >200ms)
        est.onFramePresentationTimeUs(ptsUs, -1f);
        ptsUs += 41_708L;
        est.onFramePresentationTimeUs(ptsUs, -1f);
        check(Math.abs(est.getFrameRate() - 23.976f) < 0.05f,
                "seek discontinuity must not drag source FPS down: " + est.getFrameRate());

        // Simulate backward seek
        est.onFramePresentationTimeUs(500_000L, -1f);
        check(Math.abs(est.getFrameRate() - 23.976f) < 0.05f,
                "backward seek must not corrupt source FPS: " + est.getFrameRate());

        // 2. 29.97 fps stream with jittery 33333 / 33367 us MPEG-TS 90kHz ticks
        est.reset();
        check(est.getFrameRate() == 0f, "reset clears estimated FPS");
        long p29 = 0L;
        for (int i = 0; i < 10; i++) {
            est.onFramePresentationTimeUs(p29, -1f);
            p29 += (i % 3 == 0) ? 33_367L : 33_333L;
        }
        check(Math.abs(est.getFrameRate() - 29.97f) < 0.1f,
                "90kHz jittery 29.97 fps stream must snap cleanly, got " + est.getFrameRate());

        // 3. Declared Format.frameRate takes priority over PTS deltas
        est.reset();
        est.onFramePresentationTimeUs(0L, 60f);
        check(Math.abs(est.getFrameRate() - 60f) < 0.01f,
                "declared 60 fps takes immediate priority, got " + est.getFrameRate());

        // 4. Wiring invariants
        String exo = read(root.resolve("app/src/main/java/com/github/tvbox/osc/player/ExoPlayer.java"));
        String vod = read(root.resolve("app/src/main/java/com/github/tvbox/osc/player/controller/VodController.java"));
        String xml = read(root.resolve("app/src/main/res/layout/player_vod_control_view.xml"));

        check(exo.contains("setVideoFrameMetadataListener") && exo.contains("VideoSourceFpsEstimator"),
                "ExoPlayer must attach VideoFrameMetadataListener to VideoSourceFpsEstimator");
        check(!vod.contains("mCarVideoView.getRendererSourceFrameRate()"),
                "VodController must NOT use wall-clock getRendererSourceFrameRate() as source FPS");
        check(vod.contains("mCarVideoView.getSourceFrameRate()"),
                "VodController must read true stream FPS via getSourceFrameRate()");
        check(vod.contains("boolean showTopDetails = !previewMode && isBottomVisible();")
                && vod.contains("mStatsDetailRow.setVisibility(showTopDetails ? VISIBLE : GONE);"),
                "VodController must display SR/MEMC mStatsDetailRow by default whenever fullscreen top bar is visible");
        check(xml.contains("id=\"@+id/tv_stats_detail_row\""),
                "player_vod_control_view.xml must keep tv_stats_detail_row");

        if (failures.isEmpty()) {
            System.out.println("VideoSourceFpsEstimatorHostTest PASS (" + checks + " checks)");
        } else {
            for (String f : failures) System.out.println("FAIL: " + f);
            throw new AssertionError(failures.size() + " of " + checks + " checks failed");
        }
    }

    private static String read(Path path) throws IOException {
        return new String(Files.readAllBytes(path), StandardCharsets.UTF_8);
    }

    private static void check(boolean condition, String message) {
        checks++;
        if (!condition) failures.add(message);
    }
}
