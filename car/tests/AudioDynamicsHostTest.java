import com.google.android.exoplayer2.C;
import com.google.android.exoplayer2.audio.AudioProcessor.AudioFormat;
import xyz.doikki.videoplayer.exo.AudioGainProcessor;
import xyz.doikki.videoplayer.exo.CarAudioDynamicsEngine;
import xyz.doikki.videoplayer.exo.CarAudioDynamicsEngine.Mode;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.Locale;

/**
 * Runs the production PCM processor on deterministic quiet/loud/pause/silence/sigh/rumble/cross-source
 * transitions.
 *
 * <p>r102 (v6) expectations: quiet and hot sources align to a headroom-safe target (-21.5 / -19.5 dBFS
 * sidechain) without clipping normal speech, whispers/sighs below speech level taper local boost back
 * toward 0 dB instead of being amplified, short dialogue pauses hold gain for 1.2 s, sustained noise
 * floor releases to unity, and no sample ever leaves the -1.5 dBFS ceiling.</p>
 */
public final class AudioDynamicsHostTest {
    private static int checks;
    private static void check(boolean condition, String label) {
        checks++;
        if (!condition) throw new AssertionError(label);
    }
    private static short[] tone(int rate, int channels, int ms, double amplitude) {
        return toneFreq(rate, channels, ms, amplitude, 500.0);
    }
    private static short[] toneFreq(int rate, int channels, int ms, double amplitude, double hz) {
        short[] pcm = new short[rate * ms / 1000 * channels];
        for (int f = 0; f < pcm.length / channels; f++) {
            short v = (short) Math.round(32767 * amplitude * Math.sin(2 * Math.PI * hz * f / rate));
            Arrays.fill(pcm, f * channels, (f + 1) * channels, v);
        }
        return pcm;
    }
    /** Synthesizes a 3-harmonic centered voice signal normalized to the same RMS as a single sine of {@code amplitude}. */
    private static short[] harmonicVoice(int rate, int channels, int ms, double amplitude,
            double f1, double w1, double f2, double w2, double f3, double w3) {
        double rmsScale = Math.sqrt(w1 * w1 + w2 * w2 + w3 * w3);
        short[] pcm = new short[rate * ms / 1000 * channels];
        for (int f = 0; f < pcm.length / channels; f++) {
            double s = (w1 * Math.sin(2 * Math.PI * f1 * f / rate)
                    + w2 * Math.sin(2 * Math.PI * f2 * f / rate)
                    + w3 * Math.sin(2 * Math.PI * f3 * f / rate)) / rmsScale;
            short v = (short) Math.round(32767 * amplitude * s);
            Arrays.fill(pcm, f * channels, (f + 1) * channels, v);
        }
        return pcm;
    }
    private static short[] run(AudioGainProcessor p, short[] pcm) {
        ByteBuffer input = ByteBuffer.allocateDirect(pcm.length * 2).order(ByteOrder.nativeOrder());
        input.asShortBuffer().put(pcm);
        p.queueInput(input);
        ByteBuffer output = p.getOutput();
        if (input.hasRemaining() || output.remaining() != pcm.length * 2) throw new AssertionError("PCM framing");
        short[] samples = new short[pcm.length];
        output.asShortBuffer().get(samples);
        return samples;
    }
    private static double db(short[] pcm, int from) {
        double energy = 0;
        for (int i = from; i < pcm.length; i++) energy += (double) pcm[i] * pcm[i] / (32768d * 32768d);
        return 10 * Math.log10(energy / (pcm.length - from));
    }
    private static int peak(short[] pcm) {
        int max = 0;
        for (short v : pcm) max = Math.max(max, Math.abs((int) v));
        return max;
    }
    private static short[] settle(AudioGainProcessor p, short[] pcm, int packets) {
        short[] out = run(p, pcm);
        for (int i = 0; i < packets; i++) out = run(p, pcm);
        return out;
    }
    private static void exercise(Mode mode, int rate, int channels,
            float minQuietOutDb, float maxQuietOutDb, float minLoudCut, float maxLoudCut) throws Exception {
        AudioGainProcessor p = AudioGainProcessor.create();
        p.setMode(mode);
        p.configure(new AudioFormat(rate, channels, C.ENCODING_PCM_16BIT));
        p.flush();
        short[] quiet = tone(rate, channels, 100, .04472136); // -30 dBFS RMS (quiet anime)
        short[] loud = tone(rate, channels, 100, .5630f);     // -8 dBFS RMS (hot/loud)
        short[] noise = tone(rate, channels, 100, .0005);     // -69 dBFS RMS
        short[] silence = new short[quiet.length];
        float ceiling = CarAudioDynamicsEngine.SAMPLE_PEAK_CEILING * 32768;

        // 1. Cold noise floor stays strictly at unity.
        check(Arrays.equals(noise, run(p, noise)), "noise below gate stays at unity from cold");

        // 2. Quiet source automatically levels up to the mode's headroom-safe target.
        short[] settledQuiet = settle(p, quiet, 60);
        double qi = db(quiet, 0), qo = db(settledQuiet, 0), li = db(loud, 0);
        check(qo >= minQuietOutDb && qo <= maxQuietOutDb,
                "quiet source levels to headroom-safe target: " + qi + " -> " + qo);

        // 3. Short dialogue pause (500 ms silence) holds gain so the next line does not drop out.
        for (int i = 0; i < 5; i++) {
            check(Arrays.equals(silence, run(p, silence)), "digital silence remains silent during hold");
        }
        short[] afterShortPause = run(p, quiet);
        check(db(afterShortPause, 0) >= minQuietOutDb - 0.6,
                "short pause holds leveled gain for next line: " + db(afterShortPause, 0));

        // 4. Sustained noise floor well past the 1.2 s hold smoothly returns to unity.
        short[] afterLongNoise = settle(p, noise, 55);
        check(Arrays.equals(noise, afterLongNoise), "sustained noise floor returns to unity");

        // 5. Hot source receives downward leveling without leaving the -1.5 dBFS ceiling.
        AudioGainProcessor pHot = AudioGainProcessor.create();
        pHot.setMode(mode);
        pHot.configure(new AudioFormat(rate, channels, C.ENCODING_PCM_16BIT));
        pHot.flush();
        short[] onset = run(pHot, loud);
        check(peak(onset) <= ceiling + 1, "loud onset never leaves the -1.5 dBFS ceiling: " + peak(onset));
        short[] settledLoud = settle(pHot, loud, 60);
        double lo = db(settledLoud, 0);
        double loudCut = li - lo;
        check(loudCut >= minLoudCut && loudCut <= maxLoudCut,
                "hot source receives downward leveling: cut=" + loudCut + " dB");

        // 6. Channel linking preserves polarity across all channels.
        if (channels > 1) {
            for (int i = 0; i < quiet.length; i += channels) quiet[i] *= -1;
            short[] linked = run(p, quiet);
            for (int i = 0; i < linked.length; i += channels) {
                if (Math.abs(linked[i] + linked[i + 1]) > 1) throw new AssertionError("channel gain mismatch " + i);
            }
            check(true, "one gain per frame preserves polarity across channels");
        }

        // 7. Large input plus 500% must never wrap or exceed the -1.5 dBFS ceiling plus 1 PCM16 LSB.
        p.setGain(5f);
        short[] transientInput = tone(rate, channels, 100, .97);
        transientInput[0] = Short.MIN_VALUE;
        short[] limited = run(p, transientInput);
        check(limited[0] < 0 && peak(limited) <= ceiling + 1, "linked limiter ceiling: " + peak(limited));
        check(peak(limited) >= ceiling * 0.85, "limiter reaches its ceiling instead of a hidden gain cut: " + peak(limited));

        // 8. Limiter releases smoothly after transient.
        p.setGain(1f);
        short[] recovered = settle(p, quiet, 60);
        check(db(recovered, 0) >= minQuietOutDb - 0.6, "limiter releases after the transient: " + db(recovered, 0));

        // 9. Explicit mute stays silent.
        p.setGain(0f);
        check(peak(run(p, loud)) == 0, "explicit PCM mute");

        System.out.printf(Locale.ROOT,
                "%s %dHz %dch quiet %.2f -> %.2f dBFS (+%.2f) hot %.2f -> %.2f dBFS (-%.2f) onset peak %.6f limiter peak %.6f%n",
                mode, rate, channels, qi, qo, qo - qi, li, lo, loudCut,
                peak(onset) / 32768f, peak(limited) / 32768f);
    }

