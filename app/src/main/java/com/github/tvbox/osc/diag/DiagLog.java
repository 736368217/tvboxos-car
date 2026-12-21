package com.github.tvbox.osc.diag;

import android.annotation.SuppressLint;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.Build;
import android.util.Log;

import org.json.JSONObject;
import org.json.JSONArray;

import java.io.BufferedOutputStream;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.ByteArrayInputStream;
import java.io.InputStreamReader;

import java.io.IOException;
import android.os.Environment;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.Socket;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import okhttp3.Dns;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import java.nio.charset.Charset;
import java.security.MessageDigest;
import java.text.SimpleDateFormat;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Date;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.GZIPOutputStream;
import java.util.zip.GZIPInputStream;

/** Bounded local logs + automatic owner diagnostics upload (Aliyun primary, R2 fallback). */
public final class DiagLog {

    public static final String TAG = "DiagLog";

    /** 主通道：阿里云直连（国内蜂窝不触发 TLS RST，纯 HTTP/1.1 明文，manifest 已放行明文）。 */
    private static final String ALIYUN_BASE = "http://47.98.97.102/";
    /** 备用通道：原 R2 发布域名；主通道不可达时回落。 */
    private static final String R2_BASE = "https://dl.736.de5.net/";
    /** 进程内实际可用的基址：谁成功就粘住谁，公开索引里的链接随之同源。 */
    private static volatile String activeBase = ALIYUN_BASE;
    /** 回落到备用通道后，最多每 5 分钟重试一次主通道，避免长期粘在备用链上。 */
    private static final long PRIMARY_RETRY_MS = 5L * 60L * 1000L;
    private static volatile long primaryRetryAfterMs;
    /** 只写令牌：构建期由本地 gitignored 的 car/ci/upload-token.txt 注入，源码/仓库不含明文。 */
    private static final String BUILD_UPLOAD_TOKEN = com.github.tvbox.osc.BuildConfig.UPLOAD_TOKEN == null
            ? "" : com.github.tvbox.osc.BuildConfig.UPLOAD_TOKEN.trim();
    private static volatile String uploadToken = BUILD_UPLOAD_TOKEN;

    private static boolean isAllowedBase(String base) {
        return ALIYUN_BASE.equals(base) || R2_BASE.equals(base);
    }

    private static String[] preferredBases() {
        long now = System.currentTimeMillis();
        if (ALIYUN_BASE.equals(activeBase) || now >= primaryRetryAfterMs) {
            if (!ALIYUN_BASE.equals(activeBase)) primaryRetryAfterMs = now + PRIMARY_RETRY_MS;
            return new String[]{ALIYUN_BASE, R2_BASE};
        }
        return new String[]{R2_BASE, ALIYUN_BASE};
    }

    private static void onBaseSucceeded(String base) {
        if (!base.equals(activeBase)) {
            Log.w(TAG, "channel switched to " + base);
            writeMarker("diag channel=" + base);
        }
        activeBase = base;
        if (!ALIYUN_BASE.equals(base)) {
            primaryRetryAfterMs = System.currentTimeMillis() + PRIMARY_RETRY_MS;
        }
    }

    public static boolean uploadEnabled() { return uploadToken != null && !uploadToken.isEmpty(); }

    public static void configureUpload(String token, java.util.function.Consumer<Boolean> callback) {
        if (app == null) { callback.accept(false); return; }
        String trimmed = token == null ? "" : token.trim();
        SCHED.execute(() -> {
            boolean ok = UploadCredential.write(app, trimmed);
            if (ok) uploadToken = trimmed.isEmpty() ? BUILD_UPLOAD_TOKEN : trimmed;
            callback.accept(ok);
        });
    }

    private static final String PRODUCT = "tvbox";
    private static final String CLIENT_VERSION = "diag-public-r123";
    private static final String LATEST_OBJECT = "logs/tvboxos-car-2880/latest.json";

    private static final long PART_BYTES = 256L * 1024L;
    private static final int MAX_PARTS = 8;
    /** 单批原始日志上限；gzip 后远小于服务端 512 KiB 硬限。 */
    private static final int MAX_RAW_LOG_BYTES = 400 * 1024;
    private static final long UPLOAD_INTERVAL_MS = 30_000L;
    private static final long START_DELAY_MS = 5_000L;
    private static final long RETRY_INTERVAL_MS = 15_000L;
    private static final long[] RETRY_BACKOFF_MS = {15_000L, 30_000L, 60_000L, 120_000L, 300_000L};
    private static final long TICK_INTERVAL_MS = 15_000L;
    private static final long FLUSH_DEBOUNCE_MS = 5_000L;

    private static final java.util.concurrent.ExecutorService PUMP =
            Executors.newSingleThreadExecutor(runnable -> {
                Thread thread = new Thread(runnable, "diag-log-pump");
                thread.setDaemon(true);
                return thread;
            });
    /** 独立标记写盘线程：避免与常驻读 logcat 的 PUMP 死锁导致 pendingMarkers 泄漏。 */
    private static final java.util.concurrent.ExecutorService MARKER_WRITER =
            Executors.newSingleThreadExecutor(runnable -> {
                Thread thread = new Thread(runnable, "diag-log-writer");
                thread.setDaemon(true);
                return thread;
            });
    private static final ScheduledExecutorService SCHED =
            Executors.newSingleThreadScheduledExecutor(runnable -> {
                Thread thread = new Thread(runnable, "diag-log-upload");
                thread.setDaemon(true);
                return thread;
            });
    /** 读写分离锁：FILE_LOCK 仅保护本地滚动日志文件缓冲与快照；UPLOAD_LOCK 串行化网络上传，绝不跨越网络持 FILE_LOCK。 */
    private static final Object FILE_LOCK = new Object();
    private static final Object UPLOAD_LOCK = new Object();
    private static final Object EXPORT_LOCK = new Object();
    private static final AtomicBoolean STARTED = new AtomicBoolean(false);
    /** 待写盘的标记（事件）队列；只在 DiagLog 内部使用。 */
    private static final java.util.concurrent.ConcurrentLinkedQueue<String> pendingMarkers =
            new java.util.concurrent.ConcurrentLinkedQueue<>();
    private static final AtomicInteger pendingMarkerCount = new AtomicInteger(0);
    private static final AtomicBoolean writerScheduled = new AtomicBoolean(false);
    /** 队列上限：宁可丢诊断标记，也不能让主线程等待磁盘。 */
    private static final int MAX_PENDING_MARKERS = 512;
    private static final long FLUSH_INTERVAL_MS = 1_000L;
    private static final Charset UTF8 = Charset.forName("UTF-8");

