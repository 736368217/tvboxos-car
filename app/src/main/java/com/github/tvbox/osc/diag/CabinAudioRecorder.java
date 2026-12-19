package com.github.tvbox.osc.diag;

import android.Manifest;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.media.AudioDeviceInfo;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.AudioRecordingConfiguration;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.media.MediaRecorder;
import android.os.Build;
import android.util.Log;

import com.github.tvbox.osc.car.CarEnhance;
import com.github.tvbox.osc.util.HawkConfig;
import com.orhanobut.hawk.Hawk;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.Charset;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import xyz.doikki.videoplayer.exo.AudioGainProcessor;

/**
 * Opt-in playback-bound cabin audio recorder, noise observer, and R2 cloud uploader (U2 probe).
 *
 * <p>Design strictly follows {@code 53-recording-and-vehicle-condition-development-guide.md}:</p>
 * <ul>
 *   <li>Disabled by default; requires explicit user toggle in Advanced Settings and runtime
 *       {@code RECORD_AUDIO} permission.</li>
 *   <li>Uses {@link MediaRecorder.AudioSource#VOICE_RECOGNITION} (fallback {@code DEFAULT}) and
 *       never requests {@code AudioFocus}.</li>
 *   <li>Monitors {@link AudioManager.AudioRecordingCallback} and {@code isClientSilenced()}: yields
 *       immediately ({@link State#SUSPENDED_FOR_AI}) whenever car AI ASR, phone/VoIP, or BT SCO
 *       opens a capture session, then resumes after a 5 s clear cooldown.</li>
 *   <li>Encodes 60 s slices into 16 kHz mono 32 kbps AAC-LC ({@code .m4a}, ~240 KiB, safely under
 *       R2's 512 KiB limit) and uploads via {@link DiagLog}'s OkHttp/DoH channel with public
 *       {@code audio_latest.json} and {@code audio_dates/YYYY-MM-DD.json} indexes.</li>
 * </ul>
 */
public final class CabinAudioRecorder {

    public static final String TAG = "CabinAudioRec";
    private static final int SAMPLE_RATE = 16_000;
    private static final int BIT_RATE = 32_000;
    private static final int FRAME_SAMPLES = 320; // 20 ms @ 16 kHz
    private static final long SLICE_DURATION_MS = 60_000L;
    private static final long MIN_UPLOAD_DURATION_MS = 8_000L;
    private static final int MAX_UPLOAD_BYTES = 420 * 1024;
    private static final long MAX_LOCAL_CACHE_BYTES = 32L * 1024 * 1024;
    private static final int MAX_DAILY_CLIPS = 240;
    private static final long AI_YIELD_COOLDOWN_MS = 5_000L;
    private static final String PREFS_NAME = "cabin_audio_recorder";
    private static final String PREF_LAST_CONFIG = "last_working_config";
    private static final Charset UTF8 = Charset.forName("UTF-8");

    public enum State {
        IDLE,
        WAITING_PERMISSION,
        STARTING,
        RUNNING,
        SILENCED,
        SUSPENDED_FOR_AI,
        INTERRUPTED,
        STOPPING
    }

    private static final CabinAudioRecorder INSTANCE = new CabinAudioRecorder();

