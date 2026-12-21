package xyz.doikki.videoplayer.exo;

import com.google.android.exoplayer2.C;
import com.google.android.exoplayer2.audio.AudioSink;

/**
 * Guards ExoPlayer's audio-driven master MediaClock against AudioTrack HAL timestamp/latency bugs
 * observed on Leapmotor B01 (SA8295P / Android 12L).
 *
 * <p>Real-car r122/r123 telemetry proved that after ~4.80 s of playback on every AudioTrack start,
 * {@code AudioTrackPositionTracker} can drop its reported position backwards by ~4.80 s (just below
 * ExoPlayer's 5.0 s {@code MAX_AUDIO_TIMESTAMP_OFFSET_US} sanity limit). Because
 * {@code MediaCodecAudioRenderer} clamps {@code currentPositionUs = Math.max(prev, raw)}, the master
 * clock freezes for 4.80 s, stalling video completely while AudioTrack continues consuming PCM at 1x,
 * and then leaves video permanently 4.80 s behind audio with {@code dropped=0}.</p>
 *
 * <p>Physical invariant: an active AudioTrack's hardware ring buffer is only ~250-500 ms. When
 * {@code handleBuffer()} continues accepting PCM at full rate, real speaker playback cannot fall
 * seconds behind {@code lastAcceptedPtsUs}, nor can playback time move backwards. Whenever raw
 * {@code AudioTrack} position regresses or falls abnormally far behind accepted audio PTS while
 * audio is actively flowing, this guard switches to a monotonic wall-clock + audio-write PLL
 * anchored to the pre-drop position and accepted PCM PTS until the raw clock recovers or the stream
 * flushes/resets.</p>
 */
public final class AudioClockGuard {

    public interface Logger {
        void log(String message);
    }

    static final long BACKWARD_REGRESSION_US = 220_000L;
    static final long DEFAULT_BASELINE_LEAD_US = 320_000L;
    static final long MIN_BASELINE_LEAD_US = 100_000L;
    static final long MAX_BASELINE_LEAD_US = 550_000L;
    static final long EXCESS_LEAD_TRIGGER_US = 250_000L;
    static final long AUDIO_FLOW_WINDOW_US = 600_000L;
    static final long RECOVERY_TOLERANCE_US = 80_000L;
    static final long RECOVERY_HOLD_US = 500_000L;
    static final long DRIFT_DEADBAND_US = 60_000L;
    static final long ACTIVE_LOG_INTERVAL_US = 5_000_000L;
    static final int MAX_ACTIVE_LOGS_PER_SEGMENT = 6;

    private final Logger logger;

    private boolean playing;
    private float speed = 1.0f;

    private long lastAcceptedPtsUs = C.TIME_UNSET;
    private long lastAcceptedWallUs = C.TIME_UNSET;
    private int acceptedBufferCount;

    private long baselineLeadUs = C.TIME_UNSET;
    private long lastRawPosUs = C.TIME_UNSET;
    private long peakRawPosUs = C.TIME_UNSET;
    private long lastOutPosUs = C.TIME_UNSET;
    private long lastWallUs = C.TIME_UNSET;

    private boolean compensating;
    private long recoveryStableSinceWallUs = C.TIME_UNSET;
    private long lastActiveLogWallUs = C.TIME_UNSET;
    private int activeLogCount;

    public AudioClockGuard(Logger logger) {
        this.logger = logger;
    }

    public synchronized void onPlay(long nowWallUs) {
        playing = true;
        if (lastOutPosUs != C.TIME_UNSET) {
            lastWallUs = nowWallUs;
        }
    }

    public synchronized void onPause(long nowWallUs) {
        if (playing && compensating && lastOutPosUs != C.TIME_UNSET && lastWallUs != C.TIME_UNSET) {
            // Freeze our guarded clock at the exact pause instant.
            advanceCompensatedLocked(nowWallUs);
        }
        playing = false;
        lastWallUs = nowWallUs;
    }

    public synchronized void onPlaybackSpeed(float newSpeed, long nowWallUs) {
        float clamped = (Float.isFinite(newSpeed) && newSpeed > 0f) ? newSpeed : 1.0f;
        if (playing && compensating && lastOutPosUs != C.TIME_UNSET && lastWallUs != C.TIME_UNSET) {
            advanceCompensatedLocked(nowWallUs);
        }
        speed = clamped;
        if (lastOutPosUs != C.TIME_UNSET) {
            lastWallUs = nowWallUs;
        }
    }

