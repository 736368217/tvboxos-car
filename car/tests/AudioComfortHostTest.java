import com.google.android.exoplayer2.C;
import com.google.android.exoplayer2.audio.AudioProcessor.AudioFormat;
import xyz.doikki.videoplayer.exo.AudioGainProcessor;
import xyz.doikki.videoplayer.exo.CarAudioDynamicsEngine;
import xyz.doikki.videoplayer.exo.CarAudioDynamicsEngine.Mode;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Locale;

/** B01 pre-ADSP tests at fixed app gain; neither the OEM volume index nor cabin SPL is observable here. */
public final class AudioComfortHostTest {
    private static int checks;
    private static final StringBuilder failures = new StringBuilder();
    private static void check(boolean ok, String message) {
        checks++;
        if (!ok) failures.append(message).append('\n');
    }

    private static final class Signal {
        final AudioGainProcessor sink = AudioGainProcessor.create();
        final int rate;
        final int packet;
        final ByteBuffer in;
        double peak;
        long emitted;

        Signal(int rate, int packet) throws Exception {
            this.rate = rate;
            this.packet = packet;
            in = ByteBuffer.allocateDirect(packet * 4).order(ByteOrder.nativeOrder());
            sink.setMode(Mode.CAR_DIALOGUE_V8);
            sink.configure(new AudioFormat(rate, 2, C.ENCODING_PCM_16BIT));
            sink.flush();
        }

        // 0 = metering tone, 1/2 = normalized low/high harmonic voices, 3 = digital silence.
        double play(int kind, double rmsDb, int durationMs, int startMs, int endMs) {
            double amp = Math.sqrt(2) * Math.pow(10, rmsDb / 20);
            int frames = durationMs * rate / 1000, count = 0;
            double energy = 0;
            for (int base = 0; base < frames; base += packet) {
                int n = Math.min(packet, frames - base);
                in.clear();
                for (int f = 0; f < n; f++) {
                    double t = 2 * Math.PI * (emitted + f) / rate;
                    double sample;
                    if (kind == 1 || kind == 2) {
                        double hz = kind == 1 ? 140 : 320;
                        sample = (.58 * Math.sin(hz * t) + .32 * Math.sin(hz * 2 * t)
                                + .18 * Math.sin(hz * 5 * t)) / Math.sqrt(.58*.58 + .32*.32 + .18*.18);
                    } else sample = kind == 3 ? 0 : Math.sin(1000 * t);
                    short x = (short) Math.round(32767 * amp * sample);
                    in.putShort(x).putShort(x);
                }
                in.flip();
                sink.queueInput(in);
                ByteBuffer out = sink.getOutput().order(ByteOrder.nativeOrder());
                if (out.remaining() != n * 4 || in.hasRemaining()) throw new AssertionError("PCM framing");
                for (int f = 0; f < n; f++) {
                    short left = out.getShort(), right = out.getShort();
                    if (left != right) throw new AssertionError("unlinked center");
                    double x = left / 32768.0;
                    peak = Math.max(peak, Math.abs(x));
                    if (base + f >= startMs * rate / 1000 && base + f < endMs * rate / 1000) {
                        energy += x * x;
                        count++;
                    }
                }
                emitted += n;
            }
            if (count == 0) throw new AssertionError("empty meter");
            return 10 * Math.log10(Math.max(1e-12, energy / count));
        }
    }