    /** 仅在 FILE_LOCK 内读写：复用 BufferedOutputStream 并缓存当前分片与字节数，避免逐行 listFiles + open/close。 */
    private static File currentPartFile;
    private static int currentPartIndex = -1;
    private static long currentPartSize = 0L;
    private static FileOutputStream currentFileOut;
    private static BufferedOutputStream currentWriter;
    private static long lastFlushMs = 0L;
    private static volatile long approxTotalBytes = 0L;

    private static Context app;
    private static String deviceId;
    private static String appVersion;
    private static volatile long startMs;
    private static volatile long lastUploadMs;
    private static volatile long lastAttemptMs;
    private static volatile int consecutiveUploadFailures = 0;
    private static volatile String lastError = "";
    private static volatile boolean drainNow;
    /** 已成功上传到的位置，格式 {@code <partIndex>:<byteOffset>}；真值以 cursor.txt 为准。 */
    private static volatile String cursor = "";

    private DiagLog() {
    }

    /** App 启动即调用；重复调用无副作用。 */
    public static void start(Context context) {
        if (context == null || !STARTED.compareAndSet(false, true)) return;
        app = context.getApplicationContext();
        SCHED.execute(() -> {
            String stored = UploadCredential.read(app);
            uploadToken = (stored != null && !stored.isEmpty()) ? stored : BUILD_UPLOAD_TOKEN;
        });
        CabinAudioRecorder.get().initialize(app);
        deviceId = resolveDeviceId(app);
        appVersion = resolveVersion(app);
        startMs = System.currentTimeMillis();
        cursor = loadCursor();
        PUMP.execute(() -> {
            writeMarker("=== diag start product=" + PRODUCT + " device=" + deviceId
                    + " app=" + appVersion + " client=" + CLIENT_VERSION
                    + " upload=" + uploadEnabled() + " primary=" + activeBase
                    + " build=" + Build.MODEL + "/" + Build.VERSION.RELEASE
                    + " api=" + Build.VERSION.SDK_INT + " ===");
            pumpLogcat();
        });
        SCHED.scheduleWithFixedDelay(DiagLog::tick, 5_000L, TICK_INTERVAL_MS, TimeUnit.MILLISECONDS);
        startUiStallWatchdog();
    }

    private static final long UI_STALL_THRESHOLD_MS = 500L;
    private static final long UI_STALL_LOG_COOLDOWN_MS = 3_000L;

    /** 轻量主线程卡顿监测：后台每秒发一次主线程心跳，卡顿超过 500ms 即记录主线程顶层栈与耗时。 */
    private static void startUiStallWatchdog() {
        Thread watchdog = new Thread(() -> {
            android.os.Handler mainHandler = new android.os.Handler(android.os.Looper.getMainLooper());
            Thread mainThread = android.os.Looper.getMainLooper().getThread();
            final AtomicBoolean responded = new AtomicBoolean(true);
            final Runnable ping = () -> responded.set(true);
            long lastLogMs = 0L;
            while (!Thread.currentThread().isInterrupted()) {
                try {
                    Thread.sleep(1000L);
                    responded.set(false);
                    long t0 = android.os.SystemClock.uptimeMillis();
                    mainHandler.post(ping);
                    Thread.sleep(UI_STALL_THRESHOLD_MS);
                    if (!responded.get()) {
                        long waited = android.os.SystemClock.uptimeMillis() - t0;
                        long now = System.currentTimeMillis();
                        if (now - lastLogMs >= UI_STALL_LOG_COOLDOWN_MS) {
                            lastLogMs = now;
                            StackTraceElement[] trace = mainThread.getStackTrace();
                            StringBuilder sb = new StringBuilder();
                            int max = Math.min(trace.length, 6);
                            for (int i = 0; i < max; i++) {
                                if (i > 0) sb.append(" <- ");
                                StackTraceElement el = trace[i];
                                String cls = el.getClassName();
                                int dot = cls.lastIndexOf('.');
                                sb.append(dot >= 0 ? cls.substring(dot + 1) : cls)
                                        .append('.').append(el.getMethodName())
                                        .append(':').append(el.getLineNumber());
                            }
                            Runtime rt = Runtime.getRuntime();
                            long usedMb = (rt.totalMemory() - rt.freeMemory()) / (1024L * 1024L);
                            long maxMb = rt.maxMemory() / (1024L * 1024L);
                            event("ui_stall blockedMs=" + waited
                                    + " heap=" + usedMb + "/" + maxMb + "MB"
                                    + " state=" + mainThread.getState()
                                    + " stack=" + sb);
                        }
                    }
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                } catch (Throwable ignored) {
                }
            }
        }, "diag-ui-watchdog");
        watchdog.setDaemon(true);
        watchdog.start();
    }

    /** 设置页手动「立即上传」：强制补传一次。 */
    public static void uploadNow() {
        if (app == null || !uploadEnabled()) return;
        consecutiveUploadFailures = 0;
        SCHED.execute(() -> {
            writeMarker("=== manual upload requested ===");
            lastAttemptMs = System.currentTimeMillis();
            retryPendingPublicIndex();
            uploadDue(true, "manual");
            CabinAudioRecorder.get().retryPendingUploads();
        });
    }

    /**
     * 退出应用前同步排空待写标记并将本地滚动日志缓冲刷盘（fsync），在 {@code timeoutMs} 内返回。
     */
    public static void flushSync(long timeoutMs) {
        if (app == null) return;
        long budgetMs = Math.max(0L, timeoutMs);
        long deadline = System.currentTimeMillis() + budgetMs;
        if (budgetMs > 0L) {
            try {
                java.util.concurrent.Future<?> drainFuture = MARKER_WRITER.submit(() -> {
                    String message;
                    while ((message = pendingMarkers.poll()) != null) {
                        pendingMarkerCount.decrementAndGet();
                        writeMarker("EVENT " + message);
                    }
                });
                long waitMs = Math.max(1L, deadline - System.currentTimeMillis());
                drainFuture.get(waitMs, TimeUnit.MILLISECONDS);
            } catch (Throwable ignored) {
                // Best effort within timeoutMs; flush whatever is already buffered below.
            }
        }
        synchronized (FILE_LOCK) {
            flushAndSyncWriterLocked();
        }
    }

    /** 播放暂停/切出/倒车切屏时非阻塞快速补传，带 5 秒防抖，避免停车熄火丢失最后一批。 */
    public static void flushSoon(String reason) {
        if (app == null || !uploadEnabled()) return;
        long now = System.currentTimeMillis();
        if (now - lastAttemptMs < FLUSH_DEBOUNCE_MS) return;
        SCHED.execute(() -> {
            long ts = System.currentTimeMillis();
            if (ts - lastAttemptMs < FLUSH_DEBOUNCE_MS) return;
            lastAttemptMs = ts;
            retryPendingPublicIndex();
            uploadDue(true, reason == null ? "flush" : reason);
        });
    }