    public synchronized void onBufferAccepted(long presentationTimeUs, long nowWallUs) {
        if (presentationTimeUs == C.TIME_UNSET) return;
        if (lastAcceptedPtsUs == C.TIME_UNSET || presentationTimeUs >= lastAcceptedPtsUs) {
            lastAcceptedPtsUs = presentationTimeUs;
        }
        lastAcceptedWallUs = nowWallUs;
        if (acceptedBufferCount < Integer.MAX_VALUE) {
            acceptedBufferCount++;
        }
    }

    public synchronized void onDiscontinuity() {
        resetTrackingLocked(false);
    }

    public synchronized void onFlush() {
        resetTrackingLocked(true);
    }

    public synchronized void onReset() {
        resetTrackingLocked(true);
        speed = 1.0f;
    }

    public synchronized boolean isCompensating() {
        return compensating;
    }

    public synchronized long filterPositionUs(long rawPosUs, long nowWallUs, boolean sourceEnded) {
        if (rawPosUs == AudioSink.CURRENT_POSITION_NOT_SET) {
            return rawPosUs;
        }
        if (sourceEnded) {
            if (compensating && lastOutPosUs != C.TIME_UNSET) {
                return Math.max(lastOutPosUs, rawPosUs);
            }
            return rawPosUs;
        }
        if (!playing) {
            if (compensating && lastOutPosUs != C.TIME_UNSET) {
                return lastOutPosUs;
            }
            return rawPosUs;
        }

        if (lastOutPosUs == C.TIME_UNSET) {
            lastRawPosUs = rawPosUs;
            peakRawPosUs = rawPosUs;
            lastOutPosUs = rawPosUs;
            lastWallUs = nowWallUs;
            maybeUpdateBaselineLeadLocked(rawPosUs, nowWallUs);
            return rawPosUs;
        }

        boolean audioFlowing = isAudioFlowingLocked(nowWallUs);
        long leadUs = lastAcceptedPtsUs != C.TIME_UNSET ? (lastAcceptedPtsUs - rawPosUs) : 0L;

        if (!compensating) {
            boolean regressed = peakRawPosUs != C.TIME_UNSET
                    && rawPosUs < peakRawPosUs - BACKWARD_REGRESSION_US;
            long effectiveBaseLead = baselineLeadUs != C.TIME_UNSET ? baselineLeadUs : DEFAULT_BASELINE_LEAD_US;
            long maxHealthyLead = Math.max(effectiveBaseLead, 350_000L) + EXCESS_LEAD_TRIGGER_US;
            boolean excessiveLead = audioFlowing && acceptedBufferCount >= 3 && leadUs > maxHealthyLead;

            if (regressed || excessiveLead) {
                compensating = true;
                recoveryStableSinceWallUs = C.TIME_UNSET;
                lastActiveLogWallUs = nowWallUs;
                activeLogCount = 0;
                long outUs = advanceCompensatedLocked(nowWallUs);
                lastRawPosUs = rawPosUs;
                log("audio_clock_guard_engaged reason=" + (regressed ? "backward" : "excess_lead")
                        + " rawMs=" + (rawPosUs / 1000L)
                        + " peakRawMs=" + (peakRawPosUs == C.TIME_UNSET ? -1L : peakRawPosUs / 1000L)
                        + " outMs=" + (outUs / 1000L)
                        + " acceptedPtsMs=" + (lastAcceptedPtsUs == C.TIME_UNSET ? -1L : lastAcceptedPtsUs / 1000L)
                        + " leadMs=" + (leadUs / 1000L)
                        + " baseLeadMs=" + (effectiveBaseLead / 1000L)
                        + " speed=" + speed);
                return outUs;
            }

            maybeUpdateBaselineLeadLocked(rawPosUs, nowWallUs);
            lastRawPosUs = rawPosUs;
            if (peakRawPosUs == C.TIME_UNSET || rawPosUs > peakRawPosUs) {
                peakRawPosUs = rawPosUs;
            }
            if (rawPosUs >= lastOutPosUs) {
                lastOutPosUs = rawPosUs;
                lastWallUs = nowWallUs;
                return rawPosUs;
            }
            return lastOutPosUs;
        }

        // Currently compensating against a broken AudioTrack clock.
        long outUs = advanceCompensatedLocked(nowWallUs);

        // If raw AudioTrack clock has cleanly converged back to real time and stayed monotonic, release guard.
        boolean rawAdvancing = rawPosUs >= lastRawPosUs;
        if (rawAdvancing && Math.abs(rawPosUs - outUs) <= RECOVERY_TOLERANCE_US) {
            if (recoveryStableSinceWallUs == C.TIME_UNSET) {
                recoveryStableSinceWallUs = nowWallUs;
            } else if (nowWallUs - recoveryStableSinceWallUs >= RECOVERY_HOLD_US) {
                compensating = false;
                recoveryStableSinceWallUs = C.TIME_UNSET;
                lastRawPosUs = rawPosUs;
                peakRawPosUs = rawPosUs;
                lastOutPosUs = Math.max(outUs, rawPosUs);
                lastWallUs = nowWallUs;
                log("audio_clock_guard_recovered rawMs=" + (rawPosUs / 1000L)
                        + " outMs=" + (lastOutPosUs / 1000L));
                return lastOutPosUs;
            }
        } else {
            recoveryStableSinceWallUs = C.TIME_UNSET;
        }

        lastRawPosUs = rawPosUs;
        if (activeLogCount < MAX_ACTIVE_LOGS_PER_SEGMENT
                && nowWallUs - lastActiveLogWallUs >= ACTIVE_LOG_INTERVAL_US) {
            lastActiveLogWallUs = nowWallUs;
            activeLogCount++;
            log("audio_clock_guard_active rawMs=" + (rawPosUs / 1000L)
                    + " outMs=" + (outUs / 1000L)
                    + " offsetMs=" + ((outUs - rawPosUs) / 1000L)
                    + " acceptedPtsMs=" + (lastAcceptedPtsUs == C.TIME_UNSET ? -1L : lastAcceptedPtsUs / 1000L)
                    + " flowing=" + audioFlowing);
        }
        return outUs;
    }

