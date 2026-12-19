package xyz.doikki.videoplayer.exo;

import com.google.android.exoplayer2.C;
import com.google.android.exoplayer2.audio.BaseAudioProcessor;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;

import xyz.doikki.videoplayer.exo.CarAudioDynamicsEngine.Mode;

/** One PCM processor per Exo sink. Original sound is a byte copy, not a DSP preset. */
public final class AudioGainProcessor extends BaseAudioProcessor {
    public interface GainProvider { float getGain(); }

    private static final long REPORT_INTERVAL_NS = 1_000_000_000L;
    public static final long CABIN_NOISE_STALE_MS = 45_000L;
    private static final float PCM16_SCALE = 32768f;
    private final GainProvider gainProvider;
    private final CarAudioDynamicsEngine dynamics = new CarAudioDynamicsEngine();
    private volatile float gain = 1f;
    private volatile float playbackSpeed = 1f;
    private double windowPower;
    private long windowSamples;
    private float windowPeak;
    private volatile long queueCalls;
    private volatile float lastAppliedGain = 1f;
    private static volatile float latestOutputRmsDb = -96f;
    private static volatile long latestOutputTimeMs;
    private static volatile float latestCabinNoiseFloorDb = Float.NaN;
    private static volatile long latestCabinNoiseTimeMs;

    private static long monotonicMs() { return System.nanoTime() / 1_000_000L; }

    /** No recent PCM is not a proven quiet gap (e.g. during rebuffering). */
    public static float latestOutputRmsDb() {
        long ts = latestOutputTimeMs;
        return ts == 0L || monotonicMs() - ts > 300L ? Float.NaN : latestOutputRmsDb;
    }

    /** Publishes the latest zero-feedback 50–250 Hz cabin road-noise floor (dBFS) for V8 adaptation. */
    public static void updateCabinNoiseFloorDb(float floorDb) {
        if (Float.isNaN(floorDb) || Float.isInfinite(floorDb)) return;
        latestCabinNoiseFloorDb = floorDb;
        latestCabinNoiseTimeMs = monotonicMs();
    }

    /** Clears cabin road-noise adaptation input (e.g. when cabin mic stops or is silenced). */
    public static void clearCabinNoiseFloor() {
        latestCabinNoiseFloorDb = Float.NaN;
        latestCabinNoiseTimeMs = 0L;
    }

    /** Returns the recent 50–250 Hz cabin noise floor in dBFS, or {@code NaN} if unavailable/stale. */
    public static float latestCabinNoiseFloorDb() {
        long ts = latestCabinNoiseTimeMs;
        if (ts == 0L || monotonicMs() - ts >= CABIN_NOISE_STALE_MS) return Float.NaN;
        return latestCabinNoiseFloorDb;
    }
    private long lastReportNs;
    private float[] scratch = new float[0];

    // An immutable marker handles both setting changes and same-format source changes. DSP state
    // itself belongs to the renderer: never lock the render thread against UI or preference I/O.
    private static final class Signal {
        final Mode mode;
        Signal(Mode mode) { this.mode = mode; }
    }
    private volatile Signal requested = new Signal(Mode.OFF);
    private Signal applied;
    private boolean pendingTail;

    public AudioGainProcessor() { this(null); }
    public AudioGainProcessor(GainProvider provider) { gainProvider = provider; }
    public static AudioGainProcessor create() { return new AudioGainProcessor(); }
    public static AudioGainProcessor create(GainProvider provider) { return new AudioGainProcessor(provider); }
    public void setGain(float value) { if (!Float.isNaN(value)) gain = clampGain(value); }
    public float getGain() { return gainProvider == null ? gain : clampGain(gainProvider.getGain()); }

    public void setPlaybackSpeed(float speed) {
        playbackSpeed = speed > 0f && Float.isFinite(speed) ? speed : 1f;
    }

    public synchronized void setMode(Mode mode) {
        if (requested.mode != mode) requested = new Signal(mode);
    }

    public synchronized void beginSource() { requested = new Signal(requested.mode); }
    public long queueCount() { return queueCalls; }
    public float appliedGain() { return lastAppliedGain; }
    public float v8NoiseAdapt() { return dynamics.v8NoiseAdapt(); }

    @Override protected AudioFormat onConfigure(AudioFormat input) throws UnhandledAudioFormatException {
        if ((input.encoding != C.ENCODING_PCM_16BIT && input.encoding != C.ENCODING_PCM_FLOAT)
                || input.sampleRate <= 0 || input.channelCount <= 0) {
            throw new UnhandledAudioFormatException(input);
        }
        // Keep the processor attached in Original mode too, so changing mode never rebuilds the sink.
        return input;
    }