    /** Anti-sigh taper: a very quiet sigh (-42 dBFS) following normal speech (-24 dBFS) must NOT get extra local boost. */
    private static void verifyAntiSighTaper() throws Exception {
        short[] speech = tone(48000, 2, 100, .0891);    // -24 dBFS normal dialogue
        short[] quietLine = tone(48000, 2, 100, .0355); // -32 dBFS quiet dialogue (-8 dB below speech)
        short[] sigh = tone(48000, 2, 100, .0089);      // -44 dBFS faint sigh (-20 dB below speech)

        AudioGainProcessor pQuiet = AudioGainProcessor.create();
        pQuiet.setMode(Mode.CAR_BALANCED);
        pQuiet.configure(new AudioFormat(48000, 2, C.ENCODING_PCM_16BIT));
        pQuiet.flush();
        double speechGain = db(settle(pQuiet, speech, 40), 0) - db(speech, 0);
        double quietGain = db(settle(pQuiet, quietLine, 20), 0) - db(quietLine, 0);

        AudioGainProcessor pSigh = AudioGainProcessor.create();
        pSigh.setMode(Mode.CAR_BALANCED);
        pSigh.configure(new AudioFormat(48000, 2, C.ENCODING_PCM_16BIT));
        pSigh.flush();
        settle(pSigh, speech, 40);
        double sighGain = db(settle(pSigh, sigh, 35), 0) - db(sigh, 0);

        check(quietGain > speechGain + 0.8, "quiet dialogue gets mild local boost: quietGain=" + quietGain + " speechGain=" + speechGain);
        check(sighGain < quietGain - 1.0, "anti-sigh taper prevents extra boost on faint sighs: sighGain=" + sighGain + " quietGain=" + quietGain);
        System.out.printf(Locale.ROOT,
                "Anti-sigh check: speechGain=+%.2f dB, quietDialogueGain=+%.2f dB, faintSighGain=+%.2f dB%n",
                speechGain, quietGain, sighGain);
    }