    private long advanceCompensatedLocked(long nowWallUs) {
        long dtWallUs = Math.max(0L, nowWallUs - lastWallUs);
        long expectedAdvanceUs = Math.round(dtWallUs * (double) speed);
        long outUs = lastOutPosUs + expectedAdvanceUs;
        boolean audioFlowing = isAudioFlowingLocked(nowWallUs);

        if (audioFlowing && lastAcceptedPtsUs != C.TIME_UNSET) {
            long baseLead = baselineLeadUs != C.TIME_UNSET ? baselineLeadUs : DEFAULT_BASELINE_LEAD_US;
            long targetUs = Math.max(0L, lastAcceptedPtsUs - baseLead);
            long driftUs = targetUs - outUs;
            if (Math.abs(driftUs) > DRIFT_DEADBAND_US && expectedAdvanceUs > 0L) {
                long maxNudge = Math.max(1_000L, expectedAdvanceUs / 10L);
                long nudge = Math.min(Math.abs(driftUs) / 4L, maxNudge);
                outUs += (driftUs > 0L ? nudge : -nudge);
            }
            if (outUs > lastAcceptedPtsUs) {
                outUs = lastAcceptedPtsUs;
            }
        } else if (lastAcceptedPtsUs != C.TIME_UNSET) {
            // Audio stopped flowing (e.g., real starvation/buffering): never run video ahead of accepted audio.
            if (outUs > lastAcceptedPtsUs) {
                outUs = lastAcceptedPtsUs;
            }
        }

        if (outUs < lastOutPosUs) {
            outUs = lastOutPosUs;
        }
        lastOutPosUs = outUs;
        lastWallUs = nowWallUs;
        return outUs;
    }

    private boolean isAudioFlowingLocked(long nowWallUs) {
        return lastAcceptedPtsUs != C.TIME_UNSET
                && lastAcceptedWallUs != C.TIME_UNSET
                && (nowWallUs - lastAcceptedWallUs) <= AUDIO_FLOW_WINDOW_US;
    }

    private void maybeUpdateBaselineLeadLocked(long rawPosUs, long nowWallUs) {
        if (!isAudioFlowingLocked(nowWallUs) || lastAcceptedPtsUs == C.TIME_UNSET) return;
        long lead = lastAcceptedPtsUs - rawPosUs;
        if (lead < MIN_BASELINE_LEAD_US || lead > MAX_BASELINE_LEAD_US) return;
        if (baselineLeadUs == C.TIME_UNSET) {
            baselineLeadUs = lead;
        } else {
            baselineLeadUs = (baselineLeadUs * 7L + lead) / 8L;
        }
    }

    private void resetTrackingLocked(boolean clearPlaying) {
        if (clearPlaying) {
            playing = false;
        }
        lastAcceptedPtsUs = C.TIME_UNSET;
        lastAcceptedWallUs = C.TIME_UNSET;
        acceptedBufferCount = 0;
        baselineLeadUs = C.TIME_UNSET;
        lastRawPosUs = C.TIME_UNSET;
        peakRawPosUs = C.TIME_UNSET;
        lastOutPosUs = C.TIME_UNSET;
        lastWallUs = C.TIME_UNSET;
        compensating = false;
        recoveryStableSinceWallUs = C.TIME_UNSET;
        lastActiveLogWallUs = C.TIME_UNSET;
        activeLogCount = 0;
    }

    private void log(String message) {
        if (logger != null) {
            logger.log(message);
        }
    }
}
