package xyz.doikki.videoplayer.exo;

import java.util.Arrays;

/**
 * Audio Engine v8 — Unified Car Dialogue-First Dynamics & Multiband Processor.
 *
 * <p>Architecture grounded in broadcast & real-time audio standards so wildly different masters
 * (quiet legacy anime, wide-dynamic cinema, hot modern anime/music) converge naturally under one
 * algorithm without per-source hacks:</p>
 * <ol>
 *   <li><b>ITU-R BS.1770 K-Weighting sidechain</b> (2-stage biquad: +4 dB high-shelf head-model
 *       + 38 Hz RLB high-pass, rate-adaptive bilinear transform) for perceptual loudness metering.</li>
 *   <li><b>Dialog-Gated Loudness (speech-anchored leveler)</b>: updates the slow program baseline
 *       only on speech-dominant frames (K-weighted RMS &gt; -42 dBFS, 250–3500 Hz vocal ratio &gt; 0.35,
 *       and stereo center Mid/(Mid+Side) ratio &gt; 0.55), with a 15 s pure-music fallback. Asymmetric
 *       tracking (18 s attack / 5 s release after 3 s bootstrap) prevents shouts/OPs from ducking
 *       subsequent dialogue.</li>
 *   <li><b>3-Band Linkwitz-Riley (LR2) Multiband Compressor</b> at 250 Hz and 3500 Hz (phase-aligned
 *       flat all-pass sum {@code LP + (-HP)}):
 *       <ul>
 *         <li>Low (&lt;250 Hz): independent bass explosion control without ever ducking vocals.</li>
 *         <li>Mid-Vocal (250–3500 Hz): transparent &plusmn;2 dB deadband, gentle upward lift (+3.5 dB)
 *             with anti-sigh taper below target - 12 dB, and gentle downward control (-3.5 dB).</li>
 *         <li>High (&gt;3500 Hz): mild sibilance guard so female voices stay crisp, never harsh.</li>
 *       </ul></li>
 *   <li><b>Gentle Mid/Side Center-Vocal Presence</b> (stereo only): lifts the vocal-band center
 *       component ({@code Mid}) by up to +1.8 dB proportional to smoothed speech probability,
 *       floating dialogue cleanly ahead of wide-stereo BGM and road noise.</li>
 *   <li><b>15 ms Lookahead Transparent Peak Limiter</b>: inspects upcoming frames in a zero-alloc
 *       ring buffer, applies 5 ms smooth attack / 80 ms release gain envelope, and enforces the
 *       strict -1.5 dBFS ({@code 0.841395}) lossless B01 ceiling with zero abrupt clipping.</li>
 * </ol>
 */
final class CarAudioV8Engine {

