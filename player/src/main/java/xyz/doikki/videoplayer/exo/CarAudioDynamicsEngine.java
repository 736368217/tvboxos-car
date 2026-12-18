package xyz.doikki.videoplayer.exo;

import java.util.Arrays;

/**
 * Per-sink, channel-linked clarity-first car audio dynamics processor and smooth per-sample peak
 * limiter.
 *
 * <p>v6 on-car clarity-first calibration (r102, correcting v5 over-compression observed in real B01
 * driving recording {@code 标准录音 11.mp3}):
 * <ol>
 *   <li><b>250 Hz first-order sidechain high-pass</b> (detection only, audio path untouched) keeps
 *       low-frequency rumble/BGM from misleading vocal loudness estimation.</li>
 *   <li><b>Stage 1 — Slow source-adaptive program leveler</b>: tracks long-term speech/music
 *       loudness strictly above -38 dBFS (1200 ms bootstrap for the first 3 s, then 10 s slow
 *       tracking) toward a headroom-safe target (-21.5 dBFS balanced / -19.5 dBFS highway). This
 *       aligns quiet anime masters ({@code 乱马} -32 dB, {@code 穹顶} -28 dB, {@code 暗部少女}
 *       -24 dB) and hot music (-13.5 dB) while keeping peak limiter hits &lt; 0.6% so normal speech
 *       never clips or triggers secondary B01 ADSP DRC muddiness.</li>
 *   <li><b>Stage 2 — Transparent deadband + anti-sigh gentle DRC</b>: normal speech within
 *       &plusmn;2 dB of target passes at 0 dB local gain (preserving original 14-15 dB crest
 *       factor). Mild upward lift (+3.0 / +4.0 dB) supports quiet dialogue, while signals dropping
 *       below target - 12 dB (sighs, breaths, ambient hiss) smoothly taper local boost back to 0 dB
 *       so sighs are never artificially amplified.</li>
 *   <li><b>1200 ms noise-gate hold</b> (-48 dBFS gate) prevents short dialogue pauses from
 *       dropping out, then releases smoothly (500 ms) during sustained silence.</li>
 *   <li><b>Lossless -1.5 dBFS ceiling</b> guarded per sample with the 80 ms peak limiter.</li>
 * </ol>
 */
public final class CarAudioDynamicsEngine {
    public enum Mode {
        ORIGINAL(-1, "原始声音", -19.0f, 0f, 0f, 0f, 0f, 0f, 0f, 250f, 900f, 0f),
        OFF(0, "关闭", -19.0f, 0f, 0f, 0f, 0f, 0f, 0f, 250f, 900f, 0f),
        CAR_BALANCED(1, "车载均衡", -19.0f, 16.5f, 6.0f, 0.34f, 3.5f, 0.35f, 3.5f, 250f, 900f, 18.0f),
        CAR_HIGHWAY(2, "高速压缩", -17.5f, 18.0f, 6.0f, 0.40f, 4.2f, 0.45f, 4.5f, 200f, 750f, 19.5f),
        CAR_DIALOGUE_V8(3, "智能音效", -20.5f, 10.5f, 6.0f, 0.18f, 1.2f, 0.35f, 3.5f, 220f, 850f, 11.5f);

        public final int id;
        public final String label;
        final float targetProgramDb, maxProgramBoostDb, maxProgramCutDb;
        final float upSlope, maxLocalBoostDb, downSlope, maxLocalCutDb;
        final float attackMs, releaseMs, maxTotalBoostDb;

        Mode(int id, String label,
                float targetProgramDb, float maxProgramBoostDb, float maxProgramCutDb,
                float upSlope, float maxLocalBoostDb, float downSlope, float maxLocalCutDb,
                float attackMs, float releaseMs, float maxTotalBoostDb) {
            this.id = id;
            this.label = label;
            this.targetProgramDb = targetProgramDb;
            this.maxProgramBoostDb = maxProgramBoostDb;
            this.maxProgramCutDb = maxProgramCutDb;
            this.upSlope = upSlope;
            this.maxLocalBoostDb = maxLocalBoostDb;
            this.downSlope = downSlope;
            this.maxLocalCutDb = maxLocalCutDb;
            this.attackMs = attackMs;
            this.releaseMs = releaseMs;
            this.maxTotalBoostDb = maxTotalBoostDb;
        }