    /** Quiet anime (-30 dBFS) and hot music (-16 dBFS) converge closely at headroom-safe target. */
    private static void verifyCrossSourceConsistency(Mode mode) throws Exception {
        short[] quietAnime = tone(48000, 2, 100, .0447);  // -30 dBFS RMS
        short[] hotMusic = tone(48000, 2, 100, .2239);    // -16 dBFS RMS

        AudioGainProcessor pQuiet = AudioGainProcessor.create();
        pQuiet.setMode(mode);
        pQuiet.configure(new AudioFormat(48000, 2, C.ENCODING_PCM_16BIT));
        pQuiet.flush();
        double outQuiet = db(settle(pQuiet, quietAnime, 60), 0);

        AudioGainProcessor pHot = AudioGainProcessor.create();
        pHot.setMode(mode);
        pHot.configure(new AudioFormat(48000, 2, C.ENCODING_PCM_16BIT));
        pHot.flush();
        double outHot = db(settle(pHot, hotMusic, 60), 0);

        double spread = Math.abs(outHot - outQuiet);
        check(spread <= 1.5,
                mode + " cross-source consistency failed: quietOut=" + outQuiet + " hotOut=" + outHot + " spread=" + spread);
        System.out.printf(Locale.ROOT,
                "%s cross-source: -30dB -> %.2f dBFS, -16dB -> %.2f dBFS (spread=%.2f dB)%n",
                mode, outQuiet, outHot, spread);
    }

    /** 250 Hz sidechain HPF prevents 60 Hz rumble from suppressing upward lift. */
    private static void verifySidechainHpf() throws Exception {
        AudioGainProcessor pLow = AudioGainProcessor.create();
        pLow.setMode(Mode.CAR_BALANCED);
        pLow.configure(new AudioFormat(48000, 2, C.ENCODING_PCM_16BIT));
        pLow.flush();
        short[] rumble = toneFreq(48000, 2, 100, .1414, 60.0); // -20 dBFS 60 Hz rumble
        short[] outRumble = settle(pLow, rumble, 40);

        AudioGainProcessor pMid = AudioGainProcessor.create();
        pMid.setMode(Mode.CAR_BALANCED);
        pMid.configure(new AudioFormat(48000, 2, C.ENCODING_PCM_16BIT));
        pMid.flush();
        short[] vocal = toneFreq(48000, 2, 100, .1414, 1000.0); // -20 dBFS 1 kHz vocal
        short[] outVocal = settle(pMid, vocal, 40);

        double rumbleLift = db(outRumble, 0) - db(rumble, 0);
        double vocalLift = db(outVocal, 0) - db(vocal, 0);
        check(rumbleLift > vocalLift + 4.0,
                "sidechain HPF attenuates 60 Hz detection relative to 1 kHz: rumbleLift=" + rumbleLift + " vocalLift=" + vocalLift);
    }


