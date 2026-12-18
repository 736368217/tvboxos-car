package xyz.doikki.videoplayer.exo;

import java.util.Arrays;

/**
 * Computes the true source stream frame rate for playback diagnostics without being corrupted
 * by network stalls, buffering, pauses, or playback speed changes.
 *
 * <p>Priority:
 * <ol>
 *   <li>Container / codec declared {@code Format.frameRate} when valid ({@code > 0}).</li>
 *   <li>Median delta of decoded video presentation timestamps (PTS, in microseconds), which
 *       remains exact (e.g. 23.976 fps = 41,708 us) on MPEG-TS HLS streams where
 *       {@code Format.frameRate == -1} and never drops to 3 fps during buffering.</li>
 * </ol>
 */
public final class VideoSourceFpsEstimator {

    private static final int WINDOW_SIZE = 15;
    private static final int MIN_SAMPLES = 3;
    private static final long MIN_DELTA_US = 2_000L;    // 500 fps upper bound
    private static final long MAX_DELTA_US = 200_000L;  // 5 fps lower bound (ignores seek/discontinuity jumps)
    private static final float[] STANDARD_RATES = {
            23.976f, 24f, 25f, 29.97f, 30f, 48f, 50f, 59.94f, 60f, 120f
    };

    private volatile float declaredFps;
    private volatile float estimatedFps;
    private long lastPtsUs = Long.MIN_VALUE;
    private final long[] deltas = new long[WINDOW_SIZE];
    private final long[] sorted = new long[WINDOW_SIZE];
    private int count;
    private int cursor;

    public synchronized void reset() {
        declaredFps = 0f;
        estimatedFps = 0f;
        lastPtsUs = Long.MIN_VALUE;
        count = 0;
        cursor = 0;
    }

    public synchronized void onDeclaredFrameRate(float fps) {
        declaredFps = isUsable(fps) ? fps : 0f;
    }

    public synchronized void onFramePresentationTimeUs(long presentationTimeUs, float formatFrameRate) {
        if (isUsable(formatFrameRate)) {
            declaredFps = formatFrameRate;
        } else {
            declaredFps = 0f;
        }
        if (presentationTimeUs == Long.MIN_VALUE) return;
        if (lastPtsUs != Long.MIN_VALUE) {
            long deltaUs = presentationTimeUs - lastPtsUs;
            if (deltaUs >= MIN_DELTA_US && deltaUs <= MAX_DELTA_US) {
                deltas[cursor] = deltaUs;
                cursor = (cursor + 1) % WINDOW_SIZE;
                if (count < WINDOW_SIZE) count++;
                if (count >= MIN_SAMPLES) {
                    System.arraycopy(deltas, 0, sorted, 0, count);
                    Arrays.sort(sorted, 0, count);
                    long medianUs = sorted[count / 2];
                    if (medianUs > 0L) {
                        float rawFps = 1_000_000f / medianUs;
                        estimatedFps = snapStandardRate(rawFps);
                    }
                }
            }
        }
        lastPtsUs = presentationTimeUs;
    }

    /** Returns declared container FPS when available, otherwise PTS-delta median stream FPS. */
    public float getFrameRate() {
        float d = declaredFps;
        if (isUsable(d)) return d;
        return estimatedFps;
    }

    public static float snapStandardRate(float fps) {
        if (!isUsable(fps)) return 0f;
        float best = fps;
        float bestErr = 0.015f;
        for (float std : STANDARD_RATES) {
            float err = Math.abs(fps - std) / std;
            if (err < bestErr) {
                bestErr = err;
                best = std;
            }
        }
        return best;
    }

    private static boolean isUsable(float fps) {
        return fps > 1f && fps <= 240f && !Float.isNaN(fps) && !Float.isInfinite(fps);
    }
}