    private static void transition(int kind, int rate, int packet, float floor) throws Exception {
        AudioGainProcessor.updateCabinNoiseFloorDb(floor);
        Signal s = new Signal(rate, packet);
        double normal = s.play(kind, -27, 30000, 29000, 30000);
        double soft = s.play(kind, -37, 3000, 2500, 3000);
        double onset = s.play(kind, -17, 400, 20, 220); // skip 15 ms delayed samples
        double strong = s.play(kind, -17, 1300, 800, 1300);
        double resume = s.play(kind, -27, 500, 200, 500);
        s.play(3, 0, 6000, 100, 6000);
        double wake = s.play(kind, -27, 500, 20, 220);
        System.out.printf(Locale.ROOT,
                "voice=%d rate=%d packet=%d floor=%.0f normal=%.2f soft=%.2f onset=%.2f strong=%.2f resume=%.2f wake=%.2f%n",
                kind, rate, packet, floor, normal, soft, onset, strong, resume, wake);
        check(Math.abs(onset - strong) < 1.9, "onset overshoot >= one common B01 volume step");
        check(onset - normal < 6.8 && strong - normal > 2, "tame a raised line, don't flatten it");
        check(normal - soft >= 4.5 && normal - soft <= 8.8, "quiet speech must remain distinct and audible");
        check(Math.abs(normal - wake) < 1.7, "first word lost after pause");
        check(Math.abs(normal - resume) < 1.9, "lingering gain reduction on next line");
        check(s.peak <= CarAudioDynamicsEngine.SAMPLE_PEAK_CEILING + 1.0 / 32768, "ceiling");
    }

    private static void timingAndMute() throws Exception {
        AudioGainProcessor.updateCabinNoiseFloorDb(-52f);
        double reference = 0;
        for (float speed : new float[]{1f, 2f, 0.5f}) {
            Signal s = new Signal(48000, 2048);
            s.sink.setPlaybackSpeed(speed);
            int duration = Math.round(8000 * speed);
            s.play(0, -27, duration, 0, duration);
            double adapt = s.sink.v8NoiseAdapt();
            check(Math.abs(adapt - (1 - Math.exp(-1))) < .003, "8 s cabin rise at " + speed + ": " + adapt);
            if (speed == 1f) reference = adapt;
            check(Math.abs(adapt - reference) < .001, "rate-dependent noise gain");
            AudioGainProcessor.clearCabinNoiseFloor();
            s.play(0, -27, duration, 0, duration);
            check(Math.abs(s.sink.v8NoiseAdapt() - adapt * Math.exp(-8.0/15)) < .003, "15 s decay at " + speed);
            AudioGainProcessor.updateCabinNoiseFloorDb(-52f);
        }
        AudioGainProcessor.clearCabinNoiseFloor();
        Signal s = new Signal(48000, 2048);
        s.play(0, -18, 500, 100, 500);
        s.sink.setGain(0);
        check(s.play(0, -18, 80, 0, 80) == -120, "mute must be immediate");
        s.sink.setGain(1);
        check(s.play(3, 0, 80, 0, 80) == -120, "pre-mute lookahead must not leak after unmute");
        s.sink.setPlaybackSpeed(Float.NaN);
        check(Double.isFinite(s.play(0, -21, 300, 50, 300)) && Float.isFinite(s.sink.v8NoiseAdapt()),
                "invalid speed must not poison DSP state");
    }

    // Even if a 2 dB speaker change contaminated the noise measurement by the same amount,
    // it must not create a second 2 dB step. This is a controlled input, not a measured knob.
    private static void cabinAndManualGain() throws Exception {
        AudioGainProcessor.updateCabinNoiseFloorDb(-57f);
        Signal s = new Signal(48000, 2048);
        double before = s.play(0, -27, 40000, 39000, 40000);
        AudioGainProcessor.updateCabinNoiseFloorDb(-55f);
        double after = s.play(0, -27, 40000, 39000, 40000);
        check(after > before && after - before < .5, "excessive road-noise feedback");
        s.sink.setGain(.95f);
        double manual = s.play(0, -27, 1500, 1000, 1500);
        check(Math.abs(manual - after - 20 * Math.log10(.95)) < .03,
                "DSP must not fight a manual volume change");
        System.out.printf(Locale.ROOT, "+2dB noise only: %+.2f dB, 100→95 app gain only: %+.2f dB%n",
                after - before, manual - after);
    }

    public static void main(String[] args) throws Exception {
        try {
            for (float floor : new float[]{-68, -56, -52}) transition(0, 48000, 2048, floor);
            transition(1, 44100, 1024, -52);
            transition(2, 48000, 480, -52);
            timingAndMute();
            cabinAndManualGain();
            if (failures.length() > 0) throw new AssertionError(failures.toString());
            System.out.println("AudioComfortHostTest PASS checks=" + checks);
        } finally {
            AudioGainProcessor.clearCabinNoiseFloor();
        }
    }
}