    /** V8 verification: multi-rate/channel ceiling, dialog-gated cross-source convergence, bass immunity, and mute. */
    private static void verifyV8Engine() throws Exception {
        float ceiling = CarAudioDynamicsEngine.SAMPLE_PEAK_CEILING * 32768f;
        int[][] configs = {{48000, 2}, {44100, 1}, {96000, 8}};
        for (int[] cfg : configs) {
            int rate = cfg[0], ch = cfg[1];
            AudioGainProcessor p = AudioGainProcessor.create();
            p.setMode(Mode.CAR_DIALOGUE_V8);
            p.configure(new AudioFormat(rate, ch, C.ENCODING_PCM_16BIT));
            p.flush();

            // Quiet centered vocal tone (1 kHz, -30 dBFS) should lift near -20.5 dBFS headroom-safe target
            short[] quietVocal = toneFreq(rate, ch, 100, .04472136, 1000.0);
            short[] outQuiet = settle(p, quietVocal, 65);
            double qDb = db(outQuiet, 0);
            check(qDb >= -22.5 && qDb <= -16.5,
                    "V8 " + rate + "Hz " + ch + "ch quiet vocal levels to target: " + qDb);

            // 500% transient spike must never exceed -1.5 dBFS ceiling (+1 LSB) across lookahead window
            p.setGain(5f);
            short[] spike = toneFreq(rate, ch, 100, .97, 1000.0);
            spike[0] = Short.MIN_VALUE;
            short[] outSpike1 = run(p, spike);
            short[] outSpike2 = run(p, spike);
            check(peak(outSpike1) <= ceiling + 1 && peak(outSpike2) <= ceiling + 1,
                    "V8 lookahead ceiling held at " + rate + "Hz " + ch + "ch: " + peak(outSpike1) + "/" + peak(outSpike2));

            // Explicit mute clears ring and outputs silence
            p.setGain(0f);
            check(peak(run(p, spike)) == 0, "V8 explicit mute");
        }

        // Cross-source dialog-gated consistency: -30 dBFS vs -16 dBFS centered vocal converge within 2.0 dB
        short[] quietAnime = toneFreq(48000, 2, 100, .0447, 1000.0);
        short[] hotSpeech = toneFreq(48000, 2, 100, .2239, 1000.0);
        AudioGainProcessor pQ = AudioGainProcessor.create();
        pQ.setMode(Mode.CAR_DIALOGUE_V8);
        pQ.configure(new AudioFormat(48000, 2, C.ENCODING_PCM_16BIT));
        pQ.flush();
        double outQ = db(settle(pQ, quietAnime, 65), 0);

        AudioGainProcessor pH = AudioGainProcessor.create();
        pH.setMode(Mode.CAR_DIALOGUE_V8);
        pH.configure(new AudioFormat(48000, 2, C.ENCODING_PCM_16BIT));
        pH.flush();
        double outH = db(settle(pH, hotSpeech, 65), 0);

        double spread = Math.abs(outH - outQ);
        check(spread <= 2.0, "V8 cross-source vocal convergence failed: quiet=" + outQ + " hot=" + outH + " spread=" + spread);

        // Bass explosion immunity: loud 80 Hz rumble should NOT drag vocal program baseline down
        short[] bassBurst = toneFreq(48000, 2, 100, .45, 80.0);
        settle(pQ, bassBurst, 20); // 2 seconds of loud bass
        double afterBass = db(settle(pQ, quietAnime, 5), 0);
        check(Math.abs(afterBass - outQ) <= 2.5,
                "V8 dialog gate resists bass burst ducking: before=" + outQ + " after=" + afterBass);

        // Whispered low-bitrate anti-pumping & whisper-detail preservation check (r108 + r110):
        // After normal speech (-24 dBFS) and a quiet pause (-57 dBFS), re-entering whispered dialogue
        // (-35 dBFS / -39 dBFS) must NOT snap gain, must stay capped <= +12.5 dB, and must preserve
        // soft-vs-normal dynamic separation (>= 8 dB quieter than normal dialogue).
        AudioGainProcessor pW = AudioGainProcessor.create();
        pW.setMode(Mode.CAR_DIALOGUE_V8);
        pW.configure(new AudioFormat(48000, 2, C.ENCODING_PCM_16BIT));
        pW.flush();
        short[] normalSpeech = toneFreq(48000, 2, 100, .0891, 1000.0); // -24 dBFS
        short[] deepPause = toneFreq(48000, 2, 100, .0020, 1000.0);    // -57 dBFS (below gate)
        short[] whisper = toneFreq(48000, 2, 100, .0158, 1000.0);      // -39 dBFS (whispered dialogue)
        short[] softTalk = toneFreq(48000, 2, 100, .0251, 1000.0);     // -35 dBFS (11 dB below normal)
        double normalOutDb = db(settle(pW, normalSpeech, 40), 0);
        double softTalkOutDb = db(settle(pW, softTalk, 50), 0);        // 5 s sustained soft whisper (-35 dBFS centered)
        double whisperSeparationDb = normalOutDb - softTalkOutDb;
        // r111 dual-gate: centered soft dialogue (-35 dBFS) gets targeted vocal lift (stays intelligible,
        // ~6-9 dB below normal instead of buried >10 dB down) while staying clearly softer than normal speech.
        check(whisperSeparationDb >= 5.0 && whisperSeparationDb <= 10.0,
                "V8 balances soft-dialogue clarity and contrast (5..10 dB): normal=" + normalOutDb
                        + " soft=" + softTalkOutDb + " sep=" + whisperSeparationDb);

        // Dual-gate discrimination: wide-stereo ambient (-35 dBFS, L = -R) must get LESS boost than centered soft voice.
        AudioGainProcessor pAmb = AudioGainProcessor.create();
        pAmb.setMode(Mode.CAR_DIALOGUE_V8);
        pAmb.configure(new AudioFormat(48000, 2, C.ENCODING_PCM_16BIT));
        pAmb.flush();
        settle(pAmb, normalSpeech, 40);
        short[] wideAmbient = toneFreq(48000, 2, 100, .0251, 1000.0);
        for (int i = 0; i < wideAmbient.length; i += 2) wideAmbient[i + 1] = (short) -wideAmbient[i];
        double ambientOutDb = db(settle(pAmb, wideAmbient, 50), 0);
        check(softTalkOutDb > ambientOutDb + 2.5,
                "V8 dual-gate lifts centered soft dialogue above wide ambient: soft=" + softTalkOutDb
                        + " ambient=" + ambientOutDb);

        settle(pW, deepPause, 45); // 4.5 s pause -> past 2.5 s hold, gate smoothly releasing
        short[] firstWhisper = run(pW, whisper);
        short[] settledWhisper = settle(pW, whisper, 30);
        double firstWhisperGainDb = db(firstWhisper, 0) - db(whisper, 0);
        double settledWhisperGainDb = db(settledWhisper, 0) - db(whisper, 0);
        check(settledWhisperGainDb <= 13.5,
                "V8 whisper boost stays restrained <= 13.5 dB: " + settledWhisperGainDb);
        check(firstWhisperGainDb <= settledWhisperGainDb + 1.0,
                "V8 gate re-entry does not overshoot on first whisper packet: first=" + firstWhisperGainDb
                        + " settled=" + settledWhisperGainDb);

        // Preference round-trip for Mode.CAR_DIALOGUE_V8 (id=3)
        check(Mode.fromPreference(3, false) == Mode.CAR_DIALOGUE_V8, "V8 preference id=3 round-trip");
        check(Mode.CAR_HIGHWAY.nextPreset() == Mode.CAR_DIALOGUE_V8, "V8 in nextPreset cycle");
        System.out.printf(Locale.ROOT,
                "V8 cross-source: -30dB -> %.2f dBFS, -16dB -> %.2f dBFS (spread=%.2f dB, postBass=%.2f dBFS)%n",
                outQ, outH, spread, afterBass);
    }

