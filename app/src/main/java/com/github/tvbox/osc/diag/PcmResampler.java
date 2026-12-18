package com.github.tvbox.osc.diag;

/**
 * Pure-Java PCM downmixer and resampler to target mono sample rate (16 kHz for cabin noise
 * estimation and AAC-LC diagnostics).
 *
 * <p>Uses exact integer boxcar decimation whenever {@code inputSampleRate % outputSampleRate == 0}
 * (including 48 kHz -&gt; 16 kHz and 32 kHz -&gt; 16 kHz) with carry state across blocks, and
 * 2nd-order Butterworth anti-aliasing LPF + continuous linear interpolation for fractional ratios
 * such as 44.1 kHz -&gt; 16 kHz.</p>
 */
public final class PcmResampler {

    private final int inputSampleRate;
    private final int inputChannels;
    private final int outputSampleRate;
    private final int exactDivisor;

    // Carry state for exact integer decimation (e.g. 48 kHz -> 16 kHz)
    private long decimAccum;
    private int decimCount;

    // Anti-aliasing 2nd-order Butterworth LPF for fractional decimation (e.g. 44.1 kHz -> 16 kHz)
    private final boolean useAntiAliasLpf;
    private final double lpfB0, lpfB1, lpfB2, lpfA1, lpfA2;
    private double lpfZ1, lpfZ2;

    // Carry state for general fractional linear interpolation (e.g. 44.1 kHz -> 16 kHz)
    private final double step;
    private double phase;
    private float prevMono;
    private boolean hasPrev;
    private float[] monoIn = new float[0];

    public PcmResampler(int inputSampleRate, int inputChannels, int outputSampleRate) {
        if (inputSampleRate <= 0 || outputSampleRate <= 0 || inputChannels <= 0) {
            throw new IllegalArgumentException("Invalid PCM parameters: sr=" + inputSampleRate
                    + " ch=" + inputChannels + " outSr=" + outputSampleRate);
        }
        this.inputSampleRate = inputSampleRate;
        this.inputChannels = inputChannels;
        this.outputSampleRate = outputSampleRate;
        this.exactDivisor = (inputSampleRate >= outputSampleRate && inputSampleRate % outputSampleRate == 0)
                ? (inputSampleRate / outputSampleRate)
                : 0;
        this.step = (double) inputSampleRate / (double) outputSampleRate;
        if (this.exactDivisor == 0 && inputSampleRate > outputSampleRate) {
            this.useAntiAliasLpf = true;
            double fc = Math.min(0.42 * outputSampleRate, 0.45 * inputSampleRate);
            double k = Math.tan(Math.PI * fc / inputSampleRate);
            double norm = 1.0 / (1.0 + 1.4142135623730951 * k + k * k);
            this.lpfB0 = k * k * norm;
            this.lpfB1 = 2.0 * this.lpfB0;
            this.lpfB2 = this.lpfB0;
            this.lpfA1 = 2.0 * (k * k - 1.0) * norm;
            this.lpfA2 = (1.0 - 1.4142135623730951 * k + k * k) * norm;
        } else {
            this.useAntiAliasLpf = false;
            this.lpfB0 = 1.0;
            this.lpfB1 = 0.0;
            this.lpfB2 = 0.0;
            this.lpfA1 = 0.0;
            this.lpfA2 = 0.0;
        }
    }

    public void reset() {
        decimAccum = 0L;
        decimCount = 0;
        lpfZ1 = 0.0;
        lpfZ2 = 0.0;
        phase = 0.0;
        prevMono = 0f;
        hasPrev = false;
    }

    /** Upper bound on mono samples produced for {@code inSampleCount} interleaved shorts. */
    public int maxOutputSamples(int inSampleCount) {
        if (inSampleCount <= 0) return 0;
        int inFrames = inSampleCount / inputChannels;
        return (int) Math.ceil(inFrames * ((double) outputSampleRate / (double) inputSampleRate)) + 4;
    }

    /**
     * Downmixes {@code inSampleCount} interleaved shorts (representing {@code inSampleCount / channels}
     * frames) to mono and resamples to {@code outputSampleRate}.
     *
     * @return number of output mono samples written into {@code monoOut}
     */
    public int process(short[] interleavedIn, int inSampleCount, short[] monoOut) {
        if (interleavedIn == null || monoOut == null || inSampleCount <= 0 || monoOut.length == 0) {
            return 0;
        }
        int usableSamples = Math.min(inSampleCount, interleavedIn.length);
        int inFrames = usableSamples / inputChannels;
        if (inFrames <= 0) return 0;

        // Fast path: already mono at exact target rate.
        if (inputChannels == 1 && exactDivisor == 1) {
            int n = Math.min(inFrames, monoOut.length);
            System.arraycopy(interleavedIn, 0, monoOut, 0, n);
            return n;
        }

        // Exact integer decimation path (e.g. 48000 -> 16000, 32000 -> 16000, or 16000 multi-ch -> mono).
        if (exactDivisor >= 1) {
            int outIdx = 0;
            int denom = exactDivisor * inputChannels;
            int idx = 0;
            for (int f = 0; f < inFrames; f++) {
                long frameSum = 0L;
                for (int c = 0; c < inputChannels; c++) {
                    frameSum += interleavedIn[idx++];
                }
                decimAccum += frameSum;
                decimCount++;
                if (decimCount == exactDivisor) {
                    if (outIdx < monoOut.length) {
                        monoOut[outIdx++] = clampShort(Math.round((double) decimAccum / denom));
                    }
                    decimAccum = 0L;
                    decimCount = 0;
                }
            }
            return outIdx;
        }

        // General fractional ratio path (e.g. 44100 -> 16000): downmix to mono, anti-alias LPF, then interpolate.
        if (monoIn.length < inFrames) {
            monoIn = new float[inFrames];
        }
        int idx = 0;
        float invCh = 1.0f / inputChannels;
        for (int f = 0; f < inFrames; f++) {
            int sum = 0;
            for (int c = 0; c < inputChannels; c++) {
                sum += interleavedIn[idx++];
            }
            float mono = sum * invCh;
            if (useAntiAliasLpf) {
                double y = lpfB0 * mono + lpfZ1;
                lpfZ1 = lpfB1 * mono - lpfA1 * y + lpfZ2;
                lpfZ2 = lpfB2 * mono - lpfA2 * y;
                mono = (float) y;
            }
            monoIn[f] = mono;
        }

        int outCount = 0;
        while (phase < inFrames - 1 && outCount < monoOut.length) {
            int i0 = (int) Math.floor(phase);
            double frac = phase - i0;
            float s0;
            float s1;
            if (i0 < 0) {
                s0 = hasPrev ? prevMono : monoIn[0];
                s1 = monoIn[0];
            } else {
                s0 = monoIn[i0];
                s1 = monoIn[i0 + 1];
            }
            float sample = (float) (s0 + (s1 - s0) * frac);
            monoOut[outCount++] = clampShort(Math.round(sample));
            phase += step;
        }
        if (phase >= inFrames - 1) {
            phase -= inFrames;
        } else {
            // monoOut reached capacity mid-block; reset phase cleanly rather than underflowing < -1.
            phase = 0.0;
        }
        prevMono = monoIn[inFrames - 1];
        hasPrev = true;
        return outCount;
    }

    private static short clampShort(long value) {
        if (value > Short.MAX_VALUE) return Short.MAX_VALUE;
        if (value < Short.MIN_VALUE) return Short.MIN_VALUE;
        return (short) value;
    }
}