    private static final float CEILING = CarAudioDynamicsEngine.SAMPLE_PEAK_CEILING;
    // r117 V8.4 broadband male-safe vocal calibration (calibrated from 2026-12-16 real-car voice markings):
    // - Lower LR2 low/mid crossover from 250 Hz -> 110 Hz so deep male vocal fundamentals (110–250 Hz)
    //   stay INSIDE midBuf and receive the exact same vocal leveling, M/S center focus, and soft-speech
    //   detection as female voices (only <110 Hz sub-bass/rumble stays in lowBuf).
    // - Reduce highway <110 Hz rumble trim (2.5 -> 1.2 dB) and 2.4 kHz presence tilt (1.4 -> 0.7 dB),
    //   and relax SOFT_VOCAL_RATIO_MIN (0.44 -> 0.40) so quiet deep male lines are never attenuated or
    //   buried behind bright female voices.
    private static final float LOW_MID_CROSSOVER_HZ = 110.0f;
    private static final float TARGET_DB = -20.0f;
    private static final float MAX_PROG_BOOST_DB = 11.0f;
    private static final float MAX_PROG_CUT_DB = 6.0f;
    private static final float GATE_DB = -48.0f;
    private static final float SPEECH_GATE_DB = -32.0f;
    private static final float SOFT_SPEECH_GATE_DB = -44.0f;
    private static final float VOCAL_RATIO_MIN = 0.35f;
    private static final float CENTER_RATIO_MIN = 0.55f;
    private static final float SOFT_VOCAL_RATIO_MIN = 0.40f;
    private static final float SOFT_CENTER_RATIO_MIN = 0.62f;
    private static final float PROG_BOOTSTRAP_MS = 3000f;
    private static final float PROG_FAST_MS = 1200f;
    private static final float PROG_ATTACK_MS = 18000f;
    private static final float PROG_RELEASE_MS = 14000f;
    private static final float MUSIC_FALLBACK_MS = 15000f;
    private static final float MUSIC_FALLBACK_TC_MS = 12000f;
    private static final float GATE_HOLD_MS = 2500f;
    private static final float GATE_RELEASE_MS = 1500f;
    private static final float GATE_REOPEN_SMOOTH_MS = 180f;
    private static final float MID_DEADBAND_DB = 2.0f;
    private static final float MID_UP_SLOPE = 0.30f;
    private static final float MID_MAX_LOCAL_BOOST_DB = 3.2f;
    private static final float ANTI_SIGH_BELOW_TARGET_DB = 16.0f;
    private static final float ANTI_SIGH_TAPER_SPAN_DB = 9.0f;
    private static final float MAX_MID_SIDE_LIFT_DB = 1.5f;
    // Phase 2 cabin-noise adaptation (calibrated from 2026-12-07..16 B01 50-250 Hz floor:
    // parked -79..-66 dBFS, city -64..-59 dBFS, highway -58..-50 dBFS; balanced across both
    // male 110-250 Hz fundamentals and female 250-3500 Hz voices).
    private static final float NOISE_FLOOR_QUIET_DB = -64.0f;
    private static final float NOISE_FLOOR_HIGH_DB = -52.0f;
    private static final float NOISE_ADAPT_TARGET_LIFT_DB = 1.6f;     // -20.0 -> -18.4 dBFS restrained highway lift
    private static final float NOISE_ADAPT_MID_SIDE_LIFT_DB = 0.7f;   // 1.5 -> 2.2 dB center clarity in highway noise
    private static final float NOISE_ADAPT_MID_LOCAL_LIFT_DB = 0.8f;  // +3.2 -> +4.0 dB max quiet-dialogue boost on highway
    private static final float NOISE_ADAPT_BOOST_HEADROOM_DB = 1.5f;  // prog 11.0->12.5, midCap 11.5->13.0
    private static final float NOISE_ADAPT_LOW_CUT_DB = 1.2f;         // gentle <110 Hz sub-bass trim only (never cuts male voice body)
    private static final float NOISE_ADAPT_PRESENCE_DB = 0.7f;        // mild 2.4 kHz consonant clarity without tilting female > male
    private static final float NOISE_ADAPT_ATTACK_MS = 8000f;         // faster 8 s ramp onto highway
    private static final float NOISE_ADAPT_RELEASE_MS = 15000f;       // smooth 15 s decay at stops
    private static final int LOOKAHEAD_MS = 15;
    private static final float LIM_ATTACK_SEC = 0.005f;
    private static final float LIM_RELEASE_SEC = 0.080f;

    /** Direct Form II Transposed biquad filter (per-channel state, zero-alloc). */
    private static final class BiquadBank {
        float b0 = 1f, b1, b2, a1, a2;
        float[] z1 = new float[0];
        float[] z2 = new float[0];

        void ensureChannels(int ch) {
            if (z1.length != ch) {
                z1 = new float[ch];
                z2 = new float[ch];
            }
        }

        void reset() {
            Arrays.fill(z1, 0f);
            Arrays.fill(z2, 0f);
        }

        void setCoeffs(double b0, double b1, double b2, double a1, double a2) {
            this.b0 = (float) b0;
            this.b1 = (float) b1;
            this.b2 = (float) b2;
            this.a1 = (float) a1;
            this.a2 = (float) a2;
        }

        float step(int ch, float x) {
            float y = b0 * x + z1[ch];
            z1[ch] = b1 * x - a1 * y + z2[ch];
            z2[ch] = b2 * x - a2 * y;
            return y;
        }

        void flushSubnormals() {
            for (int i = 0; i < z1.length; i++) {
                if (Math.abs(z1[i]) < 1e-20f) z1[i] = 0f;
                if (Math.abs(z2[i]) < 1e-20f) z2[i] = 0f;
            }
        }
    }

    // Filter banks: K-weighting (2 stages) + LR2 250 Hz (LP, HP) + LR2 3500 Hz (LP, HP)
    private final BiquadBank kShelf = new BiquadBank();
    private final BiquadBank kHpf = new BiquadBank();
    private final BiquadBank lp250 = new BiquadBank();
    private final BiquadBank hp250 = new BiquadBank();
    private final BiquadBank lp3500 = new BiquadBank();
    private final BiquadBank hp3500 = new BiquadBank();
    // Highway-only 2.4 kHz wide-Q vocal presence peaking EQ (0 dB flat bypass when parked).
    private final BiquadBank presence2k4 = new BiquadBank();
    private float lastPresenceGainDb = Float.NaN;