    /** Phase 2 cabin-noise-adaptive V8 check (r109): parked=0, slow highway lift, smooth quiet decay, ceiling held. */
    private static void verifyV8NoiseAdaptation() throws Exception {
        float ceiling = CarAudioDynamicsEngine.SAMPLE_PEAK_CEILING * 32768f;
        short[] vocal = toneFreq(48000, 2, 100, .0631, 1000.0); // -27 dBFS centered stereo vocal
        try {
            AudioGainProcessor.clearCabinNoiseFloor();
            AudioGainProcessor p = AudioGainProcessor.create();
            p.setMode(Mode.CAR_DIALOGUE_V8);
            p.configure(new AudioFormat(48000, 2, C.ENCODING_PCM_16BIT));
            p.flush();

            // 1. No cabin noise / parked (-68 dBFS <= -66 dBFS threshold) keeps adapt strictly at 0.
            double baseDb = db(settle(p, vocal, 60), 0);
            check(p.v8NoiseAdapt() == 0f, "V8 adapt is 0 when cabin noise is absent: " + p.v8NoiseAdapt());

            AudioGainProcessor.updateCabinNoiseFloorDb(-68.0f);
            double parkedDb = db(settle(p, vocal, 30), 0);
            check(p.v8NoiseAdapt() == 0f, "V8 adapt stays 0 at parked -68 dBFS: " + p.v8NoiseAdapt());
            check(Math.abs(parkedDb - baseDb) <= 0.15,
                    "parked noise does not shift V8 baseline: base=" + baseDb + " parked=" + parkedDb);

            // 2. Highway road noise (-52 dBFS) rises smoothly (8 s TC) without abrupt jump.
            AudioGainProcessor.updateCabinNoiseFloorDb(-52.0f);
            settle(p, vocal, 9); // ~1.0 s
            float earlyAdapt = p.v8NoiseAdapt();
            check(earlyAdapt > 0.05f && earlyAdapt < 0.22f,
                    "V8 noise adapt rises smoothly (8 s TC) after 1 s: " + earlyAdapt);

            double highwayDb = db(settle(p, vocal, 450), 0); // +45 s -> settled near 1.0
            float highAdapt = p.v8NoiseAdapt();
            double liftDb = highwayDb - parkedDb;
            check(highAdapt > 0.95f, "V8 noise adapt converges near 1.0 at -52 dBFS: " + highAdapt);
            check(liftDb >= 1.8 && liftDb <= 3.2,
                    "highway road noise lifts centered 1 kHz vocal smoothly (+1.8..+3.2 dB): lift=" + liftDb);

            // 2b. Highway 2.4 kHz presence stays balanced with 1 kHz (within +-1.0 dB) so consonants stay crisp
            // without making high-pitched female voices jump harshly above warm male voices.
            short[] vocal2k4 = toneFreq(48000, 2, 100, .0631, 2400.0);
            double burst2k4Db = db(settle(p, vocal2k4, 2), 0);
            check(Math.abs(burst2k4Db - highwayDb) <= 1.0,
                    "highway 2.4 kHz stays balanced with 1 kHz (+-1.0 dB): 1k=" + highwayDb + " 2.4k=" + burst2k4Db);

            // 2b-male. r117 V8.4 Male vs Female Vocal Parity under highway noise (-53 dBFS):
            // Deep male voice (150 Hz fundamental + 300 Hz + 600 Hz) must receive comparable gain to female
            // voice (320 Hz + 960 Hz + 2400 Hz) and must NEVER drop or attenuate on quiet male lines.
            short[] maleNormal = harmonicVoice(48000, 2, 100, .0708, 150.0, 0.55, 300.0, 0.30, 600.0, 0.15);   // ~-26 dBFS
            short[] maleQuiet = harmonicVoice(48000, 2, 100, .0251, 150.0, 0.55, 300.0, 0.30, 600.0, 0.15);    // ~-35 dBFS
            short[] femaleNormal = harmonicVoice(48000, 2, 100, .0708, 320.0, 0.50, 960.0, 0.35, 2400.0, 0.15);
            short[] femaleQuiet = harmonicVoice(48000, 2, 100, .0251, 320.0, 0.50, 960.0, 0.35, 2400.0, 0.15);

            AudioGainProcessor pPair = AudioGainProcessor.create();
            pPair.setMode(Mode.CAR_DIALOGUE_V8);
            pPair.configure(new AudioFormat(48000, 2, C.ENCODING_PCM_16BIT));
            pPair.flush();
            AudioGainProcessor.updateCabinNoiseFloorDb(-53.0f);
            double femNormOut = db(settle(pPair, femaleNormal, 300), 0);
            double maleNormOut = db(settle(pPair, maleNormal, 40), 0);
            double femQuietOut = db(settle(pPair, femaleQuiet, 40), 0);
            double maleQuietOut = db(settle(pPair, maleQuiet, 40), 0);
            double maleQuietGain = maleQuietOut - db(maleQuiet, 0);
            double normGap = Math.abs(femNormOut - maleNormOut);
            double quietGap = Math.abs(femQuietOut - maleQuietOut);
            check(maleQuietGain >= 4.0,
                    "V8.4 quiet deep male voice gets clear lift on highway (>= +4 dB): gain=" + maleQuietGain);
            check(normGap <= 2.2,
                    "V8.4 male vs female normal parity (<= 2.2 dB): female=" + femNormOut + " male=" + maleNormOut + " gap=" + normGap);
            check(quietGap <= 2.2,
                    "V8.4 male vs female quiet parity (<= 2.2 dB): female=" + femQuietOut + " male=" + maleQuietOut + " gap=" + quietGap);
            System.out.printf(Locale.ROOT,
                    "V8.4 male/female parity: norm fem=%.2f male=%.2f (gap=%.2f dB) | quiet fem=%.2f male=%.2f (gap=%.2f dB, maleGain=+%.2f dB)%n",
                    femNormOut, maleNormOut, normGap, femQuietOut, maleQuietOut, quietGap, maleQuietGain);

            // 2c. 2026-12-15 real-car dual-whisper calibration under highway noise (-53 dBFS):
            // - Ultra-soft centered murmur (-42 dBFS) gets clear vocal lift above wide ambience (fixes "太轻了").
            // - Soft breathy whisper (-30 dBFS) stays restrained and softer than normal speech (fixes "轻声太响了").
            AudioGainProcessor pHwy = AudioGainProcessor.create();
            pHwy.setMode(Mode.CAR_DIALOGUE_V8);
            pHwy.configure(new AudioFormat(48000, 2, C.ENCODING_PCM_16BIT));
            pHwy.flush();
            AudioGainProcessor.updateCabinNoiseFloorDb(-53.0f);
            short[] normalHwy = toneFreq(48000, 2, 100, .0891, 1000.0); // -24 dBFS
            short[] softHwy = toneFreq(48000, 2, 100, .0447, 1000.0);   // -30 dBFS
            short[] murmurHwy = toneFreq(48000, 2, 100, .0112, 1000.0); // -42 dBFS
            double normHwyOut = db(settle(pHwy, normalHwy, 300), 0);
            double softHwyOut = db(settle(pHwy, softHwy, 35), 0);
            double softHwyGain = softHwyOut - db(softHwy, 0);
            double murmurHwyOut = db(settle(pHwy, murmurHwy, 35), 0);
            AudioGainProcessor pHwyAmb = AudioGainProcessor.create();
            pHwyAmb.setMode(Mode.CAR_DIALOGUE_V8);
            pHwyAmb.configure(new AudioFormat(48000, 2, C.ENCODING_PCM_16BIT));
            pHwyAmb.flush();
            settle(pHwyAmb, normalHwy, 300);
            short[] murmurAmb = toneFreq(48000, 2, 100, .0112, 1000.0);
            for (int i = 0; i < murmurAmb.length; i += 2) murmurAmb[i + 1] = (short) -murmurAmb[i];
            double murmurAmbOut = db(settle(pHwyAmb, murmurAmb, 35), 0);
            check(murmurHwyOut > murmurAmbOut + 2.0,
                    "V8.3 lifts -42 dBFS centered murmur above wide ambient on highway: murmur=" + murmurHwyOut
                            + " amb=" + murmurAmbOut);
            check(softHwyGain <= 13.2 && normHwyOut - softHwyOut >= 2.5,
                    "V8.3 restrains -30 dBFS whisper on highway: gain=" + softHwyGain
                            + " sepFromNormal=" + (normHwyOut - softHwyOut));

            // Ceiling still strictly enforced at 500% gain under full highway adaptation.
            p.setGain(5f);
            short[] spike = toneFreq(48000, 2, 100, .97, 1000.0);
            spike[0] = Short.MIN_VALUE;
            short[] lim1 = run(p, spike);
            short[] lim2 = run(p, spike);
            check(peak(lim1) <= ceiling + 1 && peak(lim2) <= ceiling + 1,
                    "V8 ceiling holds under highway noise adapt: " + peak(lim1) + "/" + peak(lim2));
            p.setGain(1f);

            // 3. Clearing/quiet cabin noise smoothly decays adapt back toward 0 (15 s TC).
            AudioGainProcessor.clearCabinNoiseFloor();
            double decayedDb = db(settle(p, vocal, 550), 0); // 55 s -> near 0
            check(p.v8NoiseAdapt() < 0.05f, "V8 noise adapt decays back to ~0 when quiet: " + p.v8NoiseAdapt());
            check(Math.abs(decayedDb - parkedDb) <= 0.45,
                    "V8 returns to baseline after noise clears: parked=" + parkedDb + " decayed=" + decayedDb);

            System.out.printf(Locale.ROOT,
                    "V8 noise-adapt: parked=%.2f dBFS, highway=%.2f dBFS (+%.2f dB, adapt=%.2f), decayed=%.2f dBFS (adapt=%.2f)%n",
                    parkedDb, highwayDb, liftDb, highAdapt, decayedDb, p.v8NoiseAdapt());
        } finally {
            AudioGainProcessor.clearCabinNoiseFloor();
        }
    }


