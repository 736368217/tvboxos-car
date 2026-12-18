import com.github.tvbox.osc.diag.PcmResampler;

public final class PcmResamplerHostTest {

    private static int checks;

    private static void check(boolean cond, String msg) {
        checks++;
        if (!cond) {
            throw new AssertionError("FAIL: " + msg);
        }
    }

    public static void main(String[] args) {
        testPassthrough16kMono();
        testDecimate48kStereoExact();
        testDecimate48kQuadMicCarry();
        testResample44100StereoSine();
        testAntiAlias15900HzAt44100To16k();
        testFractionalBlockBoundaryContinuity();
        testEmptyAndSafety();
        System.out.println("PcmResamplerHostTest PASS (" + checks + " checks)");
    }

    private static void testPassthrough16kMono() {
        PcmResampler r = new PcmResampler(16_000, 1, 16_000);
        short[] in = {0, 1000, -2000, 32767, -32768};
        short[] out = new short[r.maxOutputSamples(in.length)];
        int n = r.process(in, in.length, out);
        check(n == in.length, "16k mono count");
        for (int i = 0; i < in.length; i++) {
            check(out[i] == in[i], "16k mono sample " + i);
        }
    }

    private static void testDecimate48kStereoExact() {
        PcmResampler r = new PcmResampler(48_000, 2, 16_000);
        // 960 frames @ 48 kHz stereo = 1920 shorts -> exact 320 mono samples @ 16 kHz.
        int frames = 960;
        short[] in = new short[frames * 2];
        for (int f = 0; f < frames; f++) {
            in[f * 2] = 4000;
            in[f * 2 + 1] = 2000;
        }
        short[] out = new short[r.maxOutputSamples(in.length)];
        int n = r.process(in, in.length, out);
        check(n == 320, "48k stereo 20ms -> 320 samples, got " + n);
        for (int i = 0; i < n; i++) {
            check(out[i] == 3000, "48k stereo avg DC == 3000 at " + i + ", got " + out[i]);
        }
    }

    private static void testDecimate48kQuadMicCarry() {
        PcmResampler r = new PcmResampler(48_000, 4, 16_000);
        // Feed 5 frames then 4 frames (total 9 frames @ 48 kHz = 3 samples @ 16 kHz)
        short[] b1 = new short[5 * 4];
        short[] b2 = new short[4 * 4];
        for (int i = 0; i < 5; i++) {
            b1[i * 4] = 1000;
            b1[i * 4 + 1] = 2000;
            b1[i * 4 + 2] = 3000;
            b1[i * 4 + 3] = 4000; // avg = 2500
        }
        for (int i = 0; i < 4; i++) {
            b2[i * 4] = 1000;
            b2[i * 4 + 1] = 2000;
            b2[i * 4 + 2] = 3000;
            b2[i * 4 + 3] = 4000;
        }
        short[] out = new short[16];
        int n1 = r.process(b1, b1.length, out);
        check(n1 == 1, "5 frames @ 3:1 yields 1 sample, got " + n1);
        check(out[0] == 2500, "quad avg == 2500, got " + out[0]);
        int n2 = r.process(b2, b2.length, out);
        check(n2 == 2, "carry 2 + 4 = 6 frames yields 2 samples, got " + n2);
        check(out[0] == 2500 && out[1] == 2500, "quad carry values");
    }

    private static void testResample44100StereoSine() {
        PcmResampler r = new PcmResampler(44_100, 2, 16_000);
        // 1 second of 200 Hz sine wave @ 44.1 kHz stereo -> ~16000 samples @ 16 kHz with ~200 Hz zero crossings.
        int blockFrames = 882; // 20 ms @ 44.1 kHz
        short[] in = new short[blockFrames * 2];
        short[] out = new short[r.maxOutputSamples(in.length)];
        int totalOut = 0;
        int zeroCrossings = 0;
        short prev = 0;
        double sumSq = 0.0;
        int sampleIdx = 0;
        for (int b = 0; b < 50; b++) {
            for (int f = 0; f < blockFrames; f++) {
                double v = Math.sin(2.0 * Math.PI * 200.0 * (sampleIdx++) / 44_100.0) * 10_000.0;
                short s = (short) Math.round(v);
                in[f * 2] = s;
                in[f * 2 + 1] = s;
            }
            int n = r.process(in, in.length, out);
            for (int i = 0; i < n; i++) {
                if (prev <= 0 && out[i] > 0) zeroCrossings++;
                prev = out[i];
                sumSq += (double) out[i] * out[i];
            }
            totalOut += n;
        }
        double rms = Math.sqrt(sumSq / Math.max(1, totalOut));
        check(Math.abs(totalOut - 16_000) <= 5, "44.1k->16k 1s count ~16000, got " + totalOut);
        check(Math.abs(zeroCrossings - 200) <= 2, "200Hz rising crossings ~200, got " + zeroCrossings);
        check(Math.abs(rms - 7071.0) < 150.0, "sine RMS ~7071, got " + rms);
    }