    private int configuredRate;
    private int configuredChannels;

    // Dynamics state
    private float programDb = TARGET_DB;
    private float programActiveMs;
    private float noSpeechMs;
    private float speechProb;
    private float softSpeechProb;
    private float lastProgMakeupDb;
    private float gateHoldRemainingMs;
    private boolean gateOpen;
    private float envLowDb = -24f;
    private float envMidDb = TARGET_DB;
    private float envHighDb = -26f;
    private float prevGainLow = 1f;
    private float prevGainMid = 1f;
    private float prevGainHigh = 1f;
    private float prevMidLift = 1f;
    private volatile float noiseAdapt;
    private float lastReportedGain = 1f;

    // 15 ms Lookahead limiter ring buffer + O(1) monotonic deque for sliding window max
    private int lookaheadFrames;
    private float[] ringPcm = new float[0];
    private long[] dequeIdx = new long[0];
    private float[] dequeVal = new float[0];
    private int dequeHead;
    private int dequeTail;
    private int dequeSize;
    private long sampleCounter;
    private int ringWritePos;
    private float limGain = 1f;

    // Per-block scratch arrays for 3 bands
    private float[] lowBuf = new float[0];
    private float[] midBuf = new float[0];
    private float[] highBuf = new float[0];

    CarAudioV8Engine() {
        reset();
    }

    /** Called on seek/flush: clears lookahead ring, deque, biquad z1/z2, and limiter while preserving noiseAdapt and programDb. */
    void resetStreamBuffers() {
        limGain = 1f;
        ringWritePos = 0;
        kShelf.reset();
        kHpf.reset();
        lp250.reset();
        hp250.reset();
        lp3500.reset();
        hp3500.reset();
        presence2k4.reset();
        Arrays.fill(ringPcm, 0f);
        dequeHead = 0;
        dequeTail = 0;
        dequeSize = 0;
        sampleCounter = 0L;
    }

    /** Called on source/mode switch: resets program loudness baseline while preserving cabin noiseAdapt. */
    void resetSource() {
        programDb = TARGET_DB;
        programActiveMs = 0f;
        noSpeechMs = 0f;
        speechProb = 0f;
        softSpeechProb = 0f;
        lastProgMakeupDb = 0f;
        gateHoldRemainingMs = 0f;
        gateOpen = false;
        envLowDb = -24f;
        envMidDb = TARGET_DB;
        envHighDb = -26f;
        prevGainLow = 1f;
        prevGainMid = 1f;
        prevGainHigh = 1f;
        prevMidLift = 1f;
        lastReportedGain = 1f;
        lastPresenceGainDb = Float.NaN;
        resetStreamBuffers();
    }

    void reset() {
        noiseAdapt = 0f;
        resetSource();
    }

    private void ensureConfigured(int rate, int channels, int samples) {
        if (lowBuf.length < samples) {
            lowBuf = new float[samples];
            midBuf = new float[samples];
            highBuf = new float[samples];
        }
        if (rate == configuredRate && channels == configuredChannels) return;
        configuredRate = rate;
        configuredChannels = channels;

        kShelf.ensureChannels(channels);
        kHpf.ensureChannels(channels);
        lp250.ensureChannels(channels);
        hp250.ensureChannels(channels);
        lp3500.ensureChannels(channels);
        hp3500.ensureChannels(channels);
        presence2k4.ensureChannels(channels);
        kShelf.reset();
        kHpf.reset();
        lp250.reset();
        hp250.reset();
        lp3500.reset();
        hp3500.reset();
        presence2k4.reset();

        designKWeighting(rate);
        designLr2(LOW_MID_CROSSOVER_HZ, rate, lp250, hp250);
        designLr2(Math.min(3500.0, rate * 0.42), rate, lp3500, hp3500);
        designPresencePeak(2400.0, 1.1, 0.0, rate, presence2k4);
        lastPresenceGainDb = 0f;

        lookaheadFrames = Math.max(1, rate * LOOKAHEAD_MS / 1000);
        ringPcm = new float[lookaheadFrames * channels];
        dequeIdx = new long[lookaheadFrames];
        dequeVal = new float[lookaheadFrames];
        dequeHead = 0;
        dequeTail = 0;
        dequeSize = 0;
        sampleCounter = 0L;
        ringWritePos = 0;
        limGain = 1f;
    }