    /** r118: onFlush() (seek) must preserve noiseAdapt and programDb so dialogue does not dip/pump across seeks. */
    private static void verifyFlushPreservesNoiseAdaptAndProgramDb() throws Exception {
        try {
            AudioGainProcessor p = AudioGainProcessor.create();
            p.setMode(Mode.CAR_DIALOGUE_V8);
            p.configure(new AudioFormat(48000, 2, C.ENCODING_PCM_16BIT));
            p.flush();

            AudioGainProcessor.updateCabinNoiseFloorDb(-52.0f);
            short[] quietVocal = toneFreq(48000, 2, 100, .04472136, 1000.0); // -30 dBFS RMS
            double preFlushOut = db(settle(p, quietVocal, 260), 0); // 26 s -> noiseAdapt > 0.5 & programDb settled
            float preFlushAdapt = p.v8NoiseAdapt();
            check(preFlushAdapt > 0.5f,
                    "pre-flush highway noiseAdapt should exceed 0.5, got " + preFlushAdapt);

            // Simulate ExoPlayer seek: calls onFlush() -> dynamics.resetStreamBuffers().
            p.flush();
            float postFlushAdapt = p.v8NoiseAdapt();
            check(Math.abs(postFlushAdapt - preFlushAdapt) < 1e-4f,
                    "onFlush() must preserve noiseAdapt across seek: pre=" + preFlushAdapt + " post=" + postFlushAdapt);

            // First 2 packets after seek (skipping 15 ms lookahead prime on packet 1) must keep leveled programDb.
            run(p, quietVocal);
            double postFlushOut = db(run(p, quietVocal), 0);
            check(Math.abs(postFlushOut - preFlushOut) <= 1.5,
                    "onFlush() must preserve programDb across seek: pre=" + preFlushOut + " post=" + postFlushOut);
        } finally {
            AudioGainProcessor.clearCabinNoiseFloor();
        }
    }