    private static void testAntiAlias15900HzAt44100To16k() {
        // 15.9 kHz tone at 44.1 kHz would alias to 100 Hz (inside 50-250 Hz cabin noise band!) without LPF.
        PcmResampler r = new PcmResampler(44_100, 1, 16_000);
        int blockFrames = 882;
        short[] in = new short[blockFrames];
        short[] out = new short[r.maxOutputSamples(in.length)];
        double amp = 16_000.0;
        double inSumSq = 0.0;
        long inCount = 0;
        double outSumSq = 0.0;
        long outCount = 0;
        int sampleIdx = 0;
        for (int b = 0; b < 40; b++) {
            for (int f = 0; f < blockFrames; f++) {
                short s = (short) Math.round(Math.sin(2.0 * Math.PI * 15_900.0 * (sampleIdx++) / 44_100.0) * amp);
                in[f] = s;
                if (b >= 4) {
                    inSumSq += (double) s * s;
                    inCount++;
                }
            }
            int n = r.process(in, in.length, out);
            if (b >= 4) {
                for (int i = 0; i < n; i++) {
                    outSumSq += (double) out[i] * out[i];
                    outCount++;
                }
            }
        }
        double inRms = Math.sqrt(inSumSq / Math.max(1, inCount));
        double outRms = Math.sqrt(outSumSq / Math.max(1, outCount));
        double suppressionDb = 20.0 * Math.log10(inRms / Math.max(1e-6, outRms));
        check(suppressionDb > 20.0,
                "15.9 kHz alias at 44.1k->16k must be suppressed >20 dB, got "
                        + String.format(java.util.Locale.ROOT, "%.2f dB", suppressionDb));
    }

    private static void testFractionalBlockBoundaryContinuity() {
        // Compare 44.1k -> 16k output when fed as one contiguous buffer vs irregular 333-frame blocks.
        int totalFrames = 4410; // 100 ms
        short[] fullIn = new short[totalFrames];
        for (int f = 0; f < totalFrames; f++) {
            fullIn[f] = (short) Math.round(Math.sin(2.0 * Math.PI * 220.0 * f / 44_100.0) * 12_000.0);
        }

        PcmResampler rFull = new PcmResampler(44_100, 1, 16_000);
        short[] fullOut = new short[rFull.maxOutputSamples(fullIn.length)];
        int nFull = rFull.process(fullIn, fullIn.length, fullOut);

        PcmResampler rChunked = new PcmResampler(44_100, 1, 16_000);
        short[] chunkedOut = new short[fullOut.length + 32];
        int chunkPos = 0;
        int chunkSize = 333;
        short[] tmp = new short[rChunked.maxOutputSamples(chunkSize)];
        short[] chunkBuf = new short[chunkSize];
        for (int off = 0; off < totalFrames; off += chunkSize) {
            int len = Math.min(chunkSize, totalFrames - off);
            System.arraycopy(fullIn, off, chunkBuf, 0, len);
            int n = rChunked.process(chunkBuf, len, tmp);
            System.arraycopy(tmp, 0, chunkedOut, chunkPos, n);
            chunkPos += n;
        }

        check(Math.abs(nFull - chunkPos) <= 1,
                "chunked output count matches contiguous: full=" + nFull + " chunked=" + chunkPos);
        int common = Math.min(nFull, chunkPos);
        int maxDiff = 0;
        int maxStep = 0;
        for (int i = 0; i < common; i++) {
            int diff = Math.abs(fullOut[i] - chunkedOut[i]);
            if (diff > maxDiff) maxDiff = diff;
            if (i > 0) {
                int step = Math.abs(chunkedOut[i] - chunkedOut[i - 1]);
                if (step > maxStep) maxStep = step;
            }
        }
        check(maxDiff <= 2, "chunked vs contiguous max sample diff <= 2, got " + maxDiff);
        // Max sample-to-sample delta of 220 Hz sine @ 16 kHz amp 12000 is ~1037; clicks would be much larger.
        check(maxStep < 1500, "block-boundary continuity has no click/pop, maxStep=" + maxStep);
    }

    private static void testEmptyAndSafety() {
        PcmResampler r = new PcmResampler(48_000, 2, 16_000);
        short[] out = new short[8];
        check(r.process(null, 10, out) == 0, "null input");
        check(r.process(new short[4], 0, out) == 0, "zero count");
        check(r.process(new short[4], 4, null) == 0, "null output");
        r.reset();
        check(r.maxOutputSamples(1920) >= 320, "maxOutputSamples bound");
    }
}