        /** The saved DRC preset is independent of the master Original/Enhanced toggle. */
        public static Mode fromPreference(Object saved, Object legacyMatch) {
            if (saved != null) {
                switch (String.valueOf(saved)) {
                    case "0": return OFF;
                    case "1": return CAR_BALANCED;
                    case "2": return CAR_HIGHWAY;
                    case "3": return CAR_DIALOGUE_V8;
                    default: break;
                }
            }
            return "false".equalsIgnoreCase(String.valueOf(legacyMatch)) ? OFF : CAR_BALANCED;
        }

        public Mode nextPreset() {
            return this == OFF ? CAR_BALANCED
                    : this == CAR_BALANCED ? CAR_HIGHWAY
                    : this == CAR_HIGHWAY ? CAR_DIALOGUE_V8 : OFF;
        }
    }

    /** Measured on the B01: -1.5 dBFS with 0.2-0.4% THD, i.e. the lossless ceiling. */
    public static final float SAMPLE_PEAK_CEILING = 0.841395f;
    private static final float GATE_DB = -48f;
    private static final float PROGRAM_GATE_DB = -42f;
    private static final float PROGRAM_BOOTSTRAP_MS = 3000f;
    private static final float PROGRAM_FAST_MS = 1200f;
    private static final float PROGRAM_ATTACK_MS = 18000f;
    private static final float PROGRAM_RELEASE_MS = 6000f;
    private static final float DEADBAND_DB = 2.0f;
    private static final float ANTI_SIGH_BELOW_TARGET_DB = 12.0f;
    private static final float ANTI_SIGH_TAPER_SPAN_DB = 6.0f;
    private static final float GATE_HOLD_MS = 1200f;
    private static final float GATE_RELEASE_MS = 500f;
    private static final float SIDECHAIN_HPF_HZ = 250f;
    private static final float LIMITER_RELEASE_SEC = 0.080f;

    private float envDb, programDb, programActiveMs, lastGain, limiterGain, lastGainDb, gateHoldRemainingMs;
    private boolean gateOpen;
    private float[] scPrevX = new float[0];
    private float[] scPrevY = new float[0];
    private final CarAudioV8Engine v8Engine = new CarAudioV8Engine();

    CarAudioDynamicsEngine() { reset(); }

    private void resetLegacyState() {
        envDb = -19.0f;
        programDb = -19.0f;
        programActiveMs = 0f;
        lastGain = 1f;
        limiterGain = 1f;
        lastGainDb = 0f;
        gateHoldRemainingMs = 0f;
        gateOpen = false;
        Arrays.fill(scPrevX, 0f);
        Arrays.fill(scPrevY, 0f);
    }

    void resetStreamBuffers() {
        resetLegacyState();
        if (v8Engine != null) v8Engine.resetStreamBuffers();
    }

    void resetSource() {
        resetLegacyState();
        if (v8Engine != null) v8Engine.resetSource();
    }

    void reset() {
        resetLegacyState();
        if (v8Engine != null) v8Engine.reset();
    }

    float v8NoiseAdapt() {
        return v8Engine.currentNoiseAdapt();
    }

    float v8ComfortCutDb() { return v8Engine.currentComfortCutDb(); }

    void setPlaybackSpeed(float speed) { v8Engine.setPlaybackSpeed(speed); }

    /** Renderer-thread only. Process up to 10 ms, using one gain for every channel of a frame. */
    float process(float[] pcm, int frames, int channels, int rate, Mode mode, float userGain) {
        return process(pcm, frames, channels, rate, mode, userGain, Float.NaN);
    }