    /** r118: Mode.ORIGINAL and Mode.OFF (gain=1f) bypass paths must still update latestOutputRmsDb. */
    private static void verifyBypassModesUpdateLatestOutputRmsDb() throws Exception {
        short[] hotTone = toneFreq(48000, 2, 100, .4472, 1000.0); // -10 dBFS RMS

        AudioGainProcessor pOrig = AudioGainProcessor.create();
        pOrig.setMode(Mode.ORIGINAL);
        pOrig.configure(new AudioFormat(48000, 2, C.ENCODING_PCM_16BIT));
        pOrig.flush();
        run(pOrig, hotTone);
        float origRms = AudioGainProcessor.latestOutputRmsDb();
        check(origRms >= -13.0f && origRms <= -7.0f,
                "Mode.ORIGINAL must update latestOutputRmsDb near -10 dBFS, got " + origRms);

        AudioGainProcessor pOff = AudioGainProcessor.create();
        pOff.setMode(Mode.OFF);
        pOff.setGain(1f);
        pOff.configure(new AudioFormat(48000, 2, C.ENCODING_PCM_16BIT));
        pOff.flush();
        run(pOff, hotTone);
        float offRms = AudioGainProcessor.latestOutputRmsDb();
        check(offRms >= -13.0f && offRms <= -7.0f,
                "Mode.OFF (gain=1f) must update latestOutputRmsDb near -10 dBFS, got " + offRms);
    }