    private void resetMeter() {
        windowPower = 0;
        windowSamples = 0;
        windowPeak = 0;
    }

    @Override protected void onFlush() {
        pendingTail = false;
        resetMeter();
        dynamics.resetStreamBuffers();
        lastAppliedGain = 1f;
        if (inputAudioFormat != AudioFormat.NOT_SET) {
            int blockSamples = Math.max(1, inputAudioFormat.sampleRate / 100) * inputAudioFormat.channelCount;
            if (scratch.length < blockSamples) scratch = new float[blockSamples];
        }
    }

    @Override protected void onQueueEndOfStream() {
        // queueCalls is lifetime telemetry, not evidence that the current source has audio.
        boolean drain = pendingTail && applied == requested && inputAudioFormat != AudioFormat.NOT_SET;
        pendingTail = false;
        if (!drain || getGain() <= 0.0001f) return;
        int rate = inputAudioFormat.sampleRate;
        int channels = inputAudioFormat.channelCount;
        int bytesPerFrame = inputAudioFormat.bytesPerFrame;
        if (rate <= 0 || channels <= 0 || bytesPerFrame <= 0) return;
        int tailFrames = CarAudioV8Engine.delayFrames(rate);
        int bytes = tailFrames * bytesPerFrame;
        if (bytes <= 0) return;
        int blockFrames = Math.max(1, rate / 100);
        int blockSamples = blockFrames * channels;
        if (scratch.length < blockSamples) scratch = new float[blockSamples];
        boolean floats = inputAudioFormat.encoding == C.ENCODING_PCM_FLOAT;
        float userGain = getGain();
        float cabinNoiseFloorDb = latestCabinNoiseFloorDb();
        ByteBuffer output = replaceOutputBuffer(bytes).order(ByteOrder.nativeOrder());
        int remaining = tailFrames;
        while (remaining > 0) {
            int count = Math.min(remaining, blockFrames);
            int samples = count * channels;
            Arrays.fill(scratch, 0, samples, 0f);
            dynamics.process(scratch, count, channels, rate, Mode.CAR_DIALOGUE_V8, userGain, cabinNoiseFloorDb);
            for (int i = 0; i < samples; i++) {
                float value = scratch[i];
                if (floats) {
                    output.putFloat(value);
                } else {
                    int quantized = Math.max(Short.MIN_VALUE, Math.min(Short.MAX_VALUE, Math.round(value * PCM16_SCALE)));
                    output.putShort((short) quantized);
                }
            }
            remaining -= count;
        }
        output.flip();
    }

    @Override protected void onReset() {
        pendingTail = false;
        applied = null;
        dynamics.reset();
        queueCalls = 0;
        lastReportNs = 0;
    }