    /** ITU-R BS.1770 K-weighting coefficients for arbitrary sample rate via bilinear transform. */
    private void designKWeighting(int fs) {
        // Stage 1: Acoustic head high-shelf (+4 dB above ~1681.97 Hz, Q = 0.707175)
        double db = 3.999843853973347;
        double f0 = 1681.974450955533;
        double q = 0.7071752369554196;
        double k = Math.tan(Math.PI * f0 / fs);
        double vh = Math.pow(10.0, db / 20.0);
        double vb = Math.pow(vh, 0.4996667741545416);
        double a0 = 1.0 + k / q + k * k;
        kShelf.setCoeffs(
                (vh + vb * k / q + k * k) / a0,
                2.0 * (k * k - vh) / a0,
                (vh - vb * k / q + k * k) / a0,
                2.0 * (k * k - 1.0) / a0,
                (1.0 - k / q + k * k) / a0);

        // Stage 2: RLB high-pass (~38.135 Hz, Q = 0.500327)
        double f1 = 38.13547087602444;
        double q1 = 0.5003270373238773;
        double k1 = Math.tan(Math.PI * f1 / fs);
        double a0h = 1.0 + k1 / q1 + k1 * k1;
        kHpf.setCoeffs(
                1.0 / a0h,
                -2.0 / a0h,
                1.0 / a0h,
                2.0 * (k1 * k1 - 1.0) / a0h,
                (1.0 - k1 / q1 + k1 * k1) / a0h);
    }

    /** 2nd-order Linkwitz-Riley (cascaded 1st-order LP/HP): LP + (-HP) yields flat all-pass sum. */
    private static void designLr2(double fc, int fs, BiquadBank lp, BiquadBank hp) {
        double k = Math.tan(Math.PI * fc / fs);
        double norm = 1.0 / (1.0 + k);
        double lpB0 = k * norm;
        double hpB0 = norm;
        double a1Single = (k - 1.0) * norm;
        double a1 = 2.0 * a1Single;
        double a2 = a1Single * a1Single;
        lp.setCoeffs(lpB0 * lpB0, 2.0 * lpB0 * lpB0, lpB0 * lpB0, a1, a2);
        hp.setCoeffs(hpB0 * hpB0, -2.0 * hpB0 * hpB0, hpB0 * hpB0, a1, a2);
    }

    /** Audio EQ Cookbook peaking filter for highway vocal consonant presence (2.4 kHz, Q=1.1). */
    private static void designPresencePeak(double fc, double q, double gainDb, int fs, BiquadBank bank) {
        if (Math.abs(gainDb) < 0.01) {
            bank.setCoeffs(1.0, 0.0, 0.0, 0.0, 0.0);
            return;
        }
        double clampedFc = Math.min(fc, fs * 0.40);
        double a = Math.pow(10.0, gainDb / 40.0);
        double w0 = 2.0 * Math.PI * clampedFc / fs;
        double cosW0 = Math.cos(w0);
        double alpha = Math.sin(w0) / (2.0 * q);
        double a0 = 1.0 + alpha / a;
        bank.setCoeffs(
                (1.0 + alpha * a) / a0,
                (-2.0 * cosW0) / a0,
                (1.0 - alpha * a) / a0,
                (-2.0 * cosW0) / a0,
                (1.0 - alpha / a) / a0);
    }

    float currentNoiseAdapt() {
        return noiseAdapt;
    }

    /** Renderer-thread only. Processes up to 10 ms in-place with 15 ms lookahead peak limiting. */
    float process(float[] pcm, int frames, int channels, int rate, float userGain) {
        return process(pcm, frames, channels, rate, userGain, Float.NaN);
    }