    /** 包内复用：返回设备 ID / 应用版本 / R2 公开根地址，供诊断录音分片上云共享同一通道。 */
    static String currentDeviceId() {
        return deviceId == null ? "tvbox-unknown" : deviceId;
    }

    static String currentAppVersion() {
        return appVersion == null ? "unknown" : appVersion;
    }

    /** 供录音分片等复用当前生效通道的基址（索引链接必须与实际上传主机一致）。 */
    static String r2BaseUrl() {
        return activeBase;
    }

    static boolean putDiagObject(String objectKey, byte[] data, String contentType) {
        return putPublicObjectReturningBase(objectKey, data, contentType) != null;
    }

    /**
     * 读当前生效通道的公开对象（与 {@link #mergeDateIndex} 语义一致）：
     * 200 返回正文，404 返回空串 {@code ""}（供调用方新建当日索引），网络/服务端异常返回 {@code null}。
     */
    static String getDiagObjectText(String objectKey) {
        if (!uploadEnabled()) return null;
        String base = activeBase;
        for (int attempt = 0; attempt < 2; attempt++) {
            Request request = new Request.Builder()
                    .url(base + objectKey + "?ts=" + System.currentTimeMillis())
                    .get()
                    .header("Cache-Control", "no-cache")
                    .build();
            try (Response response = executeDiagnostic(request)) {
                int code = response.code();
                if (code == 200 && response.body() != null) {
                    return response.body().string();
                }
                if (code == 404) {
                    return "";
                }
                Log.w(TAG, "get diag object http=" + code + " key=" + objectKey + " base=" + base);
            } catch (Throwable error) {
                Log.w(TAG, "get diag object exception=" + error.getClass().getSimpleName() + " base=" + base);
            }
            if (attempt == 0) sleep(1500L);
        }
        return null;
    }

    /** 供设置页展示的状态文案（不含凭据）。 */
    public static String status() {
        if (app == null) return "未启动";
        if (!uploadEnabled()) return "仅保存在本机（未注入上传令牌）";
        String channel = ALIYUN_BASE.equals(activeBase) ? "阿里云" : "R2";
        String last = lastUploadMs <= 0 ? "尚未上传" : new SimpleDateFormat("MM-dd HH:mm:ss", Locale.US)
                .format(new Date(lastUploadMs));
        String err = lastError;
        String suffix = (err == null || err.isEmpty()) ? "" : (" · 异常 " + err);
        return String.format(Locale.US, "v2(%s) · 设备 %s · 本地 %.1f MB · 上次 %s%s",
                channel, deviceId, Math.max(0L, approxTotalBytes) / 1024.0 / 1024.0, last, suffix);
    }

    /**
     * 立即记一条标记：logcat 同步输出，本地环形日志交给后台线程写。
     *
     * <p>为什么写盘必须异步：音量手势每 5% 一档，`append()` 是打开文件 → 写入 → 关闭
     * 再加两次目录扫描的同步 IO。放在主线程上（手势回调）就等于每一档都做一次磁盘操作，
     * 车机 eMMC 慢的时候直接把绘帧线程拖住，表现为「调音量时视频卡顿」。这里只入队，
     * 由单线程写盘；队列满时丢弃而不是阻塞调用方。</p>
     */
    public static void event(String message) {
        if (app == null || message == null) return;
        Log.i("CarFeedback", message);
        if (pendingMarkerCount.get() >= MAX_PENDING_MARKERS) return;
        pendingMarkers.offer(message);
        pendingMarkerCount.incrementAndGet();
        scheduleMarkerWrite();
    }

    /** 独立写盘线程排空标记队列；绝不投递到常驻 pumpLogcat 的 PUMP 线程。 */
    private static void scheduleMarkerWrite() {
        if (!writerScheduled.compareAndSet(false, true)) return;
        try {
            MARKER_WRITER.execute(() -> {
                try {
                    for (int i = 0; i < 64; i++) {
                        String message = pendingMarkers.poll();
                        if (message == null) break;
                        pendingMarkerCount.decrementAndGet();
                        writeMarker("EVENT " + message);
                    }
                } catch (Throwable ignored) {
                } finally {
                    writerScheduled.set(false);
                    if (!pendingMarkers.isEmpty()) scheduleMarkerWrite();
                }
            });
        } catch (Throwable error) {
            writerScheduled.set(false);
        }
    }

    /** 持久随机设备 ID：应用数据被清除前不变，重启/版本升级都不变。 */
    @SuppressLint("ApplySharedPref")
    private static String resolveDeviceId(Context context) {
        SharedPreferences prefs = context.getSharedPreferences("diag_identity", Context.MODE_PRIVATE);
        String saved = prefs.getString("device_id", "");
        if (saved != null && saved.length() >= 4 && saved.length() <= 64
                && saved.matches("[A-Za-z0-9_-]+")) return saved;
        String fresh = "tvbox-" + UUID.randomUUID().toString();
        prefs.edit().putString("device_id", fresh).commit();
        return fresh;
    }

    private static String resolveVersion(Context context) {
        try {
            return context.getPackageManager().getPackageInfo(context.getPackageName(), 0).versionName;
        } catch (PackageManager.NameNotFoundException error) {
            return "unknown";
        }
    }

    private static File dir() {
        File dir = new File(app.getFilesDir(), "diaglog");
        if (!dir.exists() && !dir.mkdirs()) Log.w(TAG, "无法创建日志目录");
        return dir;
    }

    /** 追加一行并按需滚动；保持缓冲写入与内存当前片状态，仅在初始化与 256 KiB 滚动时扫描目录。 */
    private static void append(byte[] line) {
        if (app == null || line == null || line.length == 0) return;
        boolean needNewline = line[line.length - 1] != '\n';
        int writeLen = line.length + (needNewline ? 1 : 0);
        synchronized (FILE_LOCK) {
            try {
                File dir = dir();
                ensureCurrentPartLocked(dir);
                if (currentPartSize + writeLen > PART_BYTES) {
                    rolloverPartLocked(dir);
                }
                if (currentWriter == null) {
                    currentFileOut = new FileOutputStream(currentPartFile, true);
                    currentWriter = new BufferedOutputStream(currentFileOut, 8192);
                }
                currentWriter.write(line);
                if (needNewline) currentWriter.write('\n');
                currentPartSize += writeLen;
                approxTotalBytes += writeLen;
                long now = System.currentTimeMillis();
                if (now - lastFlushMs >= FLUSH_INTERVAL_MS) {
                    currentWriter.flush();
                    lastFlushMs = now;
                }
            } catch (Throwable error) {
                closeWriterLocked();
                currentPartFile = null;
                currentPartIndex = -1;
                currentPartSize = 0L;
                Log.w(TAG, "append failed: " + error.getClass().getSimpleName());
            }
        }
    }