    private final CabinNoiseEstimator noiseEstimator = new CabinNoiseEstimator(SAMPLE_RATE, AudioGainProcessor.CABIN_NOISE_STALE_MS);
    private final ExecutorService finalizer = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "cabin-audio-finalize");
        t.setDaemon(true);
        return t;
    });
    private final ExecutorService uploader = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "cabin-audio-upload");
        t.setDaemon(true);
        return t;
    });

    private volatile Context appContext;
    private volatile State state = State.IDLE;
    private volatile boolean playbackActive;
    private volatile String currentTitle = "";
    private volatile String activeSourceName = "-";
    private volatile String lastUploadSummary = "尚未上传";
    private volatile float lastKnownNoiseFloorDb = Float.NaN;
    private volatile String lastDiagError = "";
    private volatile CaptureConfig lastWorkingConfig;
    private volatile boolean inputDevicesLogged;
    private volatile boolean otherSessionsLogged;
    private volatile boolean encoderLogged;
    private volatile int lastTriedConfigs;

    public interface SelfTestCallback {
        void onResult(String summary);
    }
    private volatile int activeSessionId = -1;
    private volatile boolean yieldRequested;
    private volatile long lastYieldEventMs;

    private final AtomicInteger silencedEvents = new AtomicInteger(0);
    private final AtomicInteger yieldEvents = new AtomicInteger(0);
    private final Object quotaLock = new Object();
    private final AtomicInteger uploadedToday = new AtomicInteger(0);
    private volatile String uploadedDay = "";
    private volatile long latestPublishedAtMs;

    private Thread captureThread;
    private volatile boolean selfTestRunning;
    private volatile AudioRecord activeRecord;
    private volatile AtomicBoolean activeRecordStopped;
    private final Set<File> activeSliceFiles = Collections.synchronizedSet(new HashSet<>());
    private volatile boolean stopRequested;
    private volatile int captureGeneration;
    private AudioManager.AudioRecordingCallback recordingCallback;
    private boolean callbackRegistered;

    private CabinAudioRecorder() {
    }

    public static CabinAudioRecorder get() {
        return INSTANCE;
    }

    void initialize(Context context) {
        if (context != null) {
            appContext = context.getApplicationContext();
            if (lastWorkingConfig == null) {
                lastWorkingConfig = loadSavedConfig(appContext);
            }
            finalizer.execute(this::cleanStaleTempFiles);
        }
    }

    public static boolean isEnabled() {
        try {
            Object raw = Hawk.get(HawkConfig.CABIN_AUDIO_DIAG, false);
            if (raw instanceof Boolean) return (Boolean) raw;
            return "true".equalsIgnoreCase(String.valueOf(raw));
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static boolean setEnabled(Context context, boolean enabled) {
        if (enabled && !hasRecordPermission(context)) {
            Hawk.put(HawkConfig.CABIN_AUDIO_DIAG, false);
            DiagLog.event("cabin_rec_toggle denied_no_permission");
            INSTANCE.syncState(context);
            return false;
        }
        Hawk.put(HawkConfig.CABIN_AUDIO_DIAG, enabled);
        DiagLog.event("cabin_rec_toggle enabled=" + enabled);
        INSTANCE.syncState(context);
        return true;
    }

    public boolean isActivelyRecording() {
        return state == State.RUNNING;
    }

    /** Called by PlayFragment on playback start/pause/stop/destroy. */
    public synchronized void onPlaybackStateChanged(Context context, boolean playing, String title) {
        if (context != null) appContext = context.getApplicationContext();
        playbackActive = playing;
        if (title != null && !title.isEmpty()) currentTitle = title;
        syncState(appContext);
        if (!playing) setState(State.IDLE);
    }

    /** Re-evaluates whether capture should run based on user toggle, permission, and playback state. */
    public synchronized void syncState(Context context) {
        if (context != null) appContext = context.getApplicationContext();
        boolean want = isEnabled() && playbackActive && appContext != null;
        if (!want) {
            stopCaptureLocked();
            return;
        }
        if (!hasRecordPermission(appContext)) {
            stopCaptureLocked();
            setState(State.WAITING_PERMISSION);
            return;
        }
        if (captureThread != null && captureThread.isAlive()) {
            return;
        }
        startCaptureLocked();
    }

    public static boolean hasRecordPermission(Context context) {
        if (context == null) return false;
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true;
        try {
            return context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED;
        } catch (Throwable ignored) {
            return false;
        }
    }

    public String statusSummary() {
        if (!isEnabled()) return "已关闭";
        float nf = noiseEstimator.noiseFloorDb();
        if (!Float.isNaN(nf)) lastKnownNoiseFloorDb = nf;
        float shown = !Float.isNaN(nf) ? nf : lastKnownNoiseFloorDb;
        String noise = Float.isNaN(shown)
                ? "-"
                : String.format(Locale.US, "%.1fdB", shown);
        if (!DiagLog.uploadEnabled()) return state.name() + " · 底噪" + noise + " · 仅本机";
        int pending = countPendingClips();
        String pendingPart = pending > 0 ? (" · 待传" + pending + "段") : "";
        String err = lastDiagError;
        String errPart = (err != null && !err.isEmpty()) ? (" · " + err) : "";
        return state.name() + " · 底噪" + noise + pendingPart + errPart + " · " + lastUploadSummary;
    }

    private int countPendingClips() {
        if (appContext == null) return 0;
        File[] files = audioDir().listFiles((d, n) -> n.endsWith(".m4a.json"));
        return files == null ? 0 : files.length;
    }

    /** 补传离线或因网络抖动滞留在本地的录音分片（由 DiagLog 上传成功或手动立即上传触发）。 */
    public void retryPendingUploads() {
        if (appContext == null || !isEnabled() || !DiagLog.uploadEnabled()) return;
        uploader.execute(() -> {
            prepareLegacyClipsForRetry();
            File[] metas = audioDir().listFiles((d, n) -> n.endsWith(".m4a.json"));
            if (metas == null || metas.length == 0) return;
            Arrays.sort(metas, Comparator.comparingLong(File::lastModified));
            int sent = 0;
            String today = new SimpleDateFormat("yyyy-MM-dd", Locale.US).format(new Date());
            for (File metaFile : metas) {
                if (sent >= 6 || !hasDailyUploadQuota(today)) break;
                ClipMeta meta = loadSidecarMeta(metaFile);
                if (meta == null) {
                    String name = metaFile.getName();
                    File audioFile = new File(metaFile.getParentFile(), name.substring(0, name.length() - 5));
                    if (!audioFile.isFile()) {
                        //noinspection ResultOfMethodCallIgnored
                        metaFile.delete();
                    } else {
                        Log.w(TAG, "pending sidecar unreadable; keep clip=" + audioFile.getName());
                    }
                    continue;
                }
                if (!meta.file.isFile()) {
                    //noinspection ResultOfMethodCallIgnored
                    metaFile.delete();
                    continue;
                }
                if (!uploadClip(meta)) {
                    // 网络仍不通时提前退出，避免无谓连续超时
                    break;
                }
                sent++;
            }
        });
    }

    private void setState(State next) {
        if (state == next) return;
        state = next;
    }

    private boolean hasDailyUploadQuota(String day) {
        synchronized (quotaLock) {
            if (!day.equals(uploadedDay)) {
                uploadedDay = day;
                uploadedToday.set(0);
            }
            return uploadedToday.get() < MAX_DAILY_CLIPS;
        }
    }

    private void recordDailyUpload(String day) {
        synchronized (quotaLock) {
            if (!day.equals(uploadedDay)) {
                uploadedDay = day;
                uploadedToday.set(0);
            }
            uploadedToday.incrementAndGet();
        }
    }

    private void startCaptureLocked() {
        if (selfTestRunning) return;
        final int generation = ++captureGeneration;
        stopRequested = false;
        yieldRequested = false;
        registerRecordingCallback();
        setState(State.STARTING);
        captureThread = new Thread(() -> captureLoop(generation), "cabin-audio-capture");
        captureThread.setDaemon(true);
        captureThread.start();
    }

    private void cleanStaleTempFiles() {
        if (appContext == null) return;
        File[] temps = audioDir().listFiles((dir, name) -> name.endsWith(".m4a.tmp"));
        if (temps == null) return;
        for (File f : temps) {
            if (!f.isFile()) continue;
            String baseName = f.getName().substring(0, f.getName().length() - 4);
            File target = new File(f.getParentFile(), baseName);
            if (isActiveSlice(f) || isActiveSlice(target)) continue;
            //noinspection ResultOfMethodCallIgnored
            f.delete();
        }
    }

    private void prepareLegacyClipsForRetry() {
        cleanStaleTempFiles();
        File[] files = audioDir().listFiles((dir, name) -> name.endsWith(".m4a"));
        if (files == null) return;
        for (File file : files) {
            if (!file.isFile() || isActiveSlice(file)
                    || file.length() <= 1024 || file.length() > MAX_UPLOAD_BYTES) continue;
            File sidecar = sidecarFor(file);
            ClipMeta existing = sidecar.isFile() ? loadSidecarMeta(sidecar) : null;
            if (existing != null && existing.file.isFile()) continue;
            String day = new SimpleDateFormat("yyyy-MM-dd", Locale.US).format(new Date(file.lastModified()));
            ClipMeta legacy = new ClipMeta(file, day, file.lastModified(), 0L,
                    CarEnhance.audioProcessingMode().label, Math.round(CarEnhance.appGain() * 100),
                    Float.NaN, Float.NaN,
                    "RETIRED", noiseEstimator.noiseFloorDb(),
                    activeSourceName, silencedEvents.get(), yieldEvents.get(), "");
            if (!saveSidecarMeta(legacy)) {
                lastUploadSummary = "待传信息保存失败";
                DiagLog.event("cabin_audio_sidecar_failed");
            }
        }
    }

    private void stopActiveRecordQuietly() {
        AudioRecord rec = activeRecord;
        AtomicBoolean stopped = activeRecordStopped;
        if (rec != null && stopped != null && stopped.compareAndSet(false, true)) {
            try {
                if (rec.getRecordingState() == AudioRecord.RECORDSTATE_RECORDING) {
                    rec.stop();
                }
            } catch (Throwable ignored) {
            }
        }
    }

    private void stopCaptureLocked() {
        captureGeneration++;
        stopRequested = true;
        AudioGainProcessor.clearCabinNoiseFloor();
        stopActiveRecordQuietly();
        if (captureThread != null) {
            setState(State.STOPPING);
            captureThread.interrupt();
            captureThread = null;
        }
        unregisterRecordingCallback();
        setState(State.IDLE);
    }

    private void registerRecordingCallback() {
        if (callbackRegistered || appContext == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return;
        AudioManager am = (AudioManager) appContext.getSystemService(Context.AUDIO_SERVICE);
        if (am == null) return;
        recordingCallback = new AudioManager.AudioRecordingCallback() {
            @Override
            public void onRecordingConfigChanged(List<AudioRecordingConfiguration> configs) {
                if (configs == null) return;
                int mySession = activeSessionId;
                boolean competingCall = false;
                boolean silenced = false;
                StringBuilder otherDesc = null;
                for (AudioRecordingConfiguration cfg : configs) {
                    int sid = cfg.getClientAudioSessionId();
                    if (mySession > 0 && sid == mySession) {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && cfg.isClientSilenced()) {
                            silenced = true;
                        }
                    } else {
                        int srcType = cfg.getClientAudioSource();
                        if (!otherSessionsLogged) {
                            if (otherDesc == null) otherDesc = new StringBuilder();
                            else otherDesc.append(',');
                            otherDesc.append("sid=").append(sid).append("/src=").append(srcType);
                        }
                        // B01 keeps an always-on background voice/hotword session while concurrent
                        // capture is enabled (silenced=false). Only proactively yield on active
                        // voice/VoIP call sources or when Android actually silences our session.
                        if (isActiveCallSource(srcType)) {
                            competingCall = true;
                        }
                    }
                }
                if (!otherSessionsLogged && otherDesc != null) {
                    otherSessionsLogged = true;
                    DiagLog.event("cabin_rec_other_sessions " + otherDesc);
                }
                if (competingCall || silenced) {
                    lastYieldEventMs = System.currentTimeMillis();
                    if (!yieldRequested) {
                        yieldRequested = true;
                        if (competingCall) yieldEvents.incrementAndGet();
                        if (silenced) silencedEvents.incrementAndGet();
                        DiagLog.event("cabin_rec_yield call=" + competingCall + " silenced=" + silenced);
                    }
                }
            }
        };
        try {
            am.registerAudioRecordingCallback(recordingCallback, null);
            callbackRegistered = true;
        } catch (Throwable error) {
            Log.w(TAG, "registerAudioRecordingCallback failed: " + error.getClass().getSimpleName());
        }
    }

    private void unregisterRecordingCallback() {
        if (!callbackRegistered || appContext == null || recordingCallback == null
                || Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return;
        try {
            AudioManager am = (AudioManager) appContext.getSystemService(Context.AUDIO_SERVICE);
            if (am != null) am.unregisterAudioRecordingCallback(recordingCallback);
        } catch (Throwable ignored) {
        } finally {
            callbackRegistered = false;
            recordingCallback = null;
        }
    }

    private static boolean isActiveCallSource(int audioSource) {
        return audioSource == MediaRecorder.AudioSource.VOICE_COMMUNICATION
                || audioSource == MediaRecorder.AudioSource.VOICE_CALL
                || audioSource == MediaRecorder.AudioSource.VOICE_UPLINK
                || audioSource == MediaRecorder.AudioSource.VOICE_DOWNLINK;
    }

    private static final class CaptureConfig {
        final int source;
        final String sourceName;
        final int sampleRate;
        final int channelMask;
        final int channelIndexMask;
        final int channelCount;
        final String desc;

        CaptureConfig(int source, String sourceName, int sampleRate,
                      int channelMask, int channelIndexMask, int channelCount) {
            this.source = source;
            this.sourceName = sourceName;
            this.sampleRate = sampleRate;
            this.channelMask = channelMask;
            this.channelIndexMask = channelIndexMask;
            this.channelCount = Math.max(1, channelCount);
            String maskTag = channelIndexMask != 0
                    ? ("idx0x" + Integer.toHexString(channelIndexMask))
                    : ("m0x" + Integer.toHexString(channelMask));
            this.desc = sourceName + "@" + (sampleRate / 1000) + "k/" + this.channelCount + "ch(" + maskTag + ")";
        }

        String key() {
            return source + ":" + sampleRate + ":" + channelMask + ":" + channelIndexMask;
        }

        String serialize() {
            return source + ":" + sampleRate + ":" + channelMask + ":" + channelIndexMask
                    + ":" + channelCount + ":" + sourceName;
        }

        static CaptureConfig deserialize(String raw) {
            if (raw == null || raw.isEmpty()) return null;
            String[] parts = raw.split(":", 6);
            if (parts.length < 6) return null;
            try {
                int src = Integer.parseInt(parts[0]);
                int sr = Integer.parseInt(parts[1]);
                int cm = Integer.parseInt(parts[2]);
                int cim = Integer.parseInt(parts[3]);
                int ch = Integer.parseInt(parts[4]);
                String name = parts[5];
                if (sr < 8_000 || sr > 96_000 || ch < 1 || ch > 8 || name.isEmpty()) return null;
                return new CaptureConfig(src, name, sr, cm, cim, ch);
            } catch (Throwable ignored) {
                return null;
            }
        }
    }

    private static CaptureConfig loadSavedConfig(Context ctx) {
        if (ctx == null) return null;
        try {
            SharedPreferences prefs = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
            return CaptureConfig.deserialize(prefs.getString(PREF_LAST_CONFIG, ""));
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static void saveWorkingConfig(Context ctx, CaptureConfig cfg) {
        if (ctx == null || cfg == null) return;
        try {
            SharedPreferences prefs = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
            prefs.edit().putString(PREF_LAST_CONFIG, cfg.serialize()).apply();
        } catch (Throwable ignored) {
        }
    }

    private static final class OpenedCapture {
        final AudioRecord record;
        final CaptureConfig config;

        OpenedCapture(AudioRecord record, CaptureConfig config) {
            this.record = record;
            this.config = config;
        }
    }

    private void logInputDevicesOnce(Context ctx, boolean force) {
        if (ctx == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return;
        if (!force && inputDevicesLogged) return;
        inputDevicesLogged = true;
        try {
            AudioManager am = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
            if (am == null) return;
            AudioDeviceInfo[] devs = am.getDevices(AudioManager.GET_DEVICES_INPUTS);
            if (devs == null || devs.length == 0) {
                DiagLog.event("cabin_rec_input_dev count=0");
                return;
            }
            for (AudioDeviceInfo d : devs) {
                DiagLog.event("cabin_rec_input_dev id=" + d.getId()
                        + " type=" + d.getType()
                        + " name=" + d.getProductName()
                        + " rates=" + Arrays.toString(d.getSampleRates())
                        + " ch=" + Arrays.toString(d.getChannelCounts())
                        + " masks=" + formatHexArray(d.getChannelMasks())
                        + " idxMasks=" + formatHexArray(d.getChannelIndexMasks()));
            }
        } catch (Throwable error) {
            Log.w(TAG, "logInputDevicesOnce failed: " + error.getClass().getSimpleName());
        }
    }

    private static String formatHexArray(int[] arr) {
        if (arr == null || arr.length == 0) return "[]";
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < arr.length; i++) {
            if (i > 0) sb.append(',');
            sb.append("0x").append(Integer.toHexString(arr[i]));
        }
        return sb.append(']').toString();
    }

    private List<CaptureConfig> buildCandidateConfigs(Context ctx) {
        List<CaptureConfig> list = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();

        CaptureConfig cached = lastWorkingConfig;
        if (cached == null && ctx != null) {
            cached = loadSavedConfig(ctx);
            if (cached != null) lastWorkingConfig = cached;
        }
        if (cached != null) {
            list.add(cached);
            seen.add(cached.key());
        }

        int[] sources = {
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                MediaRecorder.AudioSource.MIC,
                MediaRecorder.AudioSource.CAMCORDER,
                MediaRecorder.AudioSource.UNPROCESSED,
                MediaRecorder.AudioSource.DEFAULT
        };
        String[] sourceNames = {"VOICE_RECOGNITION", "MIC", "CAMCORDER", "UNPROCESSED", "DEFAULT"};
        int[][] standardFormats = {
                {16_000, AudioFormat.CHANNEL_IN_MONO, 1},
                {48_000, AudioFormat.CHANNEL_IN_STEREO, 2},
                {48_000, AudioFormat.CHANNEL_IN_MONO, 1},
                {16_000, AudioFormat.CHANNEL_IN_STEREO, 2},
                {44_100, AudioFormat.CHANNEL_IN_STEREO, 2},
                {44_100, AudioFormat.CHANNEL_IN_MONO, 1}
        };
        for (int i = 0; i < sources.length; i++) {
            for (int[] fmt : standardFormats) {
                addCandidate(list, seen, new CaptureConfig(sources[i], sourceNames[i], fmt[0], fmt[1], 0, fmt[2]));
            }
        }

        // Device-advertised fallback for automotive multi-mic arrays (e.g. 4-ch index mask 0x0f @ 48 kHz).
        if (ctx != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            try {
                AudioManager am = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
                AudioDeviceInfo[] devs = am != null ? am.getDevices(AudioManager.GET_DEVICES_INPUTS) : null;
                if (devs != null) {
                    for (AudioDeviceInfo d : devs) {
                        int[] rates = d.getSampleRates();
                        if (rates == null || rates.length == 0) rates = new int[]{48_000, 16_000};
                        int[] idxMasks = d.getChannelIndexMasks();
                        int[] chMasks = d.getChannelMasks();
                        for (int sIdx = 0; sIdx < 2; sIdx++) { // VOICE_RECOGNITION, MIC
                            for (int r : rates) {
                                if (r < 8_000 || r > 48_000) continue;
                                if (idxMasks != null) {
                                    for (int im : idxMasks) {
                                        int bits = Integer.bitCount(im);
                                        if (bits >= 1 && bits <= 8) {
                                            addCandidate(list, seen, new CaptureConfig(
                                                    sources[sIdx], sourceNames[sIdx], r, 0, im, bits));
                                        }
                                    }
                                }
                                if (chMasks != null) {
                                    for (int cm : chMasks) {
                                        int ch = cm == AudioFormat.CHANNEL_IN_MONO ? 1
                                                : (cm == AudioFormat.CHANNEL_IN_STEREO ? 2 : 0);
                                        if (ch > 0) {
                                            addCandidate(list, seen, new CaptureConfig(
                                                    sources[sIdx], sourceNames[sIdx], r, cm, 0, ch));
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        return list;
    }

    private static void addCandidate(List<CaptureConfig> list, Set<String> seen, CaptureConfig cfg) {
        if (seen.add(cfg.key())) list.add(cfg);
    }

    private OpenedCapture openAudioRecord(Context ctx) {
        List<CaptureConfig> candidates = buildCandidateConfigs(ctx);
        lastTriedConfigs = candidates.size();
        for (CaptureConfig cfg : candidates) {
            AudioRecord rec = null;
            try {
                int minBuf;
                if (cfg.channelIndexMask != 0) {
                    minBuf = (cfg.sampleRate / 10) * cfg.channelCount * 2;
                } else {
                    minBuf = AudioRecord.getMinBufferSize(cfg.sampleRate, cfg.channelMask, AudioFormat.ENCODING_PCM_16BIT);
                    if (minBuf <= 0) {
                        minBuf = (cfg.sampleRate / 10) * cfg.channelCount * 2;
                    }
                }
                int frameBytes = Math.max(FRAME_SAMPLES, cfg.sampleRate / 50) * cfg.channelCount * 2;
                int bufSize = Math.max(minBuf * 2, frameBytes * 8);
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    AudioFormat.Builder fmtBuilder = new AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(cfg.sampleRate);
                    if (cfg.channelIndexMask != 0) {
                        fmtBuilder.setChannelIndexMask(cfg.channelIndexMask);
                    } else {
                        fmtBuilder.setChannelMask(cfg.channelMask);
                    }
                    rec = new AudioRecord.Builder()
                            .setAudioSource(cfg.source)
                            .setAudioFormat(fmtBuilder.build())
                            .setBufferSizeInBytes(bufSize)
                            .build();
                } else if (cfg.channelIndexMask == 0) {
                    rec = new AudioRecord(cfg.source, cfg.sampleRate, cfg.channelMask,
                            AudioFormat.ENCODING_PCM_16BIT, bufSize);
                }
                if (rec != null && rec.getState() == AudioRecord.STATE_INITIALIZED) {
                    CaptureConfig prev = lastWorkingConfig;
                    lastWorkingConfig = cfg;
                    if (prev == null || !cfg.key().equals(prev.key())) {
                        saveWorkingConfig(ctx, cfg);
                    }
                    activeSourceName = cfg.desc;
                    return new OpenedCapture(rec, cfg);
                }
                if (rec != null) rec.release();
            } catch (Throwable error) {
                if (rec != null) try { rec.release(); } catch (Throwable ignored) {}
                Log.w(TAG, "openAudioRecord failed cfg=" + cfg.desc + " err=" + error.getClass().getSimpleName());
            }
        }
        return null;
    }

    private static long openFailBackoffMs(int streak) {
        if (streak <= 1) return 5_000L;
        if (streak == 2) return 15_000L;
        if (streak == 3) return 30_000L;
        return 60_000L;
    }

    private void captureLoop(int generation) {
        cleanStaleTempFiles();
        logInputDevicesOnce(appContext, false);
        int openFailStreak = 0;
        while (!stopRequested && generation == captureGeneration && isEnabled() && playbackActive) {
            if (yieldRequested) {
                setState(State.SUSPENDED_FOR_AI);
                long waitLeft = AI_YIELD_COOLDOWN_MS - (System.currentTimeMillis() - lastYieldEventMs);
                if (waitLeft > 0) {
                    sleepQuietly(Math.min(waitLeft, 1000L));
                    continue;
                }
                yieldRequested = false;
            }
            if (!hasRecordPermission(appContext)) {
                setState(State.WAITING_PERMISSION);
                break;
            }

            OpenedCapture opened = openAudioRecord(appContext);
            if (opened == null) {
                openFailStreak++;
                long backoff = openFailBackoffMs(openFailStreak);
                setState(State.INTERRUPTED);
                lastDiagError = "开麦失败(" + lastTriedConfigs + "组)";
                DiagLog.event("cabin_rec_open_failed tried=" + lastTriedConfigs
                        + " streak=" + openFailStreak + " backoffMs=" + backoff);
                sleepQuietly(backoff);
                continue;
            }
            openFailStreak = 0;

            AudioRecord record = opened.record;
            CaptureConfig cfg = opened.config;
            PcmResampler resampler = new PcmResampler(cfg.sampleRate, cfg.channelCount, SAMPLE_RATE);
            int rawFrameSamples = Math.max(FRAME_SAMPLES, cfg.sampleRate / 50) * cfg.channelCount;
            short[] rawBuf = new short[rawFrameSamples];
            short[] monoBuf = new short[resampler.maxOutputSamples(rawFrameSamples)];

            final int mySessionId = record.getAudioSessionId();
            final AtomicBoolean recordStopped = new AtomicBoolean(false);
            activeSessionId = mySessionId;
            activeRecord = record;
            activeRecordStopped = recordStopped;
            AacSliceWriter slice = null;
            try {
                record.startRecording();
                synchronized (this) {
                    if (stopRequested || generation != captureGeneration || !isEnabled() || !playbackActive) {
                        break;
                    }
                    noiseEstimator.reset();
                    AudioGainProcessor.clearCabinNoiseFloor();
                    setState(State.RUNNING);
                }
                lastDiagError = "";
                DiagLog.event("cabin_rec_started src=" + cfg.desc
                        + " sr=" + cfg.sampleRate + " ch=" + cfg.channelCount
                        + " session=" + activeSessionId);

                slice = createSliceWriter();
                long sliceStartMs = System.currentTimeMillis();
                long lastNoiseLogMs = sliceStartMs;

                while (!stopRequested && generation == captureGeneration && !yieldRequested && isEnabled() && playbackActive) {
                    int read = record.read(rawBuf, 0, rawBuf.length);
                    if (read == AudioRecord.ERROR_DEAD_OBJECT || read == AudioRecord.ERROR_INVALID_OPERATION) {
                        setState(State.INTERRUPTED);
                        DiagLog.event("cabin_rec_dead_object code=" + read);
                        break;
                    }
                    if (read <= 0) {
                        sleepQuietly(20L);
                        continue;
                    }

                    int monoCount = resampler.process(rawBuf, read, monoBuf);
                    if (monoCount <= 0) continue;

                    float playDb = AudioGainProcessor.latestOutputRmsDb();
                    // read() may finish after stop or a new session. Don't re-stamp a cached
                    // percentile when playback or mic silence prevents a fresh measurement.
                    boolean silenced;
                    synchronized (this) {
                        if (stopRequested || generation != captureGeneration || yieldRequested) break;
                        noiseEstimator.processFrame(monoBuf, monoCount, playDb);
                        float curFloor = noiseEstimator.freshNoiseFloorDb();
                        if (!Float.isNaN(curFloor)) {
                            lastKnownNoiseFloorDb = curFloor;
                            AudioGainProcessor.updateCabinNoiseFloorDb(curFloor);
                        }
                        silenced = noiseEstimator.consecutiveZeroFrames() == 100;
                        if (silenced) {
                            silencedEvents.incrementAndGet();
                            AudioGainProcessor.clearCabinNoiseFloor();
                            setState(State.SILENCED);
                        } else if (state == State.SILENCED && noiseEstimator.consecutiveZeroFrames() == 0) {
                            setState(State.RUNNING);
                        }
                    }
                    if (silenced) DiagLog.event("cabin_rec_silenced_zeros");

                    if (slice != null) {
                        slice.writePcm(monoBuf, monoCount);
                    }

                    long now = System.currentTimeMillis();
                    if (now - lastNoiseLogMs >= 15_000L) {
                        lastNoiseLogMs = now;
                        DiagLog.event(String.format(Locale.US,
                                "cabin_noise floor=%s mic=%.1f band=%.1f play=%.1f",
                                Float.isNaN(noiseEstimator.noiseFloorDb()) ? "-"
                                        : String.format(Locale.US, "%.1f", noiseEstimator.noiseFloorDb()),
                                noiseEstimator.lastMicRmsDb(),
                                noiseEstimator.lastBandRmsDb(),
                                playDb));
                    }

                    if (now - sliceStartMs >= SLICE_DURATION_MS) {
                        final AacSliceWriter completed = slice;
                        final long completedDur = now - sliceStartMs;
                        slice = createSliceWriter();
                        sliceStartMs = now;
                        finishAndQueueUploadAsync(completed, completedDur);
                    }
                }

                if (slice != null) {
                    final AacSliceWriter completed = slice;
                    final long dur = System.currentTimeMillis() - sliceStartMs;
                    slice = null;
                    finishAndQueueUploadAsync(completed, dur);
                }
            } catch (Throwable error) {
                setState(State.INTERRUPTED);
                lastDiagError = "录错:" + error.getClass().getSimpleName();
                DiagLog.event("cabin_rec_error type=" + error.getClass().getSimpleName());
                Log.w(TAG, "captureLoop error: " + error.getClass().getSimpleName());
                sleepQuietly(3_000L);
            } finally {
                if (slice != null) {
                    try {
                        slice.abort();
                    } catch (Throwable ignored) {
                    } finally {
                        clearActiveSlice(slice.outputFile);
                    }
                }
                synchronized (this) {
                    if (generation == captureGeneration) AudioGainProcessor.clearCabinNoiseFloor();
                    if (activeSessionId == mySessionId) activeSessionId = -1;
                }
                if (activeRecord == record) {
                    activeRecord = null;
                    activeRecordStopped = null;
                }
                if (recordStopped.compareAndSet(false, true)) {
                    try {
                        if (record.getRecordingState() == AudioRecord.RECORDSTATE_RECORDING) {
                            record.stop();
                        }
                    } catch (Throwable ignored) {
                    }
                }
                try {
                    record.release();
                } catch (Throwable ignored) {
                }
            }
            if (!stopRequested && yieldRequested) {
                setState(State.SUSPENDED_FOR_AI);
            }
        }
        if (generation == captureGeneration && (stopRequested || !isEnabled() || !playbackActive)) {
            setState(State.IDLE);
        }
    }

    private File audioDir() {
        File dir = new File(new File(appContext.getFilesDir(), "diaglog"), "audio");
        if (!dir.exists()) //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
        return dir;
    }

    private AacSliceWriter createSliceWriter() {
        File output = null;
        try {
            pruneLocalCache();
            output = new File(audioDir(), "clip-" + System.currentTimeMillis() + ".m4a");
            markActiveSlice(output);
            AacSliceWriter writer = new AacSliceWriter(output, SAMPLE_RATE, BIT_RATE);
            if (!encoderLogged) {
                encoderLogged = true;
                DiagLog.event("cabin_rec_encoder name=" + writer.codecName);
            }
            return writer;
        } catch (Throwable error) {
            clearActiveSlice(output);
            lastDiagError = "编码失败:" + error.getClass().getSimpleName();
            Log.w(TAG, "createSliceWriter failed: " + error.getClass().getSimpleName());
            return null;
        }
    }
    private void markActiveSlice(File file) {
        if (file != null) activeSliceFiles.add(file);
    }

    private void clearActiveSlice(File file) {
        if (file != null) activeSliceFiles.remove(file);
    }

    private boolean isActiveSlice(File file) {
        return file != null && activeSliceFiles.contains(file);
    }

    /** 切出已完成的分片后，在专用 finalizer 线程立即收尾释放 MediaCodec/Muxer 并写 sidecar，再投递到 uploader 线程上传。 */
    private void finishAndQueueUploadAsync(final AacSliceWriter slice, final long durationMs) {
        if (slice == null) return;
        final long finishedAtMs = System.currentTimeMillis();
        final String audioMode = CarEnhance.audioProcessingMode().label;
        final int appGainPct = Math.round(CarEnhance.appGain() * 100);
        final float noiseFloor = noiseEstimator.noiseFloorDb();
        final String micSource = activeSourceName;
        final int silenced = silencedEvents.get();
        final int yields = yieldEvents.get();
        finalizer.execute(() -> finalizeSliceAndQueueUpload(
                slice, durationMs, finishedAtMs, audioMode, appGainPct, noiseFloor, micSource, silenced, yields));
    }

    private void finalizeSliceAndQueueUpload(AacSliceWriter slice, long durationMs, long finishedAtMs,
                                             String audioMode, int appGainPct, float noiseFloor,
                                             String micSource, int silenced, int yields) {
        if (slice == null) return;
        File file = null;
        ClipMeta queuedMeta = null;
        try {
            file = slice.finish();
            if (file == null || !file.isFile()) {
                return;
            }
            if (durationMs < MIN_UPLOAD_DURATION_MS || file.length() <= 1024 || file.length() > MAX_UPLOAD_BYTES) {
                //noinspection ResultOfMethodCallIgnored
                file.delete();
                return;
            }
            String today = new SimpleDateFormat("yyyy-MM-dd", Locale.US).format(new Date(finishedAtMs));
            if (DiagLog.uploadEnabled() && !hasDailyUploadQuota(new SimpleDateFormat("yyyy-MM-dd", Locale.US).format(new Date()))) {
                //noinspection ResultOfMethodCallIgnored
                file.delete();
                return;
            }

            final ClipMeta meta = new ClipMeta(
                    file,
                    today,
                    finishedAtMs,
                    durationMs,
                    audioMode,
                    appGainPct,
                    Float.NaN,
                    Float.NaN,
                    "RETIRED",
                    noiseFloor,
                    micSource,
                    silenced,
                    yields,
                    "");

            boolean sidecarSaved = saveSidecarMeta(meta);
            if (!sidecarSaved) {
                lastUploadSummary = "待传信息保存失败";
                DiagLog.event("cabin_audio_sidecar_failed");
            }
            queuedMeta = meta;
        } finally {
            clearActiveSlice(file != null ? file : slice.outputFile);
        }
        if (queuedMeta != null && DiagLog.uploadEnabled()) {
            final ClipMeta metaToUpload = queuedMeta;
            uploader.execute(() -> uploadClip(metaToUpload));
        }
    }

    private boolean uploadClip(ClipMeta meta) {
        if (meta == null || meta.file == null || !meta.file.isFile()) return true;
        String uploadDay = new SimpleDateFormat("yyyy-MM-dd", Locale.US).format(new Date());
        if (!isEnabled() || !DiagLog.uploadEnabled() || !hasDailyUploadQuota(uploadDay)) return false;
        try {
            byte[] bytes = readFileBytes(meta.file);
            if (bytes.length == 0 || bytes.length > MAX_UPLOAD_BYTES) {
                deleteClipAndSidecar(meta.file);
                return true;
            }
            String device = DiagLog.currentDeviceId();
            String objectKey = "logs/tvboxos-car-2880/audio/" + device + "-" + meta.timestampMs + ".m4a";
            boolean ok = DiagLog.putDiagObject(objectKey, bytes, "audio/mp4");
            if (!ok) {
                lastUploadSummary = "上传失败（待重试）";
                DiagLog.event("cabin_audio_upload_failed bytes=" + bytes.length);
                return false;
            }

            JSONObject record = new JSONObject();
            record.put("schema", "tvbox-cabin-audio-v1");
            record.put("device", device);
            record.put("appVersion", DiagLog.currentAppVersion());
            record.put("publishedAt", meta.timestampMs);
            record.put("date", meta.date);
            record.put("durationMs", meta.durationMs);
            record.put("bytes", bytes.length);
            record.put("audioUrl", DiagLog.r2BaseUrl() + objectKey);
            record.put("audioMode", meta.audioMode);
            record.put("appGainPct", meta.appGainPct);
            record.put("speedState", meta.speedState);
            if (!Float.isNaN(meta.speedRaw)) record.put("speedRaw", Math.round(meta.speedRaw * 100.0) / 100.0);
            if (!Float.isNaN(meta.speedDisplayRaw)) record.put("speedDisplayRaw", Math.round(meta.speedDisplayRaw * 100.0) / 100.0);
            if (!Float.isNaN(meta.noiseFloorDb)) record.put("cabinNoiseFloorDb", Math.round(meta.noiseFloorDb * 10.0) / 10.0);
            record.put("micSource", meta.micSource);
            record.put("silencedEvents", meta.silencedCount);
            record.put("yieldEvents", meta.yieldCount);
            byte[] recordBytes = record.toString().getBytes(UTF8);
            boolean latestOk = true;
            boolean shouldUpdateLatest = meta.timestampMs >= latestPublishedAtMs;
            if (shouldUpdateLatest) {
                String existingLatest = DiagLog.getDiagObjectText("logs/tvboxos-car-2880/audio_latest.json");
                if (existingLatest != null && !existingLatest.isEmpty()) {
                    try {
                        long existingTs = new JSONObject(existingLatest).optLong("publishedAt", 0L);
                        if (existingTs > meta.timestampMs) {
                            shouldUpdateLatest = false;
                            if (existingTs > latestPublishedAtMs) latestPublishedAtMs = existingTs;
                        }
                    } catch (Throwable ignored) {
                    }
                }
            }
            if (shouldUpdateLatest) {
                latestOk = DiagLog.putDiagObject("logs/tvboxos-car-2880/audio_latest.json",
                        recordBytes, "application/json; charset=utf-8");
                if (latestOk && meta.timestampMs > latestPublishedAtMs) {
                    latestPublishedAtMs = meta.timestampMs;
                }
            }
            boolean dateOk = mergeAudioDateIndex("logs/tvboxos-car-2880/audio_dates/" + meta.date + ".json", record);
            if (!latestOk || !dateOk) {
                lastUploadSummary = "索引待重试";
                DiagLog.event("cabin_audio_index_pending latest=" + latestOk + " date=" + dateOk);
                return false;
            }

            recordDailyUpload(uploadDay);
            lastUploadSummary = new SimpleDateFormat("HH:mm:ss", Locale.US).format(new Date(meta.timestampMs))
                    + " (" + (bytes.length / 1024) + "KB)";
            DiagLog.event("cabin_audio_uploaded key=" + objectKey + " bytes=" + bytes.length);
            deleteClipAndSidecar(meta.file);
            return true;
        } catch (Throwable error) {
            lastUploadSummary = "异常 " + error.getClass().getSimpleName();
            Log.w(TAG, "uploadClip failed: " + error.getClass().getSimpleName());
            return false;
        }
    }

    private static File sidecarFor(File m4aFile) {
        return new File(m4aFile.getParentFile(), m4aFile.getName() + ".json");
    }

    private static void deleteClipAndSidecar(File m4aFile) {
        if (m4aFile == null) return;
        //noinspection ResultOfMethodCallIgnored
        m4aFile.delete();
        //noinspection ResultOfMethodCallIgnored
        sidecarFor(m4aFile).delete();
    }

    private static boolean saveSidecarMeta(ClipMeta meta) {
        try {
            JSONObject obj = new JSONObject();
            obj.put("date", meta.date);
            obj.put("timestampMs", meta.timestampMs);
            obj.put("durationMs", meta.durationMs);
            obj.put("audioMode", meta.audioMode);
            obj.put("appGainPct", meta.appGainPct);
            obj.put("speedState", meta.speedState);
            if (!Float.isNaN(meta.speedRaw)) obj.put("speedRaw", meta.speedRaw);
            if (!Float.isNaN(meta.speedDisplayRaw)) obj.put("speedDisplayRaw", meta.speedDisplayRaw);
            if (!Float.isNaN(meta.noiseFloorDb)) obj.put("noiseFloorDb", meta.noiseFloorDb);
            obj.put("micSource", meta.micSource);
            obj.put("silencedCount", meta.silencedCount);
            obj.put("yieldCount", meta.yieldCount);
            try (FileOutputStream out = new FileOutputStream(sidecarFor(meta.file), false)) {
                out.write(obj.toString().getBytes(UTF8));
                out.flush();
                out.getFD().sync();
            }
            return true;
        } catch (Throwable error) {
            Log.w(TAG, "saveSidecarMeta failed: " + error.getClass().getSimpleName());
            return false;
        }
    }

    private static ClipMeta loadSidecarMeta(File sidecarFile) {
        try {
            String name = sidecarFile.getName();
            if (!name.endsWith(".m4a.json")) return null;
            File m4a = new File(sidecarFile.getParentFile(), name.substring(0, name.length() - 5));
            JSONObject obj = new JSONObject(new String(readFileBytes(sidecarFile), UTF8));
            float speedRaw = obj.has("speedRaw") ? (float) obj.optDouble("speedRaw", Double.NaN) : Float.NaN;
            float speedDisp = obj.has("speedDisplayRaw") ? (float) obj.optDouble("speedDisplayRaw", Double.NaN) : Float.NaN;
            float noiseDb = obj.has("noiseFloorDb") ? (float) obj.optDouble("noiseFloorDb", Double.NaN) : Float.NaN;
            return new ClipMeta(
                    m4a,
                    obj.optString("date", new SimpleDateFormat("yyyy-MM-dd", Locale.US).format(new Date())),
                    obj.optLong("timestampMs", m4a.lastModified()),
                    obj.optLong("durationMs", 60_000L),
                    obj.optString("audioMode", ""),
                    obj.optInt("appGainPct", 100),
                    speedRaw,
                    speedDisp,
                    obj.optString("speedState", "INIT"),
                    noiseDb,
                    obj.optString("micSource", "-"),
                    obj.optInt("silencedCount", 0),
                    obj.optInt("yieldCount", 0),
                    obj.optString("title", ""));
        } catch (Throwable error) {
            return null;
        }
    }

    private boolean mergeAudioDateIndex(String dateKey, JSONObject record) {
        try {
            String existing = DiagLog.getDiagObjectText(dateKey);
            if (existing == null) return false;
            JSONArray items;
            if (existing.isEmpty()) {
                items = new JSONArray();
            } else {
                JSONObject old = new JSONObject(existing);
                items = old.optJSONArray("records");
                if (items == null) items = new JSONArray();
            }
            String audioUrl = record.optString("audioUrl", "");
            for (int i = items.length() - 1; i >= 0; i--) {
                JSONObject item = items.optJSONObject(i);
                if (item != null && audioUrl.equals(item.optString("audioUrl", ""))) items.remove(i);
            }
            items.put(record);
            JSONObject index = new JSONObject();
            index.put("schema", "tvbox-cabin-audio-date-v1");
            index.put("date", record.optString("date", ""));
            index.put("updatedAt", System.currentTimeMillis());
            index.put("count", items.length());
            index.put("records", items);
            return DiagLog.putDiagObject(dateKey, index.toString().getBytes(UTF8), "application/json; charset=utf-8");
        } catch (Throwable error) {
            Log.w(TAG, "mergeAudioDateIndex failed: " + error.getClass().getSimpleName());
            return false;
        }
    }

    private void pruneLocalCache() {
        File[] files = audioDir().listFiles();
        if (files == null || files.length == 0) return;
        Arrays.sort(files, Comparator.comparingLong(File::lastModified));
        long total = 0;
        for (File f : files) total += f.length();
        for (File f : files) {
            if (total <= MAX_LOCAL_CACHE_BYTES) break;
            if (!f.getName().endsWith(".m4a") || isActiveSlice(f)) continue;
            long len = f.length();
            File sidecar = sidecarFor(f);
            long sideLen = sidecar.isFile() ? sidecar.length() : 0L;
            if (f.delete()) {
                total -= len;
                if (sidecar.isFile() && sidecar.delete()) total -= sideLen;
            }
        }
    }

    private static byte[] readFileBytes(File file) throws Exception {
        try (FileInputStream in = new FileInputStream(file);
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            return out.toByteArray();
        }
    }

    /** 独立 5 秒自测：不依赖播放，直接验证开麦、PCM 电平、50–250 Hz 底噪与 AAC 编码是否正常。 */
    public void runSelfTest(Context context, SelfTestCallback callback) {
        final Context ctx = context != null ? context.getApplicationContext() : appContext;
        if (ctx == null) {
            if (callback != null) callback.onResult("上下文为空");
            return;
        }
        appContext = ctx;
        synchronized (this) {
            if (selfTestRunning || (captureThread != null && captureThread.isAlive()) || state != State.IDLE) {
                if (callback != null) callback.onResult("当前正在录制或自测中，请暂停播放后再自测");
                return;
            }
        }
        if (!hasRecordPermission(ctx)) {
            lastDiagError = "缺麦克风权限";
            if (callback != null) callback.onResult("自测失败：未授予 RECORD_AUDIO 权限");
            return;
        }
        uploader.execute(() -> {
            synchronized (this) {
                if (selfTestRunning || (captureThread != null && captureThread.isAlive()) || state != State.IDLE) {
                    if (callback != null) callback.onResult("当前正在录制，已取消本次自测");
                    return;
                }
                selfTestRunning = true;
            }
            try {
            logInputDevicesOnce(ctx, true);
            OpenedCapture opened = openAudioRecord(ctx);
            if (opened == null) {
                lastDiagError = "开麦失败(" + lastTriedConfigs + "组)";
                DiagLog.event("cabin_rec_selftest_failed tried=" + lastTriedConfigs);
                if (callback != null) {
                    callback.onResult("自测失败：已探测 " + lastTriedConfigs + " 组参数均无法打开麦克风（已记录输入设备能力到云端日志）");
                }
                return;
            }
            AudioRecord rec = opened.record;
            CaptureConfig cfg = opened.config;
            PcmResampler resampler = new PcmResampler(cfg.sampleRate, cfg.channelCount, SAMPLE_RATE);
            int rawFrameSamples = Math.max(FRAME_SAMPLES, cfg.sampleRate / 50) * cfg.channelCount;
            short[] rawBuf = new short[rawFrameSamples];
            short[] monoBuf = new short[resampler.maxOutputSamples(rawFrameSamples)];
            CabinNoiseEstimator testEst = new CabinNoiseEstimator(SAMPLE_RATE, AudioGainProcessor.CABIN_NOISE_STALE_MS);
            AacSliceWriter writer = null;
            File testFile = null;
            int nonZero = 0, totalReads = 0;
            float maxPeakDb = -96f;
            String codecErr = "";
            try {
                testFile = new File(audioDir(), "selftest-" + System.currentTimeMillis() + ".m4a");
                try {
                    writer = new AacSliceWriter(testFile, SAMPLE_RATE, BIT_RATE);
                } catch (Throwable ce) {
                    codecErr = ce.getClass().getSimpleName();
                }
                rec.startRecording();
                long endMs = System.currentTimeMillis() + 5_000L;
                while (System.currentTimeMillis() < endMs) {
                    int n = rec.read(rawBuf, 0, rawBuf.length);
                    if (n <= 0) {
                        sleepQuietly(20L);
                        continue;
                    }
                    int monoCount = resampler.process(rawBuf, n, monoBuf);
                    if (monoCount <= 0) continue;
                    totalReads++;
                    boolean allZero = testEst.processFrame(monoBuf, monoCount, -96f);
                    if (!allZero) nonZero++;
                    if (testEst.lastMicRmsDb() > maxPeakDb) maxPeakDb = testEst.lastMicRmsDb();
                    if (writer != null) writer.writePcm(monoBuf, monoCount);
                }
                long aacBytes = 0;
                if (writer != null) {
                    File out = writer.finish();
                    if (out != null && out.isFile()) {
                        aacBytes = out.length();
                        //noinspection ResultOfMethodCallIgnored
                        out.delete();
                    }
                    writer = null;
                }
                float nf = testEst.noiseFloorDb();
                if (!Float.isNaN(nf)) lastKnownNoiseFloorDb = nf;
                String msg = String.format(Locale.US,
                        "自测完成(%s)：读%d帧(有效%d) · 峰值%.1fdB · 底噪%s · AAC %s",
                        activeSourceName, totalReads, nonZero, maxPeakDb,
                        Float.isNaN(nf) ? "-" : String.format(Locale.US, "%.1fdB", nf),
                        codecErr.isEmpty() ? (aacBytes / 1024 + "KB") : ("失败:" + codecErr));
                lastDiagError = (nonZero == 0) ? "麦克风全零静音" : (codecErr.isEmpty() ? "" : ("编码失败:" + codecErr));
                DiagLog.event("cabin_rec_selftest " + msg);
                if (callback != null) callback.onResult(msg);
            } catch (Throwable err) {
                lastDiagError = "自测异常:" + err.getClass().getSimpleName();
                if (callback != null) callback.onResult("自测异常：" + err.getClass().getSimpleName() + " " + err.getMessage());
            } finally {
                if (writer != null) writer.abort();
                if (testFile != null && testFile.isFile()) //noinspection ResultOfMethodCallIgnored
                    testFile.delete();
                try {
                    if (rec.getRecordingState() == AudioRecord.RECORDSTATE_RECORDING) rec.stop();
                } catch (Throwable ignored) {}
                try { rec.release(); } catch (Throwable ignored) {}
            }
            } finally {
                synchronized (this) {
                    selfTestRunning = false;
                }
                if (playbackActive && isEnabled()) {
                    syncState(ctx);
                }
            }
        });
    }

    private static void sleepQuietly(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException ignored) { }
    }

    private static final class ClipMeta {
        final File file;
        final String date;
        final long timestampMs;
        final long durationMs;
        final String audioMode;
        final int appGainPct;
        final float speedRaw;
        final float speedDisplayRaw;
        final String speedState;
        final float noiseFloorDb;
        final String micSource;
        final int silencedCount;
        final int yieldCount;
        final String title;

        ClipMeta(File file, String date, long timestampMs, long durationMs, String audioMode,
                 int appGainPct, float speedRaw, float speedDisplayRaw, String speedState,
                 float noiseFloorDb, String micSource, int silencedCount, int yieldCount, String title) {
            this.file = file;
            this.date = date;
            this.timestampMs = timestampMs;
            this.durationMs = durationMs;
            this.audioMode = audioMode;
            this.appGainPct = appGainPct;
            this.speedRaw = speedRaw;
            this.speedDisplayRaw = speedDisplayRaw;
            this.speedState = speedState;
            this.noiseFloorDb = noiseFloorDb;
            this.micSource = micSource;
            this.silencedCount = silencedCount;
            this.yieldCount = yieldCount;
            this.title = title;
        }
    }

    /** Lightweight hardware AAC-LC -> MP4 (.m4a) writer using platform MediaCodec + MediaMuxer. */
    private static final class AacSliceWriter {
        private static final int MAX_WRITE_DEQUEUE_RETRIES = 15;
        private static final int MAX_FINISH_DEQUEUE_RETRIES = 5;
        private final File outputFile;
        private final File tempFile;
        private final int sampleRate;
        final String codecName;
        private final MediaCodec codec;
        private final MediaMuxer muxer;
        private final MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        private int trackIndex = -1;
        private boolean muxerStarted;
        private boolean muxerReleased;
        private boolean codecReleased;
        private boolean wroteSamples;
        private long totalSamples;

        private static MediaCodec tryCreateConfigured(String name, MediaFormat format) {
            MediaCodec candidate = null;
            try {
                candidate = MediaCodec.createByCodecName(name);
                candidate.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
                candidate.start();
                return candidate;
            } catch (Throwable ignored) {
                if (candidate != null) {
                    try { candidate.release(); } catch (Throwable ignoredRelease) {}
                }
                return null;
            }
        }

        private static MediaCodec createPreferredAacEncoder(MediaFormat format) throws Exception {
            String[] preferred = {"c2.android.aac.encoder", "OMX.google.aac.encoder"};
            for (String name : preferred) {
                MediaCodec codec = tryCreateConfigured(name, format);
                if (codec != null) return codec;
            }
            try {
                MediaCodecInfo[] infos = new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos();
                for (MediaCodecInfo ci : infos) {
                    if (!ci.isEncoder()) continue;
                    boolean supportsAac = false;
                    for (String type : ci.getSupportedTypes()) {
                        if (MediaFormat.MIMETYPE_AUDIO_AAC.equalsIgnoreCase(type)) {
                            supportsAac = true;
                            break;
                        }
                    }
                    if (!supportsAac) continue;
                    boolean sw = (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && ci.isSoftwareOnly())
                            || ci.getName().startsWith("c2.android.")
                            || ci.getName().startsWith("OMX.google.");
                    if (sw) {
                        MediaCodec codec = tryCreateConfigured(ci.getName(), format);
                        if (codec != null) return codec;
                    }
                }
            } catch (Throwable ignored) {
            }
            MediaCodec fallback = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC);
            try {
                fallback.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
                fallback.start();
                return fallback;
            } catch (Throwable error) {
                try { fallback.release(); } catch (Throwable ignored) {}
                if (error instanceof Exception) throw (Exception) error;
                throw new RuntimeException(error);
            }
        }

        AacSliceWriter(File outputFile, int sampleRate, int bitRate) throws Exception {
            this.outputFile = outputFile;
            this.tempFile = new File(outputFile.getParentFile(), outputFile.getName() + ".tmp");
            this.sampleRate = sampleRate;
            MediaFormat format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, 1);
            format.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC);
            format.setInteger(MediaFormat.KEY_BIT_RATE, bitRate);
            format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 8192);
            MediaCodec createdCodec = createPreferredAacEncoder(format);
            MediaMuxer createdMuxer;
            try {
                createdMuxer = new MediaMuxer(tempFile.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            } catch (Throwable error) {
                try { createdCodec.stop(); } catch (Throwable ignored) {}
                try { createdCodec.release(); } catch (Throwable ignored) {}
                //noinspection ResultOfMethodCallIgnored
                tempFile.delete();
                if (error instanceof Exception) throw (Exception) error;
                throw new RuntimeException(error);
            }
            this.codec = createdCodec;
            this.codecName = createdCodec.getName();
            this.muxer = createdMuxer;
        }

        void writePcm(short[] pcm, int length) {
            int offset = 0;
            int retries = 0;
            while (offset < length) {
                if (Thread.currentThread().isInterrupted()) {
                    throw new IllegalStateException("encoder input stalled");
                }
                int inIdx = codec.dequeueInputBuffer(10_000L);
                if (inIdx < 0) {
                    drainEncoder(false);
                    if (++retries >= MAX_WRITE_DEQUEUE_RETRIES) {
                        throw new IllegalStateException("encoder input stalled");
                    }
                    continue;
                }
                retries = 0;
                ByteBuffer inBuf = codec.getInputBuffer(inIdx);
                if (inBuf == null) break;
                inBuf.clear();
                int maxShorts = inBuf.remaining() / 2;
                int chunk = Math.min(length - offset, maxShorts);
                for (int i = 0; i < chunk; i++) {
                    short s = pcm[offset + i];
                    inBuf.put((byte) (s & 0xff));
                    inBuf.put((byte) ((s >>> 8) & 0xff));
                }
                long ptsUs = (totalSamples * 1_000_000L) / sampleRate;
                codec.queueInputBuffer(inIdx, 0, chunk * 2, ptsUs, 0);
                totalSamples += chunk;
                offset += chunk;
                drainEncoder(false);
            }
        }

        File finish() {
            boolean eosQueued = false;
            try {
                for (int attempt = 0; attempt < MAX_FINISH_DEQUEUE_RETRIES; attempt++) {
                    int inIdx = codec.dequeueInputBuffer(10_000L);
                    if (inIdx >= 0) {
                        long ptsUs = (totalSamples * 1_000_000L) / sampleRate;
                        codec.queueInputBuffer(inIdx, 0, 0, ptsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                        eosQueued = true;
                        break;
                    }
                    drainEncoder(false);
                }
                if (eosQueued) {
                    drainEncoder(true);
                }
            } catch (Throwable ignored) {
            } finally {
                releaseQuietly();
            }
            if (wroteSamples && tempFile.isFile() && tempFile.length() > 0) {
                if (tempFile.renameTo(outputFile)) {
                    return outputFile;
                }
                //noinspection ResultOfMethodCallIgnored
                tempFile.delete();
            } else {
                //noinspection ResultOfMethodCallIgnored
                tempFile.delete();
            }
            if (outputFile.isFile() && outputFile.length() == 0) {
                //noinspection ResultOfMethodCallIgnored
                outputFile.delete();
            }
            return null;
        }

        void abort() {
            releaseQuietly();
            //noinspection ResultOfMethodCallIgnored
            tempFile.delete();
            //noinspection ResultOfMethodCallIgnored
            outputFile.delete();
        }

        private void drainEncoder(boolean eos) {
            int spins = 0;
            while (spins++ < 64) {
                int outIdx = codec.dequeueOutputBuffer(info, eos ? 10_000L : 0L);
                if (outIdx == MediaCodec.INFO_TRY_AGAIN_LATER) {
                    if (!eos) break;
                } else if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    if (!muxerStarted && !muxerReleased) {
                        trackIndex = muxer.addTrack(codec.getOutputFormat());
                        muxer.start();
                        muxerStarted = true;
                    }
                } else if (outIdx >= 0) {
                    ByteBuffer outBuf = codec.getOutputBuffer(outIdx);
                    if (outBuf != null && (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0
                            && info.size > 0 && muxerStarted && !muxerReleased) {
                        outBuf.position(info.offset);
                        outBuf.limit(info.offset + info.size);
                        muxer.writeSampleData(trackIndex, outBuf, info);
                        wroteSamples = true;
                    }
                    codec.releaseOutputBuffer(outIdx, false);
                    if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break;
                }
            }
        }

        private void releaseQuietly() {
            if (!codecReleased) {
                codecReleased = true;
                try { codec.stop(); } catch (Throwable ignored) {}
                try { codec.release(); } catch (Throwable ignored) {}
            }
            if (!muxerReleased) {
                muxerReleased = true;
                if (muxerStarted) {
                    muxerStarted = false;
                    if (wroteSamples) {
                        try { muxer.stop(); } catch (Throwable ignored) {}
                    }
                }
                try { muxer.release(); } catch (Throwable ignored) {}
            }
        }
    }
}