    @Override public void queueInput(ByteBuffer input) {
        int bytes = input.remaining();
        if (bytes == 0) return;
        Signal signal = requested;
        boolean changed = signal != applied;
        if (changed) {
            resetMeter();
            dynamics.resetSource();
            applied = signal;
        }
        Mode mode = signal.mode;
        pendingTail = false;
        long now = System.nanoTime();
        boolean report = changed || queueCalls == 0 || now - lastReportNs >= REPORT_INTERVAL_NS;
        if (report) lastReportNs = now;
        ByteBuffer output = replaceOutputBuffer(bytes).order(ByteOrder.nativeOrder());
        queueCalls++;
        if (mode == Mode.ORIGINAL) {
            output.put(input);
            output.flip();
            updateBypassOutputRms(output, bytes);
            lastAppliedGain = 1f;
            if (report) log("queue n=" + queueCalls + " mode=" + mode + " bypass=true bytes=" + bytes);
            return;
        }

        float userGain = getGain();
        if (mode == Mode.OFF && userGain == 1f) {
            output.put(input);
            output.flip();
            updateBypassOutputRms(output, bytes);
            lastAppliedGain = 1f;
            if (report) log("queue n=" + queueCalls + " mode=" + mode + " user=1.0 bytes=" + bytes);
            return;
        }
        input.order(ByteOrder.nativeOrder());
        int channels = inputAudioFormat.channelCount, rate = inputAudioFormat.sampleRate;
        boolean floats = inputAudioFormat.encoding == C.ENCODING_PCM_FLOAT;
        int frames = bytes / inputAudioFormat.bytesPerFrame;
        int remaining = frames;
        float inputPeak = 0f, outputPeak = 0f;
        double inputPower = 0d, outputPower = 0d;
        float appliedGain = userGain;
        float speed = playbackSpeed;
        dynamics.setPlaybackSpeed(speed);
        float cabinNoiseFloorDb = mode == Mode.CAR_DIALOGUE_V8 ? latestCabinNoiseFloorDb() : Float.NaN;
        while (remaining > 0) {
            int count = Math.min(remaining, Math.max(1, rate / 100));
            int samples = count * channels;
            for (int i = 0; i < samples; i++) {
                float value = floats ? input.getFloat() : input.getShort() / PCM16_SCALE;
                scratch[i] = Float.isNaN(value) || Float.isInfinite(value) ? 0f : Math.max(-1f, Math.min(1f, value));
                if (report) {
                    inputPeak = Math.max(inputPeak, Math.abs(scratch[i]));
                    inputPower += (double) scratch[i] * scratch[i];
                }
            }
            appliedGain = dynamics.process(scratch, count, channels, rate, mode, userGain, cabinNoiseFloorDb);
            for (int i = 0; i < samples; i++) {
                float value = scratch[i];
                if (floats) {
                    output.putFloat(value);
                } else {
                    int quantized = Math.max(Short.MIN_VALUE, Math.min(Short.MAX_VALUE, Math.round(value * PCM16_SCALE)));
                    output.putShort((short) quantized);
                    value = quantized / PCM16_SCALE;
                }
                outputPower += (double) value * value;
                outputPeak = Math.max(outputPeak, Math.abs(value));
            }
            remaining -= count;
        }
        output.put(input); // Exo supplies whole frames; do not drop any trailing bytes.
        output.flip();
        pendingTail = mode == Mode.CAR_DIALOGUE_V8 && frames > 0 && userGain > 0.0001f;
        lastAppliedGain = appliedGain;
        if (frames > 0 && channels > 0) {
            windowPower += outputPower;
            windowSamples += (long) frames * channels;
            windowPeak = Math.max(windowPeak, outputPeak);
            double blockPower = outputPower / (frames * (double) channels);
            latestOutputRmsDb = (float) (10d * Math.log10(Math.max(1e-10, blockPower)));
            latestOutputTimeMs = monotonicMs();
        }
        if (report) {
            String extra = "";
            if (mode == Mode.CAR_DIALOGUE_V8) {
                // The legacy rmsRatio is just one packet and spans the lookahead delay. Report
                // actual output over the whole interval as well; this is not cabin SPL or OEM volume.
                double rmsDb = 10 * Math.log10(Math.max(1e-10, windowPower / Math.max(1L, windowSamples)));
                extra = String.format(java.util.Locale.US,
                        " adapt=%.2f speed=%.2f trimDb=%.2f winDb=%.1f winPeak=%.4f winFrames=%d",
                        dynamics.v8NoiseAdapt(), speed, dynamics.v8ComfortCutDb(), rmsDb, windowPeak,
                        windowSamples / channels)
                        + (Float.isNaN(cabinNoiseFloorDb) ? "" : String.format(java.util.Locale.US,
                        " floor=%.1f floorAgeMs=%d", cabinNoiseFloorDb, monotonicMs() - latestCabinNoiseTimeMs));
            }
            log("queue n=" + queueCalls + " mode=" + mode + " user=" + userGain
                    + " gain=" + appliedGain + " frames=" + frames + " channels=" + channels
                    + " inPeak=" + inputPeak + " outPeak=" + outputPeak
                    + " rmsRatio=" + (inputPower > 0d ? Math.sqrt(outputPower / inputPower) : 0d)
                    + extra);
            resetMeter();
        }
    }

    private void updateBypassOutputRms(ByteBuffer buf, int bytes) {
        if (bytes <= 0 || inputAudioFormat == AudioFormat.NOT_SET) return;
        boolean floats = inputAudioFormat.encoding == C.ENCODING_PCM_FLOAT;
        int sampleBytes = floats ? 4 : 2;
        int totalSamples = bytes / sampleBytes;
        if (totalSamples <= 0) return;
        int stride = Math.max(1, totalSamples / 64);
        double power = 0d;
        int n = 0;
        int startPos = buf.position();
        for (int i = 0; i < totalSamples; i += stride) {
            int byteOffset = startPos + i * sampleBytes;
            float v = floats ? buf.getFloat(byteOffset) : (buf.getShort(byteOffset) / PCM16_SCALE);
            if (Float.isNaN(v) || Float.isInfinite(v)) v = 0f;
            power += (double) v * v;
            n++;
        }
        if (n > 0) {
            latestOutputRmsDb = (float) (10d * Math.log10(Math.max(1e-10, power / n)));
            latestOutputTimeMs = monotonicMs();
        }
    }

    private static float clampGain(float value) {
        return Float.isNaN(value) ? 1f : Math.max(0f, Math.min(5f, value));
    }

    private static void log(String message) {
        try { android.util.Log.i("CarAudioGain", message); } catch (RuntimeException ignored) { /* host JVM */ }
    }
}