    /** Renderer-thread only. Optional 50–250 Hz cabin noise floor (dBFS, or {@code NaN} when unavailable). */
    float process(float[] pcm, int frames, int channels, int rate, float userGain, float cabinNoiseFloorDb) {
        if (frames <= 0 || channels <= 0) return lastReportedGain;
        int count = frames * channels;
        if (userGain <= 0.0001f) {
            Arrays.fill(pcm, 0, count, 0f);
            Arrays.fill(ringPcm, 0f);
            dequeHead = 0;
            dequeTail = 0;
            dequeSize = 0;
            sampleCounter = 0L;
            kShelf.reset();
            kHpf.reset();
            lp250.reset();
            hp250.reset();
            lp3500.reset();
            hp3500.reset();
            presence2k4.reset();
            prevGainLow = 0f;
            prevGainMid = 0f;
            prevGainHigh = 0f;
            prevMidLift = 1f;
            limGain = 1f;
            lastReportedGain = 0f;
            return 0f;
        }

        int safeRate = Math.max(8000, rate);
        ensureConfigured(safeRate, channels, count);

        // 1. K-weighting sidechain + LR2 3-band split in a single pass
        double kEnergy = 0d, lowEnergy = 0d, midEnergy = 0d, highEnergy = 0d;
        double vocalLowEnergy = 0d, vocalMidEnergyAll = 0d, vocalHighEnergy = 0d;
        double vocalMidEnergy = 0d, vocalSideEnergy = 0d;
        double centerMidEnergy = 0d, surroundMidEnergy = 0d;
        boolean multichannel = channels >= 6;
        for (int frame = 0; frame < frames; frame++) {
            int base = frame * channels;
            for (int ch = 0; ch < channels; ch++) {
                int idx = base + ch;
                float x = pcm[idx];
                float kVal = kHpf.step(ch, kShelf.step(ch, x));
                kEnergy += (double) kVal * kVal;

                float low = lp250.step(ch, x);
                float midHigh = -hp250.step(ch, x);
                float mid = lp3500.step(ch, midHigh);
                float high = -hp3500.step(ch, midHigh);

                lowBuf[idx] = low;
                midBuf[idx] = mid;
                highBuf[idx] = high;

                double le = (double) low * low;
                double me = (double) mid * mid;
                double he = (double) high * high;
                lowEnergy += le;
                midEnergy += me;
                highEnergy += he;

                if (multichannel && ch != 3) {
                    // Exclude LFE (ch == 3) from vocalRatio; compare Center (ch == 2) vs surround channels (ch >= 4).
                    vocalLowEnergy += le;
                    vocalMidEnergyAll += me;
                    vocalHighEnergy += he;
                    if (ch == 2) {
                        centerMidEnergy += me;
                    } else if (ch >= 4) {
                        surroundMidEnergy += me;
                    }
                }
            }
            if (channels == 2) {
                float ml = midBuf[base];
                float mr = midBuf[base + 1];
                float m = 0.5f * (ml + mr);
                float s = 0.5f * (ml - mr);
                vocalMidEnergy += (double) m * m;
                vocalSideEnergy += (double) s * s;
            }
        }

        float invCount = 1f / count;
        float kDb = (float) (10d * Math.log10(Math.max(1e-12, kEnergy * invCount)));
        float lowDbRaw = (float) (10d * Math.log10(Math.max(1e-12, lowEnergy * invCount)));
        float midDbRaw = (float) (10d * Math.log10(Math.max(1e-12, midEnergy * invCount)));
        float highDbRaw = (float) (10d * Math.log10(Math.max(1e-12, highEnergy * invCount)));

        double totalBandE = (multichannel
                ? (vocalLowEnergy + vocalMidEnergyAll + vocalHighEnergy)
                : (lowEnergy + midEnergy + highEnergy)) + 1e-12;
        float vocalRatio = (float) ((multichannel ? vocalMidEnergyAll : midEnergy) / totalBandE);
        float centerRatio;
        if (channels == 2) {
            centerRatio = (float) (vocalMidEnergy / (vocalMidEnergy + vocalSideEnergy + 1e-12));
        } else if (multichannel) {
            double avgSurroundEnergy = surroundMidEnergy / Math.max(1, channels - 4);
            centerRatio = (float) (centerMidEnergy / (centerMidEnergy + avgSurroundEnergy + 1e-12));
        } else {
            centerRatio = 1.0f;
        }
        boolean centerSpeechOk = channels == 2 ? (centerRatio > CENTER_RATIO_MIN)
                : (!multichannel || centerRatio > 0.45f);
        boolean centerSoftOk = channels == 2 ? (centerRatio > SOFT_CENTER_RATIO_MIN)
                : (!multichannel || centerRatio > 0.48f);
        boolean isSpeech = kDb > SPEECH_GATE_DB && vocalRatio > VOCAL_RATIO_MIN && centerSpeechOk;
        boolean isSoftSpeech = kDb > SOFT_SPEECH_GATE_DB && vocalRatio > SOFT_VOCAL_RATIO_MIN && centerSoftOk;

        float ms = frames * 1000f / safeRate;
        speechProb = follow(speechProb, isSpeech ? 1f : 0f, ms, isSpeech ? 80f : 300f);
        softSpeechProb = follow(softSpeechProb, isSoftSpeech ? 1f : 0f, ms, isSoftSpeech ? 60f : 260f);

        // Phase 2: Slow cabin road-noise adaptation (12 s rise / 15 s fall; NaN or <= -64 dBFS -> 0).
        float targetAdapt = Float.isNaN(cabinNoiseFloorDb)
                ? 0f
                : clamp((cabinNoiseFloorDb - NOISE_FLOOR_QUIET_DB)
                        / (NOISE_FLOOR_HIGH_DB - NOISE_FLOOR_QUIET_DB), 0f, 1f);
        noiseAdapt = follow(noiseAdapt, targetAdapt, ms,
                targetAdapt > noiseAdapt ? NOISE_ADAPT_ATTACK_MS : NOISE_ADAPT_RELEASE_MS);
        if (targetAdapt == 0f && noiseAdapt < 0.001f) noiseAdapt = 0f;
        float effectiveTargetDb = TARGET_DB + NOISE_ADAPT_TARGET_LIFT_DB * noiseAdapt;
        float effectiveMaxProgBoostDb = MAX_PROG_BOOST_DB + NOISE_ADAPT_BOOST_HEADROOM_DB * noiseAdapt;
        float effectiveMidCapDb = 11.5f + NOISE_ADAPT_BOOST_HEADROOM_DB * noiseAdapt;
        float effectiveMidLocalMaxDb = MID_MAX_LOCAL_BOOST_DB + NOISE_ADAPT_MID_LOCAL_LIFT_DB * noiseAdapt;
        float effectiveMidSideLiftDb = MAX_MID_SIDE_LIFT_DB + NOISE_ADAPT_MID_SIDE_LIFT_DB * noiseAdapt;

        // 2. Dialog-Gated Program Loudness Leveler
        float progMakeupDb;
        if (kDb > GATE_DB) {
            gateOpen = true;
            gateHoldRemainingMs = GATE_HOLD_MS;
            if (isSpeech) {
                noSpeechMs = 0f;
                if (programActiveMs == 0f) {
                    programDb = kDb;
                } else {
                    float tc = programActiveMs < PROG_BOOTSTRAP_MS
                            ? PROG_FAST_MS
                            : (kDb > programDb ? PROG_ATTACK_MS : PROG_RELEASE_MS);
                    programDb = follow(programDb, kDb, ms, tc);
                }
                programActiveMs += ms;
            } else {
                noSpeechMs += ms;
                // Pure music / instrumental fallback after 15 s without speech
                if (noSpeechMs > MUSIC_FALLBACK_MS && kDb > -38f) {
                    programDb = follow(programDb, kDb, ms, MUSIC_FALLBACK_TC_MS);
                }
            }
            float targetMakeupDb = clamp(effectiveTargetDb - programDb, -MAX_PROG_CUT_DB, effectiveMaxProgBoostDb);
            // Smooth gate re-entry so whispered dialogue after a pause never snaps gain in 10 ms.
            lastProgMakeupDb = follow(lastProgMakeupDb, targetMakeupDb, ms, GATE_REOPEN_SMOOTH_MS);
            progMakeupDb = lastProgMakeupDb;
        } else if (gateOpen && gateHoldRemainingMs > 0f) {
            gateHoldRemainingMs = Math.max(0f, gateHoldRemainingMs - ms);
            progMakeupDb = lastProgMakeupDb;
        } else if (gateOpen) {
            lastProgMakeupDb = follow(lastProgMakeupDb, 0f, ms, GATE_RELEASE_MS);
            if (Math.abs(lastProgMakeupDb) < 0.05f) {
                lastProgMakeupDb = 0f;
                gateOpen = false;
            }
            progMakeupDb = lastProgMakeupDb;
        } else {
            progMakeupDb = 0f;
            lastProgMakeupDb = 0f;
        }

        // 3. 3-Band Independent Multiband Compression
        float lNorm = lowDbRaw + progMakeupDb;
        float mNorm = midDbRaw + progMakeupDb;
        float hNorm = highDbRaw + progMakeupDb;

        envLowDb = follow(envLowDb, lNorm, ms, lNorm > envLowDb ? 80f : 400f);
        // Under highway road noise, gently trim <110 Hz sub-bass rumble (-1.2 dB) without touching male vocals.
        float lowLocalDb = -Math.min(7.0f, Math.max(0f, envLowDb - (-16.0f)) * 0.55f)
                - NOISE_ADAPT_LOW_CUT_DB * noiseAdapt;

        // Faster vocal-band upward envelope (140 ms attack / 450 ms release) so short soft sentences
        // become immediately audible without dragging breaths/ambience up (gated by softSpeechProb).
        envMidDb = follow(envMidDb, mNorm, ms, mNorm > envMidDb ? 140f : 450f);
        float midTarget = effectiveTargetDb - 1.0f;
        float midLocalDb;
        if (envMidDb < midTarget - MID_DEADBAND_DB) {
            float sighKnee = midTarget - ANTI_SIGH_BELOW_TARGET_DB;
            float rawLift;
            if (envMidDb < sighKnee) {
                float taper = Math.max(0f, 1f - (sighKnee - envMidDb) / ANTI_SIGH_TAPER_SPAN_DB);
                float maxKneeBoost = Math.min(effectiveMidLocalMaxDb,
                        (ANTI_SIGH_BELOW_TARGET_DB - MID_DEADBAND_DB) * MID_UP_SLOPE);
                rawLift = maxKneeBoost * taper;
            } else {
                rawLift = Math.min(effectiveMidLocalMaxDb,
                        (midTarget - MID_DEADBAND_DB - envMidDb) * MID_UP_SLOPE);
            }
            // Speech-gated upward vocal compression: full lift on centered soft dialogue sentences,
            // minimal lift on breaths, wind, or wide-stereo background ambience.
            midLocalDb = rawLift * (0.15f + 0.85f * softSpeechProb);
        } else if (envMidDb > midTarget + MID_DEADBAND_DB) {
            midLocalDb = -Math.min(3.5f, (envMidDb - (midTarget + MID_DEADBAND_DB)) * 0.35f);
        } else {
            midLocalDb = 0f;
        }

        envHighDb = follow(envHighDb, hNorm, ms, hNorm > envHighDb ? 60f : 350f);
        float highLocalDb = -Math.min(4.0f, Math.max(0f, envHighDb - (-19.5f)) * 0.35f);

        // Keep low (<250 Hz) and high (>3.5 kHz) caps strictly restrained so whispers & SBR highs stay clean.
        float endGainLow = userGain * dbToLinear(clamp(progMakeupDb + lowLocalDb, -12f, 10.0f));
        float endGainMid = userGain * dbToLinear(clamp(progMakeupDb + midLocalDb, -10f, effectiveMidCapDb));
        float endGainHigh = userGain * dbToLinear(clamp(progMakeupDb + highLocalDb, -10f, 10.0f));
        float vocalPresence = Math.max(speechProb, softSpeechProb);
        float endMidLift = channels == 2 ? dbToLinear(effectiveMidSideLiftDb * vocalPresence) : 1f;

        // Highway-only 2.4 kHz wide-Q vocal presence boost on midBuf (0 dB bypassed when parked).
        float presenceGainDb = NOISE_ADAPT_PRESENCE_DB * noiseAdapt;
        if (presenceGainDb >= 0.02f) {
            if (Float.isNaN(lastPresenceGainDb) || Math.abs(presenceGainDb - lastPresenceGainDb) >= 0.05f) {
                designPresencePeak(2400.0, 1.1, presenceGainDb, safeRate, presence2k4);
                lastPresenceGainDb = presenceGainDb;
            }
            for (int frame = 0; frame < frames; frame++) {
                int base = frame * channels;
                for (int ch = 0; ch < channels; ch++) {
                    int idx = base + ch;
                    midBuf[idx] = presence2k4.step(ch, midBuf[idx]);
                }
            }
        } else if (lastPresenceGainDb != 0f) {
            designPresencePeak(2400.0, 1.1, 0.0, safeRate, presence2k4);
            presence2k4.reset();
            lastPresenceGainDb = 0f;
        }

        // 4. Recombine 3 bands + Mid/Side center-vocal lift + 15 ms Lookahead Peak Limiter
        float invFrames = 1f / frames;
        float limAtt = (float) Math.exp(-1d / (safeRate * LIM_ATTACK_SEC));
        float limRel = (float) Math.exp(-1d / (safeRate * LIM_RELEASE_SEC));
        float gLim = limGain;
        int la = lookaheadFrames;
        int wPos = ringWritePos;

        for (int frame = 0; frame < frames; frame++) {
            float t = (frame + 1) * invFrames;
            float gl = prevGainLow + (endGainLow - prevGainLow) * t;
            float gm = prevGainMid + (endGainMid - prevGainMid) * t;
            float gh = prevGainHigh + (endGainHigh - prevGainHigh) * t;
            int base = frame * channels;

            // Compute recombined sample for this frame and track incoming frame peak
            float incomingPeak = 0f;
            int ringBase = wPos * channels;

            if (channels == 2) {
                float ml = midBuf[base];
                float mr = midBuf[base + 1];
                float mLift = prevMidLift + (endMidLift - prevMidLift) * t;
                float midCenter = 0.5f * (ml + mr) * mLift;
                float midSide = 0.5f * (ml - mr);
                float outL = lowBuf[base] * gl + (midCenter + midSide) * gm + highBuf[base] * gh;
                float outR = lowBuf[base + 1] * gl + (midCenter - midSide) * gm + highBuf[base + 1] * gh;

                // Read 15 ms delayed frame from ring before overwriting with incoming frame
                float delL = ringPcm[ringBase];
                float delR = ringPcm[ringBase + 1];
                ringPcm[ringBase] = outL;
                ringPcm[ringBase + 1] = outR;
                incomingPeak = Math.max(Math.abs(outL), Math.abs(outR));
                float windowPeak = pushWindowMax(incomingPeak);
                float targetLim = windowPeak > CEILING ? CEILING / windowPeak : 1f;
                gLim = targetLim < gLim
                        ? targetLim + (gLim - targetLim) * limAtt
                        : targetLim + (gLim - targetLim) * limRel;
                float delPeak = Math.max(Math.abs(delL), Math.abs(delR));
                if (delPeak * gLim > CEILING) gLim = CEILING / delPeak;
                pcm[base] = delL * gLim;
                pcm[base + 1] = delR * gLim;
            } else {
                float delPeak = 0f;
                for (int ch = 0; ch < channels; ch++) {
                    int idx = base + ch;
                    float outVal = lowBuf[idx] * gl + midBuf[idx] * gm + highBuf[idx] * gh;
                    float delVal = ringPcm[ringBase + ch];
                    ringPcm[ringBase + ch] = outVal;
                    pcm[idx] = delVal; // temporarily hold delayed sample
                    float aIn = Math.abs(outVal);
                    if (aIn > incomingPeak) incomingPeak = aIn;
                    float aDel = Math.abs(delVal);
                    if (aDel > delPeak) delPeak = aDel;
                }
                float windowPeak = pushWindowMax(incomingPeak);
                float targetLim = windowPeak > CEILING ? CEILING / windowPeak : 1f;
                gLim = targetLim < gLim
                        ? targetLim + (gLim - targetLim) * limAtt
                        : targetLim + (gLim - targetLim) * limRel;
                if (delPeak * gLim > CEILING) gLim = CEILING / delPeak;
                if (gLim < 1f) {
                    for (int ch = 0; ch < channels; ch++) pcm[base + ch] *= gLim;
                }
            }

            wPos++;
            if (wPos >= la) wPos = 0;
        }

        kShelf.flushSubnormals();
        kHpf.flushSubnormals();
        lp250.flushSubnormals();
        hp250.flushSubnormals();
        lp3500.flushSubnormals();
        hp3500.flushSubnormals();
        presence2k4.flushSubnormals();

        ringWritePos = wPos;
        limGain = gLim;
        prevGainLow = endGainLow;
        prevGainMid = endGainMid;
        prevGainHigh = endGainHigh;
        prevMidLift = endMidLift;
        lastReportedGain = endGainMid * gLim;
        return lastReportedGain;
    }