    /** Renderer-thread only. Optional 50–250 Hz cabin noise floor (dBFS, or {@code NaN} when unavailable). */
    float process(float[] pcm, int frames, int channels, int rate, Mode mode, float userGain, float cabinNoiseFloorDb) {
        if (frames <= 0 || channels <= 0) return lastGain;
        int count = frames * channels;
        // V8 must see mute too; otherwise its 15 ms delay line replays pre-mute audio.
        if (mode == Mode.CAR_DIALOGUE_V8) {
            lastGain = v8Engine.process(pcm, frames, channels, rate, userGain, cabinNoiseFloorDb);
            limiterGain = 1f;
            return lastGain;
        }
        if (userGain <= 0.0001f) {
            Arrays.fill(pcm, 0, count, 0f);
            lastGain = 0f;
            limiterGain = 1f;
            return 0f;
        }
        boolean dynamics = mode != Mode.OFF && mode != Mode.ORIGINAL;
        if (!dynamics) {
            // Manual gain is a direct, state-free gain. Above 100% one block-wide scale keeps the
            // ceiling and the channel balance without ducking later quiet passages.
            float peak = 0f;
            for (int i = 0; i < count; i++) {
                float value = pcm[i] * userGain;
                pcm[i] = value;
                float magnitude = Math.abs(value);
                if (magnitude > peak) peak = magnitude;
            }
            float applied = userGain;
            if (userGain > 1.0001f && peak > SAMPLE_PEAK_CEILING) {
                applied = userGain * (SAMPLE_PEAK_CEILING / peak);
                float scale = applied / userGain;
                for (int i = 0; i < count; i++) pcm[i] *= scale;
            }
            lastGain = applied;
            limiterGain = 1f;
            return applied;
        }

        int safeRate = Math.max(8000, rate);
        if (scPrevX.length != channels) {
            scPrevX = new float[channels];
            scPrevY = new float[channels];
        }
        // First-order 250 Hz high-pass on the sidechain only (audio path remains full-range).
        float hpfAlpha = 1f / (1f + 2f * (float) Math.PI * SIDECHAIN_HPF_HZ / safeRate);
        double scEnergy = 0;
        for (int frame = 0; frame < frames; frame++) {
            int base = frame * channels;
            for (int ch = 0; ch < channels; ch++) {
                float x = pcm[base + ch];
                float y = hpfAlpha * (scPrevY[ch] + x - scPrevX[ch]);
                scPrevX[ch] = x;
                scPrevY[ch] = y;
                scEnergy += (double) y * y;
            }
        }
        float rmsDb = (float) (10d * Math.log10(Math.max(1e-12, scEnergy / count)));
        float ms = frames * 1000f / safeRate;
        float start = lastGain;
        float gainDb;
        if (rmsDb > GATE_DB) {
            if (!gateOpen) {
                envDb = programActiveMs == 0f ? rmsDb : programDb;
                gateOpen = true;
            }
            gateHoldRemainingMs = GATE_HOLD_MS;

            // Stage 1: Slow program loudness tracker on genuine speech/music only (> -38 dBFS),
            // so sighs, breaths, and quiet pauses never pull the program baseline down.
            if (rmsDb > PROGRAM_GATE_DB) {
                if (programActiveMs == 0f) {
                    programDb = rmsDb;
                } else {
                    float progTc = programActiveMs < PROGRAM_BOOTSTRAP_MS
                            ? PROGRAM_FAST_MS
                            : (rmsDb > programDb ? PROGRAM_ATTACK_MS : PROGRAM_RELEASE_MS);
                    programDb = follow(programDb, rmsDb, ms, progTc);
                }
                programActiveMs += ms;
            }
            float programMakeupDb = Math.max(-mode.maxProgramCutDb,
                    Math.min(mode.maxProgramBoostDb, mode.targetProgramDb - programDb));

            // Stage 2: Gentle local dynamics with +/-2 dB transparent deadband and anti-sigh taper.
            envDb = follow(envDb, rmsDb, ms, rmsDb > envDb ? mode.attackMs : mode.releaseMs);
            float normEnvDb = envDb + programMakeupDb;
            float localDb;
            if (normEnvDb < mode.targetProgramDb - DEADBAND_DB) {
                float sighKneeDb = mode.targetProgramDb - ANTI_SIGH_BELOW_TARGET_DB;
                if (normEnvDb < sighKneeDb) {
                    float taper = Math.max(0f, 1f - (sighKneeDb - normEnvDb) / ANTI_SIGH_TAPER_SPAN_DB);
                    float maxKneeBoost = Math.min(mode.maxLocalBoostDb,
                            (ANTI_SIGH_BELOW_TARGET_DB - DEADBAND_DB) * mode.upSlope);
                    localDb = maxKneeBoost * taper;
                } else {
                    float deficit = (mode.targetProgramDb - DEADBAND_DB) - normEnvDb;
                    localDb = Math.min(mode.maxLocalBoostDb, deficit * mode.upSlope);
                }
            } else if (normEnvDb > mode.targetProgramDb + DEADBAND_DB) {
                float excess = normEnvDb - (mode.targetProgramDb + DEADBAND_DB);
                localDb = -Math.min(mode.maxLocalCutDb, excess * mode.downSlope);
            } else {
                localDb = 0f;
            }

            float minTotalDb = -(mode.maxProgramCutDb + mode.maxLocalCutDb);
            gainDb = Math.max(minTotalDb, Math.min(mode.maxTotalBoostDb, programMakeupDb + localDb));
            lastGainDb = gainDb;
        } else if (gateOpen && gateHoldRemainingMs > 0f) {
            // Short dialogue pause: hold the current gain so the next line does not drop out.
            gateHoldRemainingMs = Math.max(0f, gateHoldRemainingMs - ms);
            gainDb = lastGainDb;
        } else if (gateOpen) {
            // Sustained silence / noise floor beyond hold: smoothly release back to unity.
            lastGainDb = follow(lastGainDb, 0f, ms, GATE_RELEASE_MS);
            if (Math.abs(lastGainDb) < 0.05f) {
                lastGainDb = 0f;
                gateOpen = false;
                envDb = programDb;
            }
            gainDb = lastGainDb;
        } else {
            // Cold below gate: leave noise floor untouched at unity.
            gainDb = 0f;
            lastGainDb = 0f;
        }
        float end = userGain * dbToLinear(gainDb);

        // Per-sample limiter: attack inside the offending sample, 80 ms smooth release.
        float release = (float) Math.exp(-1d / (safeRate * LIMITER_RELEASE_SEC));
        float invFrames = 1f / frames;
        float limiter = limiterGain;
        for (int frame = 0; frame < frames; frame++) {
            float gain = start + (end - start) * ((frame + 1) * invFrames);
            int base = frame * channels;
            float framePeak = 0f;
            for (int channel = 0; channel < channels; channel++) {
                float value = pcm[base + channel] * gain;
                pcm[base + channel] = value;
                float magnitude = Math.abs(value);
                if (magnitude > framePeak) framePeak = magnitude;
            }
            if (framePeak > SAMPLE_PEAK_CEILING) {
                float needed = SAMPLE_PEAK_CEILING / framePeak;
                if (needed < limiter) limiter = needed;
            } else {
                limiter = 1f + (limiter - 1f) * release;
            }
            if (limiter < 1f) {
                for (int channel = 0; channel < channels; channel++) pcm[base + channel] *= limiter;
            }
        }
        lastGain = end;
        limiterGain = limiter;
        return end * limiter;
    }

    private static float follow(float from, float to, float ms, float timeConstant) {
        return to + (from - to) * (float) Math.exp(-ms / timeConstant);
    }

    private static float dbToLinear(float db) {
        return (float) Math.pow(10, db / 20f);
    }
}