    private static void ensureCurrentPartLocked(File dir) {
        if (currentPartFile != null && currentPartIndex > 0) return;
        File[] existing = parts(dir);
        long total = 0L;
        for (File f : existing) total += f.length();
        approxTotalBytes = total;
        if (existing.length == 0) {
            currentPartIndex = 1;
            currentPartFile = new File(dir, partName(currentPartIndex));
            currentPartSize = 0L;
        } else {
            currentPartFile = existing[existing.length - 1];
            currentPartIndex = partIndex(currentPartFile);
            currentPartSize = currentPartFile.length();
        }
    }

    private static void rolloverPartLocked(File dir) {
        closeWriterLocked();
        currentPartIndex += 1;
        currentPartFile = new File(dir, partName(currentPartIndex));
        currentPartSize = 0L;
        long total = 0L;
        for (File old : parts(dir)) {
            if (partIndex(old) <= currentPartIndex - MAX_PARTS) {
                //noinspection ResultOfMethodCallIgnored
                old.delete();
            } else {
                total += old.length();
            }
        }
        approxTotalBytes = total;
    }

    private static void flushWriterLocked() {
        if (currentWriter != null) {
            try {
                currentWriter.flush();
                lastFlushMs = System.currentTimeMillis();
            } catch (Throwable ignored) {
                closeWriterLocked();
            }
        }
    }

    private static void flushAndSyncWriterLocked() {
        if (currentWriter != null) {
            try {
                currentWriter.flush();
                if (currentFileOut != null) {
                    currentFileOut.getFD().sync();
                }
                lastFlushMs = System.currentTimeMillis();
            } catch (Throwable ignored) {
                closeWriterLocked();
            }
        }
    }

    private static void closeWriterLocked() {
        if (currentWriter != null) {
            try {
                currentWriter.flush();
            } catch (Throwable ignored) {
            }
            try {
                currentWriter.close();
            } catch (Throwable ignored) {
            }
            currentWriter = null;
            currentFileOut = null;
        }
    }

    private static File[] parts(File dir) {
        File[] files = dir.listFiles((d, n) -> n.startsWith("part-") && n.endsWith(".log"));
        if (files == null) return new File[0];
        Arrays.sort(files, Comparator.comparingInt(DiagLog::partIndex));
        return files;
    }

    private static String partName(int index) {
        return String.format(Locale.US, "part-%06d.log", index);
    }

    private static int partIndex(File file) {
        String name = file.getName();
        try {
            return Integer.parseInt(name.substring(5, name.length() - 4));
        } catch (Exception error) {
            return 0;
        }
    }

