package com.github.tvbox.osc.diag;

import java.util.Arrays;

/**
 * Pure-Java zero-feedback cabin road/wind noise floor estimator.
 *
 * <p>Filters 16 kHz mono microphone PCM through a 50–250 Hz bandpass (where tire, road, wind,
 * and HVAC noise dominate) and samples the band energy <b>only</b> during playback quiet gaps
 * ({@code playbackRmsDb < -42 dBFS}), then takes the 20th percentile (minimum-statistics floor)
 * over the recent sliding window. This prevents speaker self-playback from creating a positive
 * feedback loop.</p>
 */
public final class CabinNoiseEstimator {

    public static final float QUIET_GAP_PLAYBACK_DB = -42.0f;
    private static final int QUIET_HOLDOFF_FRAMES = 15; // ~300 ms consecutive quiet-playback holdoff
    private static final int WINDOW_SLOTS = 80; // ~1.6s of quiet-gap frames (20 ms each): agile on highway on-ramps
    private static final int MIN_VALID_SAMPLES = 8;

    private final long staleSamples;
    private final int sampleRate;
    // 2nd-order biquad bandpass (50-250 Hz: 50 Hz HPF + 250 Hz LPF)
    private double hpB0, hpB1, hpB2, hpA1, hpA2;
    private double lpB0, lpB1, lpB2, lpA1, lpA2;
    private double hpZ1, hpZ2, lpZ1, lpZ2;

    private final float[] quietSamples = new float[WINDOW_SLOTS];
    private final float[] scratchSort = new float[WINDOW_SLOTS];
    private int writeIndex;
    private volatile int sampleCount;
    private int quietHoldoffCount;
    private boolean freshEstimate;
    private long samplesSinceGap;

    private volatile float lastMicRmsDb = -96f;
    private volatile float lastBandRmsDb = -96f;
    private volatile float noiseFloorDb = Float.NaN;
    private volatile int consecutiveZeroFrames;

    public CabinNoiseEstimator(int sampleRate, long maxAgeMs) {
        this.sampleRate = Math.max(8000, sampleRate);
        this.staleSamples = this.sampleRate * maxAgeMs / 1000;
        designFilters(this.sampleRate);
    }

    private void designFilters(int fs) {
        // 2nd-order Butterworth HPF at 50 Hz
        double kH = Math.tan(Math.PI * 50.0 / fs);
        double normH = 1.0 / (1.0 + 1.4142135623730951 * kH + kH * kH);
        hpB0 = normH;
        hpB1 = -2.0 * normH;
        hpB2 = normH;
        hpA1 = 2.0 * (kH * kH - 1.0) * normH;
        hpA2 = (1.0 - 1.4142135623730951 * kH + kH * kH) * normH;

        // 2nd-order Butterworth LPF at 250 Hz
        double kL = Math.tan(Math.PI * 250.0 / fs);
        double normL = 1.0 / (1.0 + 1.4142135623730951 * kL + kL * kL);
        lpB0 = kL * kL * normL;
        lpB1 = 2.0 * lpB0;
        lpB2 = lpB0;
        lpA1 = 2.0 * (kL * kL - 1.0) * normL;
        lpA2 = (1.0 - 1.4142135623730951 * kL + kL * kL) * normL;
    }

    public synchronized void reset() {
        hpZ1 = hpZ2 = lpZ1 = lpZ2 = 0d;
        clearWindow();
        quietHoldoffCount = 0;
        consecutiveZeroFrames = 0;
        lastMicRmsDb = -96f;
        lastBandRmsDb = -96f;
    }

    private void clearWindow() {
        writeIndex = sampleCount = 0;
        samplesSinceGap = 0;
        freshEstimate = false;
        noiseFloorDb = Float.NaN;
    }

    /**
     * Feeds one mono PCM16 frame (typically 20 ms = 320 samples @ 16 kHz).
     *
     * @param pcm           signed 16-bit PCM samples
     * @param length        number of valid samples in {@code pcm}
     * @param playbackRmsDb current TVBox playback output RMS in dBFS
     * @return true if this frame was digitally all-zero (useful for silenced-mic detection)
     */
    public synchronized boolean processFrame(short[] pcm, int length, float playbackRmsDb) {
        freshEstimate = false;
        if (pcm == null || length <= 0) return true;
        double fullEnergy = 0d;
        double bandEnergy = 0d;
        boolean allZero = true;
        for (int i = 0; i < length; i++) {
            short s = pcm[i];
            if (s != 0) allZero = false;
            double x = s / 32768.0;
            fullEnergy += x * x;

            double yh = hpB0 * x + hpZ1;
            hpZ1 = hpB1 * x - hpA1 * yh + hpZ2;
            hpZ2 = hpB2 * x - hpA2 * yh;

            double yl = lpB0 * yh + lpZ1;
            lpZ1 = lpB1 * yh - lpA1 * yl + lpZ2;
            lpZ2 = lpB2 * yh - lpA2 * yl;

            bandEnergy += yl * yl;
        }
        if (allZero) {
            consecutiveZeroFrames++;
        } else {
            consecutiveZeroFrames = 0;
        }
        float fullDb = (float) (10.0 * Math.log10(Math.max(1e-10, fullEnergy / length)));
        float bandDb = (float) (10.0 * Math.log10(Math.max(1e-10, bandEnergy / length)));
        lastMicRmsDb = fullDb;
        lastBandRmsDb = bandDb;

        // Don't let a single new gap resurrect a full window of old driving conditions.
        samplesSinceGap += length;
        if (samplesSinceGap >= staleSamples || consecutiveZeroFrames == 100) clearWindow();
        if (allZero || !(playbackRmsDb < QUIET_GAP_PLAYBACK_DB)) {
            // Includes NaN: the playback sink has not supplied a recent measurement.
            quietHoldoffCount = 0;
        } else if (quietHoldoffCount < QUIET_HOLDOFF_FRAMES) {
            quietHoldoffCount++;
        } else {
            samplesSinceGap = 0;
            quietSamples[writeIndex] = bandDb;
            writeIndex = (writeIndex + 1) % WINDOW_SLOTS;
            if (sampleCount < WINDOW_SLOTS) sampleCount++;
            if (sampleCount >= MIN_VALID_SAMPLES) {
                System.arraycopy(quietSamples, 0, scratchSort, 0, sampleCount);
                Arrays.sort(scratchSort, 0, sampleCount);
                noiseFloorDb = scratchSort[sampleCount / 5];
                freshEstimate = true;
            }
        }
        return allZero;
    }

    /** Publish even if the percentile is unchanged, but only after a new valid sample. */
    public synchronized float freshNoiseFloorDb() { return freshEstimate ? noiseFloorDb : Float.NaN; }
    public float noiseFloorDb() { return noiseFloorDb; }
    public float lastMicRmsDb() { return lastMicRmsDb; }
    public float lastBandRmsDb() { return lastBandRmsDb; }
    public int sampleCount() { return sampleCount; }
    public int consecutiveZeroFrames() { return consecutiveZeroFrames; }
    public int sampleRate() { return sampleRate; }
}
