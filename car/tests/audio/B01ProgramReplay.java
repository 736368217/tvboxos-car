package xyz.doikki.videoplayer.exo;

import java.io.BufferedInputStream;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.ShortBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/** Optional local A/B meter. No mic recordings, source audio or processed audio are written.
 * Compile alongside the chosen revision's CarAudioDynamicsEngine and CarAudioV8Engine.
 * Input: little-endian signed PCM16, 48 kHz stereo. Not an SPL or LUFS measurement. */
public final class B01ProgramReplay {
    private static final int PACKET = 2048, BLOCK = 480, WINDOW = 19200, HOP = 4800, DELAY = 720;
    private static final double[] EDGES = {-42, -34, -28, -22, -16};
    private final double[][] history = new double[4][WINDOW + DELAY];
    private final double[] power = new double[4];
    private final List<List<Double>> bins = new ArrayList<>();
    private double leftDc, rightDc, leftBand, rightBand, peak;
    private long frames;
    private int windows, hot;

    private B01ProgramReplay() {
        for (int i = 1; i < EDGES.length; i++) bins.add(new ArrayList<>());
    }

    private void add(int lane, int index, double value) {
        int size = history[lane].length;
        int write = (index + (lane == 3 ? 0 : DELAY)) % size;
        int oldest = (index + size - WINDOW) % size;
        // Read oldest before replacing it: for the delayed input these slots coincide.
        power[lane] -= history[lane][oldest];
        history[lane][write] = value;
        power[lane] += history[lane][index];
    }

    private void measure(double l, double r, float u, float v) {
        int i = (int) (frames % history[0].length);
        // Loose center-band mask (~140 Hz high-pass, ~3.4 kHz low-pass). Selection uses
        // only input so candidate and reference are scored at the same timestamps.
        leftDc += .01816 * (l - leftDc);
        rightDc += .01816 * (r - rightDc);
        leftBand += .3586 * (l - leftDc - leftBand);
        rightBand += .3586 * (r - rightDc - rightBand);
        double center = .5 * (leftBand + rightBand), side = .5 * (leftBand - rightBand);
        add(0, i, .5 * (l*l + r*r));
        add(1, i, center*center);
        add(2, i, side*side);
        add(3, i, .5 * ((double) u*u + (double) v*v));
        peak = Math.max(peak, Math.max(Math.abs(u), Math.abs(v)));
        frames++;
        if (frames < WINDOW + DELAY || (frames - DELAY) % HOP != 0) return;
        windows++;
        double outDb = 10 * Math.log10(Math.max(1e-12, power[3] / WINDOW));
        if (outDb > -14) hot++;
        if (power[1] <= 3 * power[2] || power[1] <= .34 * power[0]) return;
        double inputDb = 10 * Math.log10(Math.max(1e-12, power[0] / WINDOW));
        for (int b = 0; b < bins.size(); b++) {
            if (inputDb >= EDGES[b] && inputDb < EDGES[b + 1]) bins.get(b).add(outDb);
        }
    }

    private void replay(Path source, float floorDb) throws Exception {
        CarAudioV8Engine engine = new CarAudioV8Engine();
        byte[] data = new byte[PACKET * 4];
        ShortBuffer pcm = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer();
        float[] block = new float[BLOCK * 2];
        try (InputStream in = new BufferedInputStream(Files.newInputStream(source))) {
            int bytes;
            while ((bytes = in.readNBytes(data, 0, data.length)) != 0) {
                if (bytes % 4 != 0) throw new IllegalArgumentException("partial stereo frame");
                for (int pos = 0; pos < bytes/4; pos += BLOCK) {
                    int n = Math.min(BLOCK, bytes/4 - pos);
                    for (int k = 0; k < 2*n; k++) block[k] = pcm.get(2*pos+k) / 32768f;
                    engine.process(block, n, 2, 48000, 1f, floorDb);
                    for (int k = 0; k < 2*n; k += 2) {
                        measure(pcm.get(2*pos+k) / 32768., pcm.get(2*pos+k+1) / 32768., block[k], block[k+1]);
                    }
                }
            }
        }
        if (windows == 0 || !Double.isFinite(peak) || peak > CarAudioDynamicsEngine.SAMPLE_PEAK_CEILING + 1e-6)
            throw new AssertionError("empty meter or invalid peak: " + peak);
        System.out.printf(Locale.ROOT,"floor=%.0f frames=%d peak=%.6f hot=%d/%d (%.3f%%)%n",
                floorDb, frames, peak, hot, windows, 100.0 * hot/windows);
        for (int b = 0; b < bins.size(); b++) {
            List<Double> values = bins.get(b);
            Collections.sort(values);
            int n = values.size();
            if (n == 0) continue;
            double median = .5 * (values.get((n-1)/2) + values.get(n/2));
            System.out.printf(Locale.ROOT,"  input=[%.0f,%.0f) n=%d outputMedian=%.3f dBFS%n",
                    EDGES[b], EDGES[b+1], n, median);
        }
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 1) throw new IllegalArgumentException("expected one 48 kHz stereo s16le PCM file");
        for (float floor : new float[]{-68f, -52f}) new B01ProgramReplay().replay(Path.of(args[0]), floor);
    }
}