    private static void writeMarker(String text) {
        append((new SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US).format(new Date())
                + " I/" + TAG + ": " + text).getBytes(UTF8));
    }

    // ---------------------------------------------------------------- 游标 / 批次持久化

    private static File cursorFile() { return new File(dir(), "cursor.txt"); }
    private static File pendingBody() { return new File(dir(), "pending.bin"); }
    private static File pendingMeta() { return new File(dir(), "pending.json"); }
    private static File pendingIndex() { return new File(dir(), "pending_index.json"); }

    private static String loadCursor() {
        try {
            String saved = readAll(new FileInputStream(cursorFile())).trim();
            if (saved.matches("[0-9]+:[0-9]+")) {
                int part = Integer.parseInt(saved.substring(0, saved.indexOf(':')));
                File[] existing = parts(dir());
                if (existing.length == 0) {
                    return "1:0";
                }
                int minPart = partIndex(existing[0]);
                int maxPart = partIndex(existing[existing.length - 1]);
                if (part < minPart || part > maxPart) {
                    return minPart + ":0";
                }
                return saved;
            }
        } catch (Throwable ignored) {
        }
        File[] existing = parts(dir());
        return existing.length > 0 ? partIndex(existing[0]) + ":0" : "1:0";
    }

    private static void saveCursor(String value) {
        try {
            persist(cursorFile(), value.getBytes(UTF8));
        } catch (Throwable error) {
            Log.w(TAG, "save cursor failed: " + error.getClass().getSimpleName());
        }
    }

    /** 原子落盘并 fsync（先写 .tmp 再 renameTo）；pending 与 cursor 都先写成功才允许发网络请求。 */
    private static void persist(File target, byte[] data) throws Exception {
        File parent = target.getParentFile();
        File tmp = new File(parent != null ? parent : dir(), target.getName() + ".tmp");
        try (FileOutputStream out = new FileOutputStream(tmp, false)) {
            out.write(data);
            out.flush();
            out.getFD().sync();
        }
        if (!tmp.renameTo(target)) {
            if (target.exists()) {
                //noinspection ResultOfMethodCallIgnored
                target.delete();
            }
            if (!tmp.renameTo(target)) {
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
                throw new IOException("atomic rename failed: " + target.getName());
            }
        }
    }

    private static String readAll(InputStream in) throws Exception {
        try (InputStream source = in; ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] chunk = new byte[8192];
            int read;
            while ((read = source.read(chunk)) > 0) out.write(chunk, 0, read);
            return new String(out.toByteArray(), UTF8);
        }
    }

    private static byte[] readBytes(File file) throws Exception {
        try (FileInputStream in = new FileInputStream(file); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] chunk = new byte[8192];
            int read;
            while ((read = in.read(chunk)) > 0) out.write(chunk, 0, read);
            return out.toByteArray();
        }
    }

    private static String sha256Hex(byte[] data) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] bytes = digest.digest(data);
            StringBuilder builder = new StringBuilder();
            for (int i = 0; i < 8 && i < bytes.length; i++) {
                builder.append(String.format(Locale.US, "%02x", bytes[i] & 0xff));
            }
            return builder.toString();
        } catch (Throwable error) {
            return "";
        }
    }

    private static byte[] gzip(byte[] data) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (GZIPOutputStream gzip = new GZIPOutputStream(out)) {

            gzip.write(data);
        }
        return out.toByteArray();
    }
    /** Publish a complete readable record, merge the date index, then update latest.json on the pinned base. */
    private static boolean publishLatestIndex(byte[] body, String objectKey, String pinnedBase) {
        try {
            JSONObject latest = new JSONObject(readAll(new GZIPInputStream(new ByteArrayInputStream(body))));
            byte[] raw = latest.optString("rawLog", "").getBytes(UTF8);
            String batch = latest.optString("batch", "");
            String device = latest.optString("device", deviceId);
            String date = new SimpleDateFormat("yyyy-MM-dd", Locale.US).format(new Date());
            String recordKey = "logs/tvboxos-car-2880/records/" + device + "-" + batch + ".json";
            String dateKey = "logs/tvboxos-car-2880/dates/" + date + ".json";

            final String base = isAllowedBase(pinnedBase) ? pinnedBase : activeBase;
            latest.put("schema", "tvbox-online-log-v1");
            latest.put("publishedAt", System.currentTimeMillis());
            latest.put("date", date);
            latest.put("sourceJson", base + recordKey);
            latest.put("sourceGzip", base + objectKey);
            latest.put("sourceGzipBytes", body.length);
            latest.put("sourceGzipSha256Prefix", sha256Hex(body));
            latest.put("rawLogBytes", raw.length);
            latest.put("dateIndex", base + dateKey);
            latest.put("latestUrl", base + LATEST_OBJECT);

            return publishPreparedPublicRecord(latest, recordKey, dateKey, objectKey, base, true);
        } catch (Throwable error) {
            Log.w(TAG, "public log index exception=" + error.getClass().getSimpleName());
            return false;
        }
    }

    private static boolean publishPreparedPublicRecord(JSONObject latest, String recordKey,
                                                       String dateKey, String gzipKey,
                                                       String pinnedBase, boolean saveOnFailure) {
        try {
            final String base = isAllowedBase(pinnedBase) ? pinnedBase : activeBase;
            byte[] record = latest.toString().getBytes(UTF8);
            boolean recordOk = putPublicObjectToBase(base, recordKey, record, "application/json; charset=utf-8");
            boolean dateOk = recordOk && mergeDateIndex(base, dateKey, latest, recordKey, gzipKey, record.length);
            boolean latestOk = dateOk && putPublicObjectToBase(base, LATEST_OBJECT, record, "application/json; charset=utf-8");
            if (recordOk && dateOk && latestOk) {
                //noinspection ResultOfMethodCallIgnored
                pendingIndex().delete();
                return true;
            }
            if (saveOnFailure) {
                JSONObject pending = new JSONObject();
                pending.put("base", base);
                pending.put("recordKey", recordKey);
                pending.put("dateKey", dateKey);
                pending.put("gzipKey", gzipKey);
                pending.put("record", latest);
                persist(pendingIndex(), pending.toString().getBytes(UTF8));
            }
            return false;
        } catch (Throwable error) {
            Log.w(TAG, "publish public record exception=" + error.getClass().getSimpleName());
            return false;
        }
    }

    /** 若上次 .json.gz 上传成功但公开索引因弱网失败，下一次 tick 自动补写，避免公开日志失踪。 */
    private static void retryPendingPublicIndex() {
        if (!uploadEnabled()) return;
        File file = pendingIndex();
        if (!file.isFile() || file.length() == 0) return;
        try {
            JSONObject pending = new JSONObject(readAll(new FileInputStream(file)));
            JSONObject record = pending.optJSONObject("record");
            String base = pending.optString("base", "");
            if (!isAllowedBase(base)) {
                // Never forward credentials or an old index to a different destination.
                java.nio.file.Files.move(file.toPath(), new File(file.getParentFile(), "legacy-index.local").toPath(),
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                return;
            }
            String recordKey = pending.optString("recordKey", "");
            String dateKey = pending.optString("dateKey", "");
            String gzipKey = pending.optString("gzipKey", "");
            if (record == null || recordKey.isEmpty() || dateKey.isEmpty() || gzipKey.isEmpty()) {
                //noinspection ResultOfMethodCallIgnored
                file.delete();
                return;
            }
            if (publishPreparedPublicRecord(record, recordKey, dateKey, gzipKey, base, false)) {
                writeMarker("public index retry ok key=" + recordKey);
            }
        } catch (org.json.JSONException corrupt) {
            Log.w(TAG, "corrupt pending_index.json deleted: " + corrupt.getMessage());
            //noinspection ResultOfMethodCallIgnored
            file.delete();
        } catch (Throwable error) {
            Log.w(TAG, "retry pending index failed=" + error.getClass().getSimpleName());
        }
    }

    /** IPv4 优先 DNS 包装：车机蜂窝网卡在 User 10 下常无 IPv6 路由，优先 IPv4 可避免 SocketException(ENETUNREACH)。 */
    private static Dns ipv4FirstDns(final Dns delegate) {
        return hostname -> {
            List<InetAddress> raw = delegate.lookup(hostname);
            if (raw == null || raw.size() <= 1) return raw;
            List<InetAddress> v4 = new ArrayList<>(raw.size());
            List<InetAddress> others = new ArrayList<>(raw.size());
            for (InetAddress addr : raw) {
                if (addr instanceof Inet4Address) v4.add(addr);
                else others.add(addr);
            }
            if (v4.isEmpty() || others.isEmpty()) return raw;
            v4.addAll(others);
            return v4;
        };
    }

    // Use system trust, IPv4-first HTTP/1.1, and optional local CarClash proxy fallback.
    private static final class Transport {
        static final OkHttpClient CLIENT = new OkHttpClient.Builder().dns(ipv4FirstDns(Dns.SYSTEM))
                .protocols(Collections.singletonList(Protocol.HTTP_1_1))
                .followRedirects(false).followSslRedirects(false)
                .retryOnConnectionFailure(true)
                .connectTimeout(10, TimeUnit.SECONDS).readTimeout(20, TimeUnit.SECONDS)
                .writeTimeout(20, TimeUnit.SECONDS).callTimeout(30, TimeUnit.SECONDS).build();
    }

    private static final Object PROXY_CLIENT_LOCK = new Object();
    private static volatile int cachedProxyPort = -1;
    private static volatile OkHttpClient cachedProxyClient;
    private static final int[] LOCAL_PROXY_PORTS = {7890, 7897, 7891, 10809};

    private static int probeLocalProxyPort() {
        for (int port : LOCAL_PROXY_PORTS) {
            try (Socket s = new Socket()) {
                s.connect(new InetSocketAddress("127.0.0.1", port), 200);
                return port;
            } catch (Throwable ignored) {
            }
        }
        return -1;
    }

    private static OkHttpClient proxyFallbackClient(int proxyPort) {
        if (cachedProxyPort == proxyPort && cachedProxyClient != null) return cachedProxyClient;
        synchronized (PROXY_CLIENT_LOCK) {
            if (cachedProxyPort == proxyPort && cachedProxyClient != null) return cachedProxyClient;
            OkHttpClient client = Transport.CLIENT.newBuilder()
                    .proxy(new Proxy(Proxy.Type.HTTP, new InetSocketAddress("127.0.0.1", proxyPort)))
                    .build();
            cachedProxyPort = proxyPort;
            cachedProxyClient = client;
            return client;
        }
    }

    private static Response executeDiagnostic(Request request) throws IOException {
        String url = request.url().toString();
        boolean allowedUrl = url.startsWith(ALIYUN_BASE + "logs/tvboxos-car-2880/")
                || url.startsWith(R2_BASE + "logs/tvboxos-car-2880/");
        if (!uploadEnabled() || !allowedUrl
                || (request.header("X-Upload-Token") != null && !uploadToken.equals(request.header("X-Upload-Token")))) {
            throw new IOException("Diagnostic upload unavailable");
        }
        try {
            return Transport.CLIENT.newCall(request).execute();
        } catch (IOException primaryError) {
            int proxyPort = probeLocalProxyPort();
            if (proxyPort > 0) {
                try {
                    return proxyFallbackClient(proxyPort).newCall(request).execute();
                } catch (IOException proxyErr) {
                    Log.w(TAG, "local proxy :" + proxyPort + " failed (" + formatError(proxyErr) + ")");
                }
            }
            throw primaryError;
        }
    }

    public static File lastExport(Context context) {
        return new File(context.getFilesDir(), "diaglog/latest-diag.zip");
    }

    /** 一键打包本地全部滚动日志 + 诊断录音分片 + 运行摘要，供本地 Download 导出或局域网 /diag.zip 下载。 */
    public static File exportDiagnosticZip(Context context) {
        Context ctx = context != null ? context.getApplicationContext() : app;
        if (ctx == null) return null;
        File logDir = new File(ctx.getFilesDir(), "diaglog");
        if (!logDir.exists()) //noinspection ResultOfMethodCallIgnored
            logDir.mkdirs();
        synchronized (EXPORT_LOCK) {
            String ts = new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(new Date());
            File internalZip = new File(logDir, "latest-diag.zip");
            File tmpZip = new File(logDir, "latest-diag.zip.tmp");
            try (ZipOutputStream zos = new ZipOutputStream(new FileOutputStream(tmpZip, false))) {
                // 1. Summary text
                String summary = "device=" + currentDeviceId()
                        + "\nversion=" + currentAppVersion()
                        + "\nexportedAt=" + ts
                        + "\ndiagStatus=" + status()
                        + "\ncabinRec=" + CabinAudioRecorder.get().statusSummary()
                        + "\n";
                zos.putNextEntry(new ZipEntry("summary.txt"));
                zos.write(summary.getBytes(UTF8));
                zos.closeEntry();

                // 2. Rolling log parts + pending meta (briefly hold FILE_LOCK to flush & snapshot logs)
                synchronized (FILE_LOCK) {
                    flushWriterLocked();
                    File[] logFiles = logDir.listFiles();
                    if (logFiles != null) {
                        Arrays.sort(logFiles, Comparator.comparing(File::getName));
                        for (File f : logFiles) {
                            if (!f.isFile()) continue;
                            String name = f.getName();
                            if (name.endsWith(".log") || name.endsWith(".json") || name.equals("cursor.txt")) {
                                addFileToZip(zos, "logs/" + name, f);
                            }
                        }
                    }
                }

                // 3. Recorded cabin audio clips & sidecars
                File audioDir = new File(logDir, "audio");
                File[] audioFiles = audioDir.listFiles();
                if (audioFiles != null) {
                    Arrays.sort(audioFiles, Comparator.comparing(File::getName));
                    for (File f : audioFiles) {
                        if (f.isFile()) addFileToZip(zos, "audio/" + f.getName(), f);
                    }
                }
                zos.flush();
            } catch (Throwable error) {
                //noinspection ResultOfMethodCallIgnored
                tmpZip.delete();
                Log.w(TAG, "exportDiagnosticZip failed: " + error.getClass().getSimpleName());
                return null;
            }
            if (!tmpZip.renameTo(internalZip)) {
                if (internalZip.exists()) {
                    //noinspection ResultOfMethodCallIgnored
                    internalZip.delete();
                }
                if (!tmpZip.renameTo(internalZip)) {
                    //noinspection ResultOfMethodCallIgnored
                    tmpZip.delete();
                    return null;
                }
            }

            // Copy to public Downloads if writable (best effort)
            File targetDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
            if (targetDir == null || (!targetDir.exists() && !targetDir.mkdirs()) || !targetDir.canWrite()) {
                targetDir = ctx.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS);
            }
            if (targetDir != null) {
                File out = new File(targetDir, "TVBox-Diag-" + ts + ".zip");
                try (FileInputStream in = new FileInputStream(internalZip);
                     FileOutputStream fos = new FileOutputStream(out, false)) {
                    byte[] buf = new byte[8192];
                    int n;
                    while ((n = in.read(buf)) > 0) fos.write(buf, 0, n);
                    return out;
                } catch (Throwable ignored) {
                }
            }
            return internalZip;
        }
    }

    private static void addFileToZip(ZipOutputStream zos, String entryName, File file) {
        try (FileInputStream in = new FileInputStream(file)) {
            zos.putNextEntry(new ZipEntry(entryName));
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) zos.write(buf, 0, n);
            zos.closeEntry();
        } catch (Throwable ignored) {
        }
    }

    /** 截断展示具体错误原因（如 SocketException: Connection reset），便于设置页直接定位网络根因。 */
    private static String formatError(Throwable error) {
        if (error == null) return "unknown";
        String name = error.getClass().getSimpleName();
        String msg = error.getMessage();
        if (msg == null || msg.trim().isEmpty()) return name;
        msg = msg.replace("\r", " ").replace("\n", " ").trim();
        if (msg.length() > 36) msg = msg.substring(0, 36) + "…";
        return name + ": " + msg;
    }

    /** 写公开对象到指定基址（用于同批次 record / dateIndex / latest.json 同源落盘）。 */
    private static boolean putPublicObjectToBase(String base, String objectKey, byte[] data, String contentType) {
        String token = uploadToken;
        if (token == null || token.isEmpty() || !isAllowedBase(base)) return false;
        MediaType mediaType = MediaType.parse(contentType);
        for (int attempt = 0; attempt < 2; attempt++) {
            Request request = new Request.Builder()
                    .url(base + objectKey)
                    .put(RequestBody.create(mediaType, data))
                    .header("Cache-Control", "no-cache")
                    .header("X-Upload-Token", token)
                    .build();
            try (Response response = executeDiagnostic(request)) {
                if (response.code() == 200) {
                    onBaseSucceeded(base);
                    return true;
                }
                lastError = "idx-http-" + response.code();
            } catch (Throwable error) {
                lastError = "idx-" + formatError(error);
                Log.w(TAG, "public object exception=" + error.getClass().getSimpleName()
                        + " base=" + base + " try=" + (attempt + 1));
            }
            if (attempt == 0) sleep(1500L);
        }
        return false;
    }

    /** 先主通道（阿里云直连），失败再回落 R2；返回实际写入成功的基址。 */
    private static String putPublicObjectReturningBase(String objectKey, byte[] data, String contentType) {
        for (String base : preferredBases()) {
            if (putPublicObjectToBase(base, objectKey, data, contentType)) {
                return base;
            }
        }
        return null;
    }

    private static boolean mergeDateIndex(String pinnedBase, String dateKey, JSONObject latest,
                                           String recordKey, String gzipKey, int recordBytes)
            throws org.json.JSONException {
        JSONArray records = null;
        for (int attempt = 0; attempt < 2; attempt++) {
            Request request = new Request.Builder()
                    .url(pinnedBase + dateKey + "?ts=" + System.currentTimeMillis())
                    .get()
                    .header("Cache-Control", "no-cache")
                    .build();
            try (Response response = executeDiagnostic(request)) {
                int code = response.code();
                if (code == 200 && response.body() != null) {
                    JSONObject old = new JSONObject(response.body().string());
                    records = old.optJSONArray("records");
                    if (records == null) records = new JSONArray();
                    break;
                } else if (code == 404) {
                    records = new JSONArray();
                    break;
                }
                lastError = "date-http-" + code;
            } catch (Throwable error) {
                lastError = "date-" + formatError(error);
                Log.w(TAG, "read date index exception=" + error.getClass().getSimpleName() + " try=" + (attempt + 1));
            }
            if (attempt == 0) sleep(1500L);
        }
        // 关键保护：网络异常/超时绝不回退成空数组覆盖当天已有批次，留待下次重试。
        if (records == null) return false;

        String batch = latest.optString("batch", "");
        for (int i = records.length() - 1; i >= 0; i--) {
            JSONObject existingItem = records.optJSONObject(i);
            if (existingItem != null && batch.equals(existingItem.optString("batch", ""))) {
                records.remove(i);
            }
        }
        JSONObject item = new JSONObject();
        item.put("batch", batch);
        item.put("device", latest.optString("device", ""));
        item.put("appVersion", latest.optString("appVersion", ""));
        item.put("publishedAt", latest.optLong("publishedAt", System.currentTimeMillis()));
        item.put("rawLogBytes", latest.optInt("rawLogBytes", 0));
        item.put("recordBytes", recordBytes);
        item.put("json", pinnedBase + recordKey);
        item.put("gzip", pinnedBase + gzipKey);
        records.put(item);

        JSONObject index = new JSONObject();
        index.put("schema", "tvbox-online-date-v1");
        index.put("date", latest.optString("date", ""));
        index.put("updatedAt", System.currentTimeMillis());
        index.put("count", records.length());
        index.put("records", records);
        return putPublicObjectToBase(pinnedBase, dateKey, index.toString().getBytes(UTF8),
                "application/json; charset=utf-8");
    }

    private static String advanceCursor(String from, int count) {
        try {
            int basePart = Integer.parseInt(from.substring(0, from.indexOf(':')));
            long baseOffset = Long.parseLong(from.substring(from.indexOf(':') + 1));
            long left = count;
            File[] parts = parts(dir());
            if (parts.length == 0) return from;
            int lastPart = basePart;
            long lastOffset = baseOffset;
            for (File part : parts) {
                int idx = partIndex(part);
                if (idx < basePart) continue;
                long start = idx == basePart ? baseOffset : 0L;
                long available = part.length() - start;
                lastPart = idx;
                lastOffset = part.length();
                if (available <= 0) continue;
                if (left <= available) return idx + ":" + (start + left);
                left -= available;
            }
            return lastPart + ":" + lastOffset;
        } catch (Throwable error) {
            return from;
        }
    }

    /**
     * 组一批日志，落盘（body + meta）后再返回 true。已有 pending 时直接复用，
     * 不重新组批 —— 这正是「失败复用同一 batch / 同一请求体」。
     * 仅在读取本地日志分片时短持 FILE_LOCK，gzip/JSON/落盘均在锁外执行。
     */
    private static boolean prepareBatch(String reason) {
        if (pendingBody().isFile() && pendingMeta().isFile() && pendingBody().length() > 0) return true;
        final String from;
        final byte[] logBytes;
        final String nextCursor;
        synchronized (FILE_LOCK) {
            flushWriterLocked();
            File[] parts = parts(dir());
            if (parts.length == 0) return false;
            String cur = cursor;
            int fromPart;
            long fromOffset;
            try {
                fromPart = Integer.parseInt(cur.substring(0, cur.indexOf(':')));
                fromOffset = Long.parseLong(cur.substring(cur.indexOf(':') + 1));
            } catch (Exception error) {
                fromPart = partIndex(parts[0]);
                fromOffset = 0;
                cur = fromPart + ":0";
            }
            int minPart = partIndex(parts[0]);
            int maxPart = partIndex(parts[parts.length - 1]);
            if (fromPart < minPart || fromPart > maxPart) {
                fromPart = minPart;
                fromOffset = 0;
                cur = fromPart + ":0";
            }
            ByteArrayOutputStream buffer = new ByteArrayOutputStream();
            outer:
            for (File part : parts) {
                int idx = partIndex(part);
                if (idx < fromPart) continue;
                long skip = idx == fromPart ? Math.min(fromOffset, part.length()) : 0L;
                try (FileInputStream in = new FileInputStream(part)) {
                    long left = skip;
                    while (left > 0) {
                        long n = in.skip(left);
                        if (n <= 0) break;
                        left -= n;
                    }
                    byte[] chunk = new byte[8192];
                    int read;
                    while ((read = in.read(chunk)) > 0) {
                        int room = MAX_RAW_LOG_BYTES - buffer.size();
                        if (room <= 0) break outer;
                        int take = Math.min(room, read);
                        buffer.write(chunk, 0, take);
                        if (take < read) break outer;
                    }
                } catch (Throwable error) {
                    Log.w(TAG, "read part failed: " + error.getClass().getSimpleName());
                    return false;
                }
            }
            byte[] raw = buffer.toByteArray();
            int end = raw.length;
            while (end > 0 && raw[end - 1] != '\n') end--;
            if (end == 0) return false;
            logBytes = Arrays.copyOf(raw, end);
            from = cur;
            nextCursor = advanceCursor(from, end);
            if (nextCursor.equals(from)) return false;  // 没有推进就不组批，避免死循环
        }
        String batch = "b-" + from.replace(':', '.') + "-" + nextCursor.replace(':', '.')
                + "-" + sha256Hex(logBytes);
        try {
            JSONObject envelope = new JSONObject();
            envelope.put("product", PRODUCT);
            envelope.put("device", deviceId);
            envelope.put("batch", batch);
            envelope.put("cursor", from);
            envelope.put("appVersion", appVersion);
            envelope.put("clientVersion", CLIENT_VERSION);
            envelope.put("reason", reason);
            envelope.put("rawLog", new String(logBytes, UTF8));
            byte[] body = gzip(envelope.toString().getBytes(UTF8));

            JSONObject meta = new JSONObject();
            meta.put("batch", batch);
            meta.put("cursor", from);
            meta.put("nextCursor", nextCursor);
            meta.put("reason", reason);
            meta.put("bytes", body.length);
            meta.put("rawBytes", logBytes.length);
            meta.put("sha256", sha256Hex(body));
            meta.put("createdAt", System.currentTimeMillis());
            // 请求体与元数据先落盘（fsync），再发网络；进程被杀也不丢。
            persist(pendingBody(), body);
            persist(pendingMeta(), meta.toString().getBytes(UTF8));
            return true;
        } catch (Throwable error) {
            Log.w(TAG, "prepare batch failed: " + error.getClass().getSimpleName());
            clearPending();
            return false;
        }
    }

    private static void clearPending() {
        //noinspection ResultOfMethodCallIgnored
        pendingBody().delete();
        //noinspection ResultOfMethodCallIgnored
        pendingMeta().delete();
    }

    // ---------------------------------------------------------------- 上传调度

    private static void tick() {
        if (!uploadEnabled()) return;
        try {
            long now = System.currentTimeMillis();
            if (now - startMs < START_DELAY_MS) return;
            long retryWaitMs = RETRY_BACKOFF_MS[Math.min(consecutiveUploadFailures, RETRY_BACKOFF_MS.length - 1)];
            boolean due = drainNow
                    || (now - lastUploadMs >= UPLOAD_INTERVAL_MS
                        && now - lastAttemptMs >= retryWaitMs);
            if (!due) return;
            lastAttemptMs = now;
            drainNow = false;
            retryPendingPublicIndex();
            uploadDue(false, "periodic");
        } catch (Throwable error) {
            Log.w(TAG, "tick failed: " + error.getClass().getSimpleName());
        }
    }

    private static void pumpLogcat() {
        Process process = null;
        boolean usePidFilter = true;
        // Read only this app process when supported; never clear the system log buffer.
        while (!Thread.currentThread().isInterrupted()) {
            BufferedReader reader = null;
            long startedAt = System.currentTimeMillis();
            int linesRead = 0;
            try {
                String[] cmd = usePidFilter
                        ? new String[]{"logcat", "--pid=" + android.os.Process.myPid(), "-v", "time"}
                        : new String[]{"logcat", "-v", "time"};
                process = Runtime.getRuntime().exec(cmd);
                reader = new BufferedReader(new InputStreamReader(process.getInputStream(), UTF8), 8192);
                String line;
                while ((line = reader.readLine()) != null) {
                    if (line.trim().length() == 0) continue;
                    linesRead++;
                    if (line.length() > 4096) line = line.substring(0, 4093) + "...";
                    append(line.getBytes(UTF8));
                }
            } catch (Throwable error) {
                Log.w(TAG, "logcat pump error: " + error.getClass().getSimpleName());
            } finally {
                if (reader != null) try { reader.close(); } catch (Throwable ignored) {}
                if (process != null) process.destroy();
            }
            if (usePidFilter && linesRead == 0 && (System.currentTimeMillis() - startedAt) < 2000L) {
                usePidFilter = false;
                writeMarker("logcat --pid unsupported; fallback to logcat -v time");
            }
            sleep(3000L);
        }
    }

    private static void sleep(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
    }

    /** 发送已持久化的 pending 批；只持 UPLOAD_LOCK，绝不阻塞本地日志 append/pumpLogcat。 */
    private static void uploadDue(boolean force, String reason) {
        synchronized (UPLOAD_LOCK) {
            if (app == null) return;
            if (!uploadEnabled()) return;
            if (pendingIndex().isFile() && pendingIndex().length() > 0) {
                retryPendingPublicIndex();
                if (pendingIndex().isFile() && pendingIndex().length() > 0) {
                    Log.w(TAG, "public index pending; hold next batch");
                    return;
                }
            }
            if (!prepareBatch(reason)) return;
            byte[] body;
            JSONObject meta;
            try {
                body = readBytes(pendingBody());
                meta = new JSONObject(readAll(new FileInputStream(pendingMeta())));
                if (!sha256Hex(body).equals(meta.optString("sha256", ""))) {
                    Log.w(TAG, "pending checksum mismatch, drop and regroup");
                    clearPending();
                    return;
                }
            } catch (Throwable error) {
                Log.w(TAG, "pending unreadable: " + error.getClass().getSimpleName());
                clearPending();
                return;
            }
            final String batch = meta.optString("batch", "");
            final String sentCursor = meta.optString("cursor", "");
            final String nextCursor = meta.optString("nextCursor", "");
            if (batch.isEmpty() || nextCursor.isEmpty()) {
                clearPending();
                return;
            }
            String objectKey = "logs/tvboxos-car-2880/" + deviceId + "-" + batch + ".json.gz";
            // Keep this batch and its index on the same authenticated HTTPS transport.
            String uploadedBase = putPublicObjectReturningBase(objectKey, body, "application/gzip");
            if (uploadedBase == null) {
                consecutiveUploadFailures = Math.min(consecutiveUploadFailures + 1, RETRY_BACKOFF_MS.length - 1);
                Log.w(TAG, "upload failed batch kept=" + batch + " err=" + lastError
                        + " backoff=" + RETRY_BACKOFF_MS[consecutiveUploadFailures] + "ms");
                if (!force) lastAttemptMs = System.currentTimeMillis();
                return;  // pending 保留，下次原样重发
            }
            consecutiveUploadFailures = 0;
            // 批次已经落盘成功后，更新无令牌公开索引；失败只影响索引，不回滚已上传批次。
            if (publishLatestIndex(body, objectKey, uploadedBase)) {
                lastError = "";
            } else {
                Log.w(TAG, "latest index update failed key=" + objectKey);
            }
            cursor = nextCursor;
            saveCursor(nextCursor);
            clearPending();
            lastUploadMs = System.currentTimeMillis();
            writeMarker("upload ok key=" + objectKey + " bytes=" + body.length
                    + " cursor=" + nextCursor + " base=" + uploadedBase);
            // 日志上传成功说明网络已通，顺带补传本地囤积的诊断录音分片。
            CabinAudioRecorder.get().retryPendingUploads();
            // 这一批读满说明还有积压：按未压缩原始日志长度判定，避免 gzip 压缩后永远小于阈值。
            int rawBytes = meta.optInt("rawBytes", body.length);
            if (rawBytes >= MAX_RAW_LOG_BYTES / 2) drainNow = true;
            if (!force) lastAttemptMs = System.currentTimeMillis();
        }
    }
}
