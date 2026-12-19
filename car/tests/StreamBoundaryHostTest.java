package xyz.doikki.videoplayer.exo;

import com.google.android.exoplayer2.C;
import com.google.android.exoplayer2.audio.AudioProcessor.AudioFormat;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import xyz.doikki.videoplayer.exo.CarAudioDynamicsEngine.Mode;

/** Exercise real Exo PCM drain and independently owned prefetch sessions. No UI or network. */
public final class StreamBoundaryHostTest {
    private static void check(boolean ok, String msg) { if (!ok) throw new AssertionError(msg); }

    private static void audio(int rate, int channels, int format) throws Exception {
        boolean floats = format == C.ENCODING_PCM_FLOAT;
        int delay = rate * 15 / 1000;
        AudioGainProcessor p = new AudioGainProcessor();
        p.setMode(Mode.CAR_DIALOGUE_V8);
        p.configure(new AudioFormat(rate, channels, format));
        int frameBytes = channels * (floats ? 4 : 2);
        for (int scenario = 0; scenario < 6; scenario++) {
            p.flush();
            p.setGain(1f);
            p.setMode(scenario == 5 ? Mode.ORIGINAL : Mode.CAR_DIALOGUE_V8);
            ByteBuffer in = ByteBuffer.allocateDirect(frameBytes * 512).order(ByteOrder.nativeOrder());
            in.position(in.capacity() - 22 * frameBytes);
            if (floats) in.putFloat(.6f); else in.putShort((short) 18000);
            in.rewind();
            p.queueInput(in);
            check(p.getOutput().remaining() == frameBytes * 512, "PCM framing");
            if (scenario == 1) p.flush();
            if (scenario == 2) p.beginSource();
            if (scenario == 3) p.setGain(0f);
            if (scenario == 4) p.setMode(Mode.ORIGINAL);
            p.queueEndOfStream();
            ByteBuffer tail = p.getOutput().order(ByteOrder.nativeOrder());
            if (scenario == 0) {
                check(tail.remaining() == delay * frameBytes, "15 ms tail");
                double peak = 0;
                while (tail.hasRemaining()) {
                    double x = floats ? tail.getFloat() : tail.getShort() / 32768d;
                    peak = Math.max(peak, Math.abs(x));
                }
                check(peak > .1 && peak <= CarAudioDynamicsEngine.SAMPLE_PEAK_CEILING + .00004, "missing or clipped tail");
            } else check(!tail.hasRemaining(), "phantom tail in scenario " + scenario);
            p.queueEndOfStream();
            check(!p.getOutput().hasRemaining() && p.isEnded(), "tail emitted twice");
        }
    }

    public static void main(String[] args) throws Exception {
        audio(48000, 2, C.ENCODING_PCM_16BIT);
        audio(44100, 1, C.ENCODING_PCM_FLOAT);
        audio(96000, 6, C.ENCODING_PCM_16BIT);
        HlsSession a = new HlsSession(), b = new HlsSession();
        HlsPrefetchEngine old = new HlsPrefetchEngine(null, null, null);
        HlsPrefetchEngine replacement = new HlsPrefetchEngine(null, null, null);
        HlsPrefetchEngine other = new HlsPrefetchEngine(null, null, null);
        a.replace(old); b.replace(other); a.replace(replacement);
        check(old.isClosed() && !replacement.isClosed() && !other.isClosed(), "source replacement isolation");
        a.closeActivePrefetch(); a.closeActivePrefetch();
        check(!other.isClosed() && replacement.isClosed(), "release isolation");
        b.closeActivePrefetch();
        check(other.isClosed(), "other session leak");
        System.out.println("StreamBoundaryHostTest PASS 18 EOS cases and independent prefetch sessions");
    }
}