    /** r118: 5.1 (6-channel) LFE (ch==3) 60 Hz rumble must not suppress Center (ch==2) -28 dBFS dialogue. */
    private static void verifyFivePointOneLfeExclusionAndCenterDialogue() throws Exception {
        int rate = 48000;
        int channels = 6;
        int frames = rate / 10; // 100 ms
        short[] pcm51 = new short[frames * channels];
        double lfeAmp = 0.45;       // loud 60 Hz LFE rumble
        double centerAmp = 0.05623; // -28 dBFS RMS dialogue on Center (ch==2)
        double bedAmp = 0.002;      // quiet L/R/LS/RS ambience
        for (int f = 0; f < frames; f++) {
            short lfe = (short) Math.round(32767.0 * lfeAmp * Math.sin(2.0 * Math.PI * 60.0 * f / rate));
            short center = (short) Math.round(32767.0 * centerAmp * Math.sin(2.0 * Math.PI * 1000.0 * f / rate));
            short bed = (short) Math.round(32767.0 * bedAmp * Math.sin(2.0 * Math.PI * 300.0 * f / rate));
            int base = f * channels;
            pcm51[base] = bed;         // L
            pcm51[base + 1] = bed;     // R
            pcm51[base + 2] = center;  // C (dialogue)
            pcm51[base + 3] = lfe;     // LFE
            pcm51[base + 4] = bed;     // LS
            pcm51[base + 5] = bed;     // RS
        }

        AudioGainProcessor p = AudioGainProcessor.create();
        p.setMode(Mode.CAR_DIALOGUE_V8);
        p.configure(new AudioFormat(rate, channels, C.ENCODING_PCM_16BIT));
        p.flush();

        short[] out = settle(p, pcm51, 80); // 8 s settle
        double centerInEnergy = 0d;
        double centerOutEnergy = 0d;
        for (int f = 0; f < frames; f++) {
            double ci = pcm51[f * channels + 2] / 32768.0;
            double co = out[f * channels + 2] / 32768.0;
            centerInEnergy += ci * ci;
            centerOutEnergy += co * co;
        }
        double centerInDb = 10.0 * Math.log10(centerInEnergy / frames);
        double centerOutDb = 10.0 * Math.log10(centerOutEnergy / frames);
        double centerLiftDb = centerOutDb - centerInDb;
        float ceiling = CarAudioDynamicsEngine.SAMPLE_PEAK_CEILING * 32768;
        check(centerLiftDb >= 1.5,
                "5.1 Center -28 dBFS dialogue must get clear lift despite loud 60 Hz LFE: in="
                        + centerInDb + " out=" + centerOutDb + " lift=" + centerLiftDb);
        check(peak(out) <= ceiling + 1,
                "5.1 output peak must stay within -1.5 dBFS ceiling: " + peak(out));
    }

    public static void main(String[] args) throws Exception {
        exercise(Mode.CAR_BALANCED, 48000, 2, -19.2f, -17.3f, 5.0f, 8.2f);
        exercise(Mode.CAR_BALANCED, 44100, 1, -19.2f, -17.3f, 5.0f, 8.2f);
        exercise(Mode.CAR_BALANCED, 96000, 8, -19.2f, -17.3f, 5.0f, 8.2f);
        exercise(Mode.CAR_HIGHWAY, 48000, 2, -17.7f, -15.8f, 5.0f, 8.2f);
        verifyAntiSighTaper();
        verifyCrossSourceConsistency(Mode.CAR_BALANCED);
        verifyCrossSourceConsistency(Mode.CAR_HIGHWAY);
        verifySidechainHpf();
        verifyV8Engine();
        verifyV8NoiseAdaptation();
        verifyFlushPreservesNoiseAdaptAndProgramDb();
        verifyBypassModesUpdateLatestOutputRmsDb();
        verifyFivePointOneLfeExclusionAndCenterDialogue();
        check(Mode.fromPreference(null, false) == Mode.OFF && Mode.fromPreference(null, true) == Mode.CAR_BALANCED,
                "legacy off/on migration");
        check(Mode.fromPreference(2, false) == Mode.CAR_HIGHWAY && Mode.fromPreference(0, true) == Mode.OFF,
                "explicit preset wins over legacy");
        check(Mode.fromPreference(-1, null) == Mode.CAR_BALANCED, "invalid DRC preset cannot toggle master");
        System.out.println("AudioDynamicsHostTest PASS checks=" + checks);
    }
}
