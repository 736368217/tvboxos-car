import com.github.tvbox.osc.diag.CabinNoiseEstimator;

import java.util.Locale;

/** Host-only checks for zero-feedback 50–250 Hz quiet-gap cabin noise floor estimation. */
public final class CabinNoiseEstimatorHostTest {
    private static int checks;

    private static void check(boolean cond, String msg) {
        checks++;
        if (!cond) throw new AssertionError(msg);
    }

    private static short[] sine(int rate, int samples, double freqHz, double amp) {
        short[] pcm = new short[samples];
        for (int i = 0; i < samples; i++) {
            pcm[i] = (short) Math.round(32767.0 * amp * Math.sin(2.0 * Math.PI * freqHz * i / rate));
        }
        return pcm;
    }

    public static void main(String[] args) {
        int rate = 16_000;
        int frame = 320; // 20 ms
        CabinNoiseEstimator est = new CabinNoiseEstimator(rate, 45_000L);

        // 1. Loud playback (-18 dBFS) MUST NOT update cabin noise floor (zero speaker feedback)
        short[] loudMic = sine(rate, frame, 120.0, 0.35);
        for (int i = 0; i < 40; i++) {
            check(!est.processFrame(loudMic, frame, -18.0f), "non-zero frame");
        }
        check(Float.isNaN(est.noiseFloorDb()), "loud playback must not seed cabin noise floor: " + est.noiseFloorDb());
        check(est.sampleCount() == 0, "zero samples collected during loud playback");

        // 2. Quiet-gap road noise (120 Hz, -36 dBFS RMS -> peak amp ~ 0.0224) accurately tracks floor
        short[] roadNoise = sine(rate, frame, 120.0, 0.0224);
        for (int i = 0; i < 30; i++) {
            est.processFrame(roadNoise, frame, -55.0f);
        }
        float floor = est.noiseFloorDb();
        check(!Float.isNaN(floor) && floor >= -40.0f && floor <= -32.0f,
                "120 Hz road noise floor within [-40, -32] dBFS, got " + floor);

        // 3. Subsequent loud playback frames must NOT drag the floor upward
        for (int i = 0; i < 50; i++) {
            est.processFrame(loudMic, frame, -16.0f);
        }
        check(Math.abs(est.noiseFloorDb() - floor) < 0.01f,
                "loud playback leaves established noise floor untouched: " + est.noiseFloorDb());

        // 4. High-frequency vocal tone (2500 Hz, same amp) is rejected by 50-250 Hz bandpass
        CabinNoiseEstimator estHi = new CabinNoiseEstimator(rate, 45_000L);
        short[] hiTone = sine(rate, frame, 2500.0, 0.0224);
        for (int i = 0; i < 30; i++) {
            estHi.processFrame(hiTone, frame, -55.0f);
        }
        check(estHi.noiseFloorDb() < floor - 18.0f,
                "2500 Hz rejected >18 dB relative to 120 Hz: hi=" + estHi.noiseFloorDb() + " lo=" + floor);

        // 5. Digital silence triggers consecutiveZeroFrames counter for silenced-mic detection
        short[] zeros = new short[frame];
        for (int i = 0; i < 12; i++) {
            check(est.processFrame(zeros, frame, -60.0f), "all-zero frame detected");
        }
        check(est.consecutiveZeroFrames() == 12, "consecutiveZeroFrames tracked: " + est.consecutiveZeroFrames());

        // 6. Agile highway on-ramp tracking (r112): after parked baseline, 70 highway frames (~1.4 s quiet gaps)
        // must push the estimated floor within 2 dB of highway road noise (no lingering 30-60 s lag).
        CabinNoiseEstimator estRamp = new CabinNoiseEstimator(rate, 45_000L);
        short[] parked = sine(rate, frame, 120.0, 0.0005);   // ~-69 dBFS
        short[] highway = sine(rate, frame, 120.0, 0.0040);  // ~-51 dBFS
        for (int i = 0; i < 40; i++) estRamp.processFrame(parked, frame, -60.0f);
        float parkedFloor = estRamp.noiseFloorDb();
        for (int i = 0; i < 70; i++) estRamp.processFrame(highway, frame, -60.0f);
        float highwayFloor = estRamp.noiseFloorDb();
        check(highwayFloor > parkedFloor + 14.0f,
                "agile 80-slot window tracks highway on-ramp quickly: parked=" + parkedFloor + " highway=" + highwayFloor);

        // 7. 300 ms quiet-playback holdoff (15 x 20ms frames) rejects 250 ms residual speaker tail
        // immediately after loud playback stops.
        CabinNoiseEstimator estHoldoff = new CabinNoiseEstimator(rate, 45_000L);
        // Seed baseline with quiet parked noise.
        for (int i = 0; i < 30; i++) estHoldoff.processFrame(parked, frame, -60.0f);
        int samplesBeforeLoud = estHoldoff.sampleCount();
        float floorBeforeLoud = estHoldoff.noiseFloorDb();
        // Loud playback resets holdoff counter.
        for (int i = 0; i < 10; i++) estHoldoff.processFrame(loudMic, frame, -16.0f);
        // 260 ms (13 x 20ms frames, > 250 ms) of loud residual speaker tail during quiet playback gap
        // must be completely rejected by the 300 ms (15-frame) holdoff.
        for (int i = 0; i < 13; i++) estHoldoff.processFrame(loudMic, frame, -60.0f);
        check(estHoldoff.sampleCount() == samplesBeforeLoud,
                "260ms residual speaker tail must not add quiet samples: before="
                        + samplesBeforeLoud + " after=" + estHoldoff.sampleCount());
        check(Math.abs(estHoldoff.noiseFloorDb() - floorBeforeLoud) < 0.01f,
                "260ms residual speaker tail must not perturb noise floor: before="
                        + floorBeforeLoud + " after=" + estHoldoff.noiseFloorDb());
        // Remaining 2 holdoff frames (frames 14-15 = 300ms total) still rejected; frame 16+ accepted.
        for (int i = 0; i < 2; i++) estHoldoff.processFrame(loudMic, frame, -60.0f);
        check(estHoldoff.sampleCount() == samplesBeforeLoud,
                "exact 300ms (15 frames) holdoff still rejects 15th frame: count=" + estHoldoff.sampleCount());
        estHoldoff.processFrame(parked, frame, -60.0f);
        check(estHoldoff.sampleCount() == samplesBeforeLoud + 1,
                "frame 16 (after 300ms holdoff) resumes sampling: count=" + estHoldoff.sampleCount());

        // Freshness is about independent samples, not a change of the numeric percentile.
        for (int i = 0; i < 110; i++) estHoldoff.processFrame(highway, frame, -60f);
        check(Float.isFinite(estHoldoff.freshNoiseFloorDb()), "full window still publishes fresh observations");
        estHoldoff.processFrame(highway, frame, -60f);
        check(Float.isFinite(estHoldoff.freshNoiseFloorDb()), "unchanged fresh percentile is valid");
        estHoldoff.processFrame(loudMic, frame, -15f);
        check(Float.isNaN(estHoldoff.freshNoiseFloorDb()) && Float.isFinite(estHoldoff.noiseFloorDb()),
                "loud playback may retain, but must not renew, the last road measurement");
        for (int i = 0; i < 2249; i++) estHoldoff.processFrame(parked, frame, Float.NaN);
        check(Float.isNaN(estHoldoff.noiseFloorDb()) && estHoldoff.sampleCount() == 0,
                "45 s without a usable gap expires the old percentile window");
        for (int i = 0; i < 22; i++) estHoldoff.processFrame(parked, frame, -60f);
        check(Float.isNaN(estHoldoff.freshNoiseFloorDb()), "new floor waits for holdoff and 8 samples");
        estHoldoff.processFrame(parked, frame, -60f);
        check(estHoldoff.freshNoiseFloorDb() < -66f, "fresh parked data, no stale highway carryover");
        for (int i = 0; i < 100; i++) estHoldoff.processFrame(zeros, frame, -60f);
        check(Float.isNaN(estHoldoff.noiseFloorDb()) && estHoldoff.consecutiveZeroFrames() == 100,
                "silenced recorder discards stale window but keeps silence count");
        estHoldoff.processFrame(parked, frame, -60f);
        check(Float.isNaN(estHoldoff.freshNoiseFloorDb()), "mic recovery observes fresh holdoff");

        System.out.printf(Locale.ROOT,
                "CabinNoiseEstimatorHostTest PASS checks=%d roadFloor=%.2f dBFS hiBand=%.2f dBFS ramp=%.1f->%.1f%n",
                checks, floor, estHi.noiseFloorDb(), parkedFloor, highwayFloor);
    }
}