    /** O(1) amortized sliding-window maximum over the last {@code lookaheadFrames} frames. */
    private float pushWindowMax(float peak) {
        int cap = lookaheadFrames;
        long idx = sampleCounter++;
        long minValidIdx = idx - cap + 1L;
        while (dequeSize > 0 && dequeIdx[dequeHead] < minValidIdx) {
            dequeHead++;
            if (dequeHead == cap) dequeHead = 0;
            dequeSize--;
        }
        while (dequeSize > 0) {
            int back = dequeTail == 0 ? cap - 1 : dequeTail - 1;
            if (dequeVal[back] > peak) break;
            dequeTail = back;
            dequeSize--;
        }
        dequeIdx[dequeTail] = idx;
        dequeVal[dequeTail] = peak;
        dequeTail++;
        if (dequeTail == cap) dequeTail = 0;
        dequeSize++;
        return dequeVal[dequeHead];
    }

    private static float follow(float current, float target, float ms, float timeConstantMs) {
        float alpha = (float) Math.exp(-ms / timeConstantMs);
        return current * alpha + target * (1f - alpha);
    }

    private static float clamp(float value, float min, float max) {
        return Math.max(min, Math.min(max, value));
    }

    private static float dbToLinear(float db) {
        return (float) Math.pow(10d, db / 20d);
    }
}
