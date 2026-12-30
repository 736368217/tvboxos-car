package com.github.tvbox.osc.update;

import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.content.pm.SigningInfo;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.util.Log;

import androidx.core.content.FileProvider;

import com.github.catvod.net.OkHttp;
import com.github.tvbox.osc.util.DefaultConfig;
import com.github.tvbox.osc.util.GitHubCdn;
import com.github.tvbox.osc.util.GitHubCdnInterceptor;
import com.github.tvbox.osc.util.PlainHttp;
import com.github.tvbox.osc.util.HawkConfig;
import com.orhanobut.hawk.Hawk;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.Proxy;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletionService;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

/**
 * 应用内更新：R2 主通道 / GitHub CDN 备用 → 下载 APK → 校验 → 唤起安装器。
 *
 * <p>设计要点：</p>
 * <ul>
 *   <li><b>版本判断走 {@link UpdateVersion}</b>：本项目迭代号 {@code rNN} 与 versionCode 不同步，
 *       必须按迭代号比，否则 r44→r48 会被判成「已是最新」。</li>
 *   <li><b>主备通道</b>：R2 成功即返回；失败后使用经验证的 GitHub CDN 查询，
 *       资产下载按对应服务的 URL 格式生成候选并测速。</li>
 *   <li><b>安装前校验</b>：包名、versionCode、签名摘要三项都对得上才交给安装器。
 *       签名不一致会直接 `INSTALL_FAILED_UPDATE_INCOMPATIBLE`，提前拦掉比装到一半失败好。</li>
 *   <li><b>全部后台线程</b>，结果回主线程；进度做了节流，避免刷爆 UI。</li>
 * </ul>
 *
 * <p>自查：{@code adb logcat -s AppUpdate}</p>
 */
public final class AppUpdate {

    public static final String TAG = "AppUpdate";

    /** 更新来源仓库（本项目自身的 Release）。 */
    private static final String OWNER = "736368217";
    private static final String REPO = "tvboxos-car";

    /**
     * 官方发布通道：阿里云发布根（SMB 上传，公网由 dl.z736.vip 提供）。
     *
     * <p>r81 起永久停用。当前发布入口为 R2，失败后使用 GitHub CDN。
     * 保留旧解析代码用于历史数据兼容，不重新启用或探测已退役服务器。</p>
     */
    private static final String OFFICIAL_BASE = "https://dl.z736.vip/";
    private static final String OFFICIAL_HOST = "dl.z736.vip";
    private static final String OFFICIAL_SOFTWARE = "tvbox-car";
    /** r81: 官方通道已下线；置 true 可恢复旧顺序。 */
    private static final boolean OFFICIAL_CHANNEL_ENABLED = false;

    /**
     * 主通道：Cloudflare R2（分发域名 {@code dl.736.de5.net}）。
     *
     * <p>2026-11-15 起车机/TVBox 项目的 APK 分发从 GitHub Release 迁到 R2：
     * 先读 {@code <project>/latest.json}，读不到才回落到 GitHub 的多通道。
     * 上传一律走 Worker 的 PUT（{@code tools/publish_r2.ps1}）——本机到
     * {@code *.r2.cloudflarestorage.com} 的 TLS 会被中间层打断，不要用 S3 直传。</p>
     */
    private static final String R2_BASE = "https://dl.736.de5.net/";
    private static final String R2_PROJECT = "tvboxos-car-2880";
    private static final String R2_HOST = R2Manifest.ALLOWED_HOST;
    private static final String R2_MANIFEST = R2_BASE + R2_PROJECT + "/latest.json";
    /** 国内直连清单镜像（与 DiagLog 同源阿里云轻量服务器，蜂窝免翻墙 ~50ms 可达，与 R2 同步携带中文更新说明与 SHA-256）。 */
    private static final String ALIYUN_BASE = "http://47.98.97.102/";
    public static final String ALIYUN_RELEASE_MANIFEST = ALIYUN_BASE + "logs/" + R2_PROJECT + "/release-latest.json";
    /** 阿里云返回「已是最新」时，给 R2 留的短等待窗，防止刚发版时镜像滞后。 */
    private static final long R2_CATCHUP_WAIT_MS = 2000L;
    /** 同一次进程生命周期内的自动检查最小间隔（30 分钟）；每次冷启动都会立即检查一次。 */
    private static final long AUTO_CHECK_INTERVAL_MS = 30 * 60 * 1000L;
    /** 静默检查失败后的冷却时间（5 分钟），避免断网/弱网下每次回首页重复风暴。 */
    private static final long AUTO_CHECK_FAILURE_COOLDOWN_MS = 5 * 60 * 1000L;
    private static volatile boolean sStartupAutoChecked = false;
    private static volatile long sLastProcessCheckMs = 0L;
    private static volatile long sLastAutoCheckFailureMs = 0L;
    private static final AtomicBoolean sAutoCheckInFlight = new AtomicBoolean(false);
    private static final int TIMEOUT_MS = 15000;
    /** 进度回调节流。 */
    private static final long PROGRESS_INTERVAL_MS = 250L;
    /** 小于这个体积的「APK」基本是错误页，直接判失败。 */
    private static final long MIN_APK_BYTES = 1024 * 1024L;

    private static final ExecutorService POOL = Executors.newCachedThreadPool();
    /** 单线程下载执行器：串行化下载任务，防止取消后立即重试时两个线程并发读写同一 .part 文件。 */
    private static final ExecutorService DOWNLOAD_POOL = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "app-update-download");
        t.setDaemon(true);
        return t;
    });
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private AppUpdate() {
    }

    public interface Callback {
        /** error 为 null 表示查询成功；{@code info.hasUpdate} 表示是否有更新。 */
        void onResult(Info info, String error);
    }

    public interface DownloadCallback {
        void onProgress(long bytes, long total);

        /** 下载并校验完成，可以安装。 */
        void onDone(File apk);

        void onError(String message);
    }

    /** 一次查询的结果快照。 */
    public static final class Info {
        public final String tag;
        public final boolean hasUpdate;
        public final String localVersion;
        public final String remoteVersion;
        public final String notes;
        /** 首选下载地址（已套上查询成功那个通道的前缀）。 */
        public String apkUrl;
        /** 原始资产地址（不带前缀），下载失败换通道时以它为基准。 */
        public final String apkUrlRaw;
        public final String apkName;
        public final long apkSize;
        public final String channelLabel;
        public final String releasePage;
        /** 官方清单给出的 SHA-256（大写十六进制）；GitHub 通道为 null。 */
        public final String sha256;

        Info(String tag, boolean hasUpdate, String localVersion, String remoteVersion, String notes,
             String apkUrl, String apkUrlRaw, String apkName, long apkSize, String channelLabel,
             String releasePage, String sha256) {
            this.tag = tag;
            this.hasUpdate = hasUpdate;
            this.localVersion = localVersion;
            this.remoteVersion = remoteVersion;
            this.notes = notes;
            this.apkUrl = apkUrl;
            this.apkUrlRaw = apkUrlRaw;
            this.apkName = apkName;
            this.apkSize = apkSize;
            this.channelLabel = channelLabel;
            this.releasePage = releasePage;
            this.sha256 = sha256;
        }
    }

    /** 下载任务句柄。 */
    public static final class Task {
        private final AtomicBoolean cancelled = new AtomicBoolean(false);
        private volatile okhttp3.Call activeCall;

        void setActiveCall(okhttp3.Call call) {
            this.activeCall = call;
            if (cancelled.get() && call != null) {
                call.cancel();
            }
        }

        void clearActiveCall(okhttp3.Call call) {
            if (this.activeCall == call) {
                this.activeCall = null;
            }
        }

        public void cancel() {
            cancelled.set(true);
            okhttp3.Call call = this.activeCall;
            if (call != null) {
                call.cancel();
            }
        }

        public boolean isCancelled() {
            return cancelled.get();
        }
    }

    // ---------------- 节流 ----------------

    /** 启动时的静默检查是否该跑：每次冷启动立即检查一次，同进程内 30 分钟节流，失败后 5 分钟冷却且防并发重入。 */
    public static boolean shouldAutoCheck() {
        if (!Hawk.get(HawkConfig.UPDATE_AUTO_CHECK, true)) return false;
        if (sAutoCheckInFlight.get()) return false;
        long now = System.currentTimeMillis();
        if (!sStartupAutoChecked) {
            return sLastAutoCheckFailureMs == 0L
                    || now - sLastAutoCheckFailureMs >= AUTO_CHECK_FAILURE_COOLDOWN_MS;
        }
        return now - sLastProcessCheckMs >= AUTO_CHECK_INTERVAL_MS;
    }

    public static void markChecked() {
        long now = System.currentTimeMillis();
        sStartupAutoChecked = true;
        sLastProcessCheckMs = now;
        sLastAutoCheckFailureMs = 0L;
        Hawk.put(HawkConfig.UPDATE_LAST_CHECK, now);
    }

    /** 记住最近一次成功的检查结果，供设置页在无网络时也能显示状态。 */
    private static void remember(Info info) {
        markChecked();
        if (info == null) return;
        Hawk.put(HawkConfig.UPDATE_LAST_TAG, info.tag == null ? "" : info.tag);
        Hawk.put(HawkConfig.UPDATE_HAS_UPDATE, info.hasUpdate);
    }

    /** 用户选择「跳过此版本」时记下 tag，之后不再自动提示该版本。 */
    public static void skip(String tag) {
        if (tag != null && tag.length() > 0) Hawk.put(HawkConfig.UPDATE_SKIP_TAG, tag);
    }

    public static boolean isSkipped(String tag) {
        String skipped = Hawk.get(HawkConfig.UPDATE_SKIP_TAG, "");
        return tag != null && tag.equals(skipped);
    }

    public static String localVersion(Context context) {
        String name = DefaultConfig.getAppVersionName(context);
        return name == null ? "" : name;
    }

    // ---------------- 查询 ----------------

    /**
     * 查询最新 Release。{@code force} 只影响日志，节流由调用方用 {@link #shouldAutoCheck()} 决定。
     */
    public static void check(final Context context, final boolean force, final Callback callback) {
        final Context appContext = context.getApplicationContext();
        if (!force && !sAutoCheckInFlight.compareAndSet(false, true)) {
            Log.i(TAG, "auto check already in flight, skipping duplicate");
            return;
        }
        POOL.execute(() -> {
            boolean succeeded = false;
            try {
            String local = localVersion(appContext);
            String mirror = ""; // Shared health-aware catalogue, no custom/visible setting.
            List<String> failures = new ArrayList<>();

            // R2 + 国内阿里云清单镜像并发竞速：两者均过 R2Manifest 严格校验并携带完整中文更新说明与 SHA-256。
            // 蜂窝免翻墙下 dl.736.de5.net 常超时/TLS RST，阿里云 ~50ms 直接返回完整日志与校验摘要，
            // 不再空等 8–16 秒，也不会因为回落到空正文的 GitHub Release 而看不到更新日志。
            Info manifestInfo = queryPrimaryManifestDual(local, failures);
            if (manifestInfo != null) {
                remember(manifestInfo);
                Log.i(TAG, "check ok channel=" + manifestInfo.channelLabel + " force=" + force
                        + " local=" + local + " remote=" + manifestInfo.remoteVersion
                        + " hasUpdate=" + manifestInfo.hasUpdate + " sha256=" + shortSha(manifestInfo.sha256));
                succeeded = true;
                post(() -> callback.onResult(manifestInfo, null));
                return;
            }

            // ① 官方通道（r81 起默认关闭，见 OFFICIAL_CHANNEL_ENABLED）。
            //    服务器已下线，检查更新走 R2 主通道 + GitHub 兜底。
            Info official = null;
            if (OFFICIAL_CHANNEL_ENABLED) {
                try {
                    final Info officialResult = queryOfficial(local);
                    if (officialResult.hasUpdate) {
                        remember(officialResult);
                        Log.i(TAG, "check ok channel=" + officialResult.channelLabel + " force=" + force
                                + " local=" + local + " remote=" + officialResult.remoteVersion
                                + " hasUpdate=true sha256=" + (officialResult.sha256 != null));
                        succeeded = true;
                        post(() -> callback.onResult(officialResult, null));
                        return;
                    }
                    official = officialResult;
                    Log.i(TAG, "official up to date local=" + local
                            + " remote=" + officialResult.remoteVersion);
                } catch (Exception error) {
                    String reason = describe(error);
                    failures.add("官方=" + reason);
                    Log.w(TAG, "official check failed: " + reason);
                }
            }
            UpdateVersion.Channel[] channels = UpdateVersion.preferMirrors(
                    UpdateVersion.channels(OWNER, REPO, mirror));
            // 两轮：先用「系统 DNS + DoH 兜底」直连（最快、最常见），全挂了再用 App 自己的
            // 网络栈（带用户的 DoH / 代理规则）兜底 —— 有些网络只有后者能出去。
            // r83：车机实测系统 DNS 对 github.com 与镜像全返回 UnknownHostException，
            // 所以第一轮客户端必须带 DoH 兜底，否则两轮都在解析阶段就失败。
            boolean githubLatest = false;
            for (int round = 0; round < 2 && !githubLatest; round++) {
                boolean plain = round == 0;
                for (UpdateVersion.Channel channel : channels) {
                    try {
                        Info info = query(channel, local, plain);
                        if (!info.hasUpdate && official != null) {
                            // Legacy official channel remains disabled; R2 already returned above.
                            githubLatest = true;
                            break;
                        }
                        remember(info);
                        Log.i(TAG, "check ok channel=" + channel.label
                                + (plain ? "(系统DNS)" : "(应用网络)") + " force=" + force
                                + " local=" + local + " remote=" + info.remoteVersion
                                + " hasUpdate=" + info.hasUpdate);
                        succeeded = true;
                        post(() -> callback.onResult(info, null));
                        return;
                    } catch (Exception error) {
                        String reason = error.getClass().getSimpleName()
                                + (error.getMessage() == null ? "" : (": " + error.getMessage()));
                        failures.add(channel.label + (plain ? "" : "/app") + "=" + reason);
                        Log.w(TAG, "check failed channel=" + channel.label
                                + (plain ? "(系统DNS)" : "(应用网络)") + " : " + reason);
                    }
                }
            }
            if (OFFICIAL_CHANNEL_ENABLED) {
                // ③ 官方通道再试一次：冷启动/刚联网时系统 DNS 往往要好几秒才通（实测 MuMu 首次
                //    所有域名全超时、十几秒后同一域名秒回），一次失败不代表官方不可达。此时
                //    DNS 已热，再给官方一次机会，别把「有新版」误报成「已是最新」。
                if (official == null) {
                    try {
                        final Info retry = queryOfficial(local);
                        if (retry.hasUpdate) {
                            remember(retry);
                            Log.i(TAG, "check ok channel=" + retry.channelLabel + "(retry) force=" + force
                                    + " local=" + local + " remote=" + retry.remoteVersion
                                    + " hasUpdate=true sha256=" + (retry.sha256 != null));
                            succeeded = true;
                            post(() -> callback.onResult(retry, null));
                            return;
                        }
                        official = retry;
                        Log.i(TAG, "official retry up to date local=" + local
                                + " remote=" + retry.remoteVersion);
                    } catch (Exception error) {
                        Log.w(TAG, "official retry failed: " + describe(error));
                    }
                }
                final Info officialFinal = official;
                if (officialFinal != null) {
                    remember(officialFinal);
                    Log.i(TAG, "check ok channel=" + officialFinal.channelLabel + " local=" + local
                            + " remote=" + officialFinal.remoteVersion + " hasUpdate=false");
                    succeeded = true;
                    post(() -> callback.onResult(officialFinal, null));
                    return;
                }
            }
            Log.w(TAG, "check failed on every channel: " + failures);
            String message = failures.isEmpty()
                    ? "没有可用的更新通道"
                    : "更新检查失败（" + failures.size() + " 次尝试都不可达）：" + failures.get(0);
            post(() -> callback.onResult(null, message));
            } finally {
                if (!force) {
                    if (!succeeded) {
                        sLastAutoCheckFailureMs = System.currentTimeMillis();
                    }
                    sAutoCheckInFlight.set(false);
                }
            }
        });
    }

    /** 官方清单地址（发布脚本生成，更新器轮询它）。 */
    public static String officialManifestUrl() {
        return OFFICIAL_BASE + OFFICIAL_SOFTWARE + "/latest.json";
    }

    private static final class ManifestClient {
        static final OkHttpClient R2 = PlainHttp.systemDnsWithDohFallback().newBuilder()
                .connectTimeout(4, TimeUnit.SECONDS)
                .readTimeout(5, TimeUnit.SECONDS)
                .callTimeout(7, TimeUnit.SECONDS)
                .build();
        static final OkHttpClient ALIYUN = new OkHttpClient.Builder()
                .proxy(Proxy.NO_PROXY)
                .protocols(Collections.singletonList(Protocol.HTTP_1_1))
                .connectTimeout(4, TimeUnit.SECONDS)
                .readTimeout(5, TimeUnit.SECONDS)
                .callTimeout(6, TimeUnit.SECONDS)
                .build();
    }

    /** 并发请求 R2 与国内阿里云清单镜像；任一先返回权威清单即可快速收口，两边都挂才进 GitHub 兜底。 */
    private static Info queryPrimaryManifestDual(String local, List<String> failures) {
        Future<Info> r2Future = POOL.submit(() -> queryR2(local));
        Future<Info> aliyunFuture = POOL.submit(() -> queryAliyunManifest(local));
        CompletionService<Object[]> cs = new ExecutorCompletionService<>(POOL);
        cs.submit(() -> {
            try { return new Object[]{"R2", r2Future.get(), null}; }
            catch (Exception e) { return new Object[]{"R2", null, unwrapExecution(e)}; }
        });
        cs.submit(() -> {
            try { return new Object[]{"Aliyun", aliyunFuture.get(), null}; }
            catch (Exception e) { return new Object[]{"Aliyun", null, unwrapExecution(e)}; }
        });
        Info aliyunResult = null;
        Info r2Result = null;
        try {
            for (int i = 0; i < 2; i++) {
                long waitMs = (i == 1 && aliyunResult != null) ? R2_CATCHUP_WAIT_MS : 8000L;
                Future<Object[]> done = cs.poll(waitMs, TimeUnit.MILLISECONDS);
                if (done == null) break;
                Object[] row = done.get();
                String source = (String) row[0];
                Info info = (Info) row[1];
                Throwable err = (Throwable) row[2];
                if (err != null) {
                    String reason = describe(err);
                    failures.add(source + "=" + reason);
                    Log.w(TAG, source.toLowerCase(Locale.ROOT) + " manifest failed: " + reason);
                    if (aliyunResult != null) return aliyunResult;
                    continue;
                }
                if ("R2".equals(source)) {
                    r2Result = info;
                    Log.i(TAG, "r2 manifest ok local=" + local + " remote=" + info.remoteVersion
                            + " hasUpdate=" + info.hasUpdate + " size=" + info.apkSize
                            + " sha256=" + shortSha(info.sha256));
                    if (aliyunResult != null
                            && UpdateVersion.compareVersions(aliyunResult.remoteVersion, r2Result.remoteVersion) > 0) {
                        return aliyunResult;
                    }
                    return r2Result;
                } else {
                    aliyunResult = info;
                    Log.i(TAG, "aliyun manifest ok local=" + local + " remote=" + info.remoteVersion
                            + " hasUpdate=" + info.hasUpdate + " size=" + info.apkSize
                            + " sha256=" + shortSha(info.sha256));
                    if (info.hasUpdate) {
                        return info;
                    }
                }
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (Exception ignored) {
        } finally {
            r2Future.cancel(true);
            aliyunFuture.cancel(true);
        }
        return r2Result != null ? r2Result : aliyunResult;
    }

    private static Throwable unwrapExecution(Exception error) {
        if (error instanceof java.util.concurrent.ExecutionException && error.getCause() != null) {
            return error.getCause();
        }
        return error;
    }

    private static Info parseR2ManifestBody(String body, String local, String channelLabel, String manifestUrl)
            throws IOException {
        R2Manifest manifest = R2Manifest.parse(body, R2_BASE);
        boolean hasUpdate = UpdateVersion.hasUpdate(local, manifest.version);
        if (hasUpdate && (manifest.sha256 == null || manifest.size <= 0)) {
            throw new IOException("更新清单不完整");
        }
        if (hasUpdate && (manifest.apkUrl == null || manifest.apkUrl.length() == 0)) {
            throw new IOException(channelLabel + " 清单 " + manifest.version + " 没有下载地址");
        }
        return new Info(manifest.version, hasUpdate, local, manifest.version, manifest.notes,
                manifest.apkUrl, manifest.apkUrl, lastPathSegment(manifest.apkUrl),
                manifest.size, channelLabel, manifestUrl, manifest.sha256);
    }

    /**
     * 读 R2 的 {@code <project>/latest.json}（主通道）。
     *
     * <p>用带 DoH 兜底的客户端：车机上系统 DNS 对公网域名整体失败过（实测
     * {@code UnknownHostException}），R2 域名同样会中招，这里不能只靠系统解析。
     * 读到的 APK 地址必须是 https + {@link R2Manifest#ALLOWED_HOST}，否则整份清单按
     * 不可用处理 —— 发布清单被篡改也进不了任意下载源。</p>
     */
    private static Info queryR2(String local) throws Exception {
        Request request = new Request.Builder()
                .url(R2_MANIFEST)
                .header("Accept", "application/json")
                .header("Cache-Control", "no-cache")
                .header("User-Agent", "TVBox-Car/" + local)
                .build();
        String body;
        try (Response response = ManifestClient.R2.newCall(request).execute()) {
            ResponseBody responseBody = response.body();
            body = responseBody == null ? "" : responseBody.string();
            if (!response.isSuccessful()) throw new IOException("HTTP " + response.code());
        }
        return parseR2ManifestBody(body, local, "R2", R2_MANIFEST);
    }

    /** 读阿里云国内直连清单镜像（与 R2 相同 schema、相同严格 HTTPS 白名单与 SHA-256 校验）。 */
    private static Info queryAliyunManifest(String local) throws Exception {
        Request request = new Request.Builder()
                .url(ALIYUN_RELEASE_MANIFEST)
                .header("Accept", "application/json")
                .header("Cache-Control", "no-cache")
                .header("User-Agent", "TVBox-Car/" + local)
                .build();
        String body;
        try (Response response = ManifestClient.ALIYUN.newCall(request).execute()) {
            ResponseBody responseBody = response.body();
            body = responseBody == null ? "" : responseBody.string();
            if (!response.isSuccessful()) throw new IOException("HTTP " + response.code());
        }
        return parseR2ManifestBody(body, local, "国内镜像", ALIYUN_RELEASE_MANIFEST);
    }

    /** APK 文件名（用于下载落盘命名）；取不到时返回 null，由调用方兜底。 */
    private static String lastPathSegment(String url) {
        if (url == null) return null;
        int cut = url.lastIndexOf('/');
        String name = cut >= 0 ? url.substring(cut + 1) : url;
        int query = name.indexOf('?');
        if (query >= 0) name = name.substring(0, query);
        return name.length() == 0 ? null : name;
    }

    /** 日志用的短 sha（前 12 位）。 */
    private static String shortSha(String sha) {
        if (sha == null || sha.length() == 0) return "-";
        return sha.length() <= 12 ? sha : sha.substring(0, 12) + "…";
    }

    /**
     * 查官方清单：先系统 DNS，再 App 网络栈（有些网络只有后者能出去）。
     *
     * <p>不能复用 GitHub 那套 gh 镜像前缀：那些镜像只代理 github.com / api.github.com，
     * 套到 dl.z736.vip 上必然 404。</p>
     */
    private static Info queryOfficial(String local) throws Exception {
        Exception last = null;
        for (int round = 0; round < 2; round++) {
            boolean plain = round == 0;
            OkHttpClient client = plain ? PlainHttp.systemDnsWithDohFallback()
                    : PlainHttp.withDnsTimeout(OkHttp.client(TIMEOUT_MS));
            try {
                return queryOfficialOnce(client, local, plain);
            } catch (Exception error) {
                last = error;
                Log.w(TAG, "official " + (plain ? "system-dns" : "app-stack")
                        + " failed: " + describe(error));
            }
        }
        throw last == null ? new IOException("官方清单不可用") : last;
    }

    private static Info queryOfficialOnce(OkHttpClient client, String local, boolean plain) throws Exception {
        Request request = new Request.Builder()
                .url(officialManifestUrl())
                .header("Accept", "application/json")
                .header("User-Agent", "TVBox-Car/" + local)
                .header("Cache-Control", "no-cache")
                .build();
        String body;
        try (Response response = client.newCall(request).execute()) {
            ResponseBody responseBody = response.body();
            body = responseBody == null ? "" : responseBody.string();
            if (!response.isSuccessful()) throw new IOException("HTTP " + response.code());
        }
        OfficialManifest manifest = OfficialManifest.parse(body, OFFICIAL_BASE);
        boolean hasUpdate = UpdateVersion.hasUpdate(local, manifest.version);
        String tag = manifest.version.startsWith("v") ? manifest.version : "v" + manifest.version;
        if (hasUpdate && (manifest.apkUrl == null || manifest.apkUrl.length() == 0)) {
            throw new IOException("官方清单 " + manifest.version + " 没有下载地址");
        }
        String label = plain ? "官方(阿里云)" : "官方(应用网络)";
        return new Info(tag, hasUpdate, local, manifest.version,
                manifest.notes == null ? "" : manifest.notes.trim(),
                manifest.apkUrl, manifest.apkUrl, manifest.apkName, manifest.apkSize, label,
                OFFICIAL_BASE + OFFICIAL_SOFTWARE + "/", manifest.sha256);
    }

    private static Info query(UpdateVersion.Channel channel, String local, boolean plain) throws Exception {
        if (channel.web) {
            // Web 通道：不查 JSON API，靠 releases/latest 的 302 解析 tag。
            return queryWeb(channel, local, plain);
        }
        OkHttpClient client = client(plain);
        Request request = new Request.Builder()
                .url(channel.apiUrl)
                .header("Accept", "application/vnd.github+json")
                .header("User-Agent", "TVBox-Car/" + local)
                .build();
        String body;
        try (Response response = client.newCall(request).execute()) {
            ResponseBody responseBody = response.body();
            body = responseBody == null ? "" : responseBody.string();
            if (!response.isSuccessful()) {
                throw new IOException("HTTP " + response.code());
            }
        }
        JSONObject json = new JSONObject(body);
        if (json.optBoolean("draft", false) || json.optBoolean("prerelease", false)) {
            // 预发布/草稿不作为更新来源，避免把测试包推给用户
            return new Info(json.optString("tag_name"), false, local, local, "", null, null, null, 0,
                    channel.label, null, null);
        }
        // 只用 tag 判版本：Release 标题里可能顺带提到别的 rNN（例如「修 r48 的问题」），
        // 拿标题参与比较会解析出错误的迭代号。
        String tag = json.optString("tag_name", "");
        String remoteVersion = tag;
        String notes = UpdateVersion.cleanNotes(json.optString("body", ""), 2000);
        JSONArray assets = json.optJSONArray("assets");
        int count = assets == null ? 0 : assets.length();
        String[] names = new String[count];
        long[] sizes = new long[count];
        String[] urls = new String[count];
        for (int i = 0; i < count; i++) {
            JSONObject asset = assets.getJSONObject(i);
            names[i] = asset.optString("name", "");
            sizes[i] = asset.optLong("size", 0L);
            urls[i] = asset.optString("browser_download_url", "");
        }
        int picked = UpdateVersion.pickApk(names, sizes);
        String apkName = picked >= 0 ? names[picked] : null;
        String apkUrlRaw = picked >= 0 ? urls[picked] : null;
        String digest = null;
        if (picked >= 0) {
            if (!ReleaseAsset.matches(apkUrlRaw, OWNER, REPO, tag, apkName)) throw new IOException("安装包地址无效");
            JSONObject selected = assets.getJSONObject(picked);
            if (!selected.isNull("digest")) digest = ReleaseAsset.githubDigest(selected.optString("digest", ""));
        }
        String apkUrl = apkUrlRaw == null ? null : channel.apply(apkUrlRaw);
        long apkSize = picked >= 0 ? sizes[picked] : 0L;
        boolean hasUpdate = UpdateVersion.hasUpdate(local, remoteVersion);
        String releasePage = "https://github.com/" + OWNER + "/" + REPO + "/releases/tag/" + tag;
        if (hasUpdate && apkUrl == null) {
            throw new IOException("Release " + tag + " 没有可用的 APK 资产");
        }
        return new Info(tag, hasUpdate, local, remoteVersion, notes, apkUrl, apkUrlRaw, apkName, apkSize,
                channel.label, releasePage, digest);
    }

    /**
     * Web 通道：GET {@code releases/latest}（不跟随重定向），从 302 Location 解析最新 tag。
     *
     * <p>为什么绕这一道：车机网络下 api.github.com 和多数镜像的 API 前缀都不通
     * （gh-proxy 系镜像只代理 github.com 域名），但 {@code github.com/.../releases/latest}
     * 会 302 到 {@code /releases/tag/<tag>} —— 代理了 github.com 的镜像几乎都活着。
     * 拿到 tag 后按本仓库资产命名规范反推 APK 文件名；下载端有「内容过小/包名校验」兜底，
     * 推测的文件名不对只会 404 换通道，不会装错包。</p>
     */
    private static Info queryWeb(UpdateVersion.Channel channel, String local, boolean plain) throws Exception {
        OkHttpClient client = plain
                ? PlainHttp.systemDnsNoRedirectWithDohFallback()
                : AppStackClient.NO_REDIRECT;
        Request request = new Request.Builder()
                .url(channel.apiUrl)
                .header("User-Agent", "TVBox-Car/" + local)
                .build();
        String location = null;
        try (Response response = client.newCall(request).execute()) {
            location = response.header("Location");
            Log.i(TAG, "web probe " + channel.label + " code=" + response.code() + " location=" + location);
            if (location == null || location.length() == 0) {
                // 有的镜像直接跟随重定向返回 200 页面：从 HTML 里挖 tag
                ResponseBody body = response.body();
                if (response.code() == 200 && body != null) {
                    location = extractTagFromHtml(body.string());
                }
            }
        }
        String tag = UpdateVersion.tagFromRedirect(location);
        if (tag == null || tag.length() == 0) {
            throw new IOException("releases/latest 未返回 tag（location=" + location + "）");
        }
        boolean hasUpdate = UpdateVersion.hasUpdate(local, tag);
        String[] names = UpdateVersion.assetNamesForTag(tag);
        String apkName = names.length > 0 ? names[0] : null;
        String apkUrlRaw = apkName == null ? null
                : "https://github.com/" + OWNER + "/" + REPO + "/releases/download/" + tag + "/" + apkName;
        String apkUrl = apkUrlRaw == null ? null : channel.apply(apkUrlRaw);
        String releasePage = "https://github.com/" + OWNER + "/" + REPO + "/releases/tag/" + tag;
        return new Info(tag, hasUpdate, local, tag, "", apkUrl, apkUrlRaw, apkName, 0L,
                channel.label, releasePage, null);
    }

    /** 从 releases/latest 的 HTML 里挖第一个 {@code /releases/tag/<tag>}（镜像跟随重定向时的兜底）。 */
    private static String extractTagFromHtml(String html) {
        if (html == null || html.length() == 0) return null;
        java.util.regex.Matcher matcher =
                java.util.regex.Pattern.compile("/releases/tag/([A-Za-z0-9._\\-]+)").matcher(html);
        return matcher.find() ? matcher.group(1) : null;
    }

    // ---------------- 下载 ----------------

    public static Task download(final Context context, final Info info, final DownloadCallback callback) {
        final Task task = new Task();
        final Context appContext = context.getApplicationContext();
        if (info == null || (info.apkUrl == null && info.apkUrlRaw == null)) {
            post(() -> callback.onError("没有可下载的安装包"));
            return task;
        }
        DOWNLOAD_POOL.execute(() -> {
            File target = apkFile(appContext, info);
            File partial = new File(target.getAbsolutePath() + ".part");
            String[] candidates = expandDownloadCandidates(info, GitHubCdn.shared());
            if (task.isCancelled()) {
                post(() -> callback.onError("已取消下载（已下载部分保留，可继续）"));
                return;
            }
            // 先并发实测各候选真实吞吐（R2 + 全部 GitHub 国内镜像 + 直连），把真正跑得动的最快节点排到前面。
            candidates = orderByProbe(candidates);
            if (candidates.length > 0) info.apkUrl = candidates[0];
            Log.i(TAG, "download start size=" + info.apkSize + " -> " + target
                    + " candidates=" + candidates.length + " first=" + (candidates.length > 0 ? candidates[0] : "-"));
            delete(target);
            List<String> failures = new ArrayList<>();
            // 若上一次下载已完成全部字节但中断在重命名/校验前，直接进入收口校验，避免 break 跳过 onDone()。
            if (info.apkSize > 0 && partial.exists() && partial.length() >= info.apkSize) {
                if (partial.length() > info.apkSize) {
                    Log.w(TAG, "partial oversized len=" + partial.length() + " expected=" + info.apkSize + ", reset");
                    delete(partial);
                } else {
                    try {
                        if (finalizePartialApk(appContext, partial, target, info, callback, true)) {
                            return;
                        }
                    } catch (Exception error) {
                        String message = error.getClass().getSimpleName()
                                + (error.getMessage() == null ? "" : (": " + error.getMessage()));
                        failures.add(message);
                        Log.w(TAG, "finalize complete partial failed: " + message);
                        delete(partial);
                    }
                }
            }
            // 多轮：弱网下单个地址断流很常见，第二轮会把没下完的部分用 Range 续上，
            // 而不是像以前那样一失败就删掉重下 50 MB。
            for (int pass = 0; pass < DOWNLOAD_PASSES; pass++) {
                for (int i = 0; i < candidates.length; i++) {
                    String url = candidates[i];
                    if (task.isCancelled()) {
                        post(() -> callback.onError("已取消下载（已下载部分保留，可继续）"));
                        return;
                    }
                    long already = partial.exists() ? partial.length() : 0L;
                    if (info.apkSize > 0 && already > info.apkSize) {
                        delete(partial);
                        already = 0L;
                    }
                    try {
                        if (info.apkSize <= 0 || already < info.apkSize) {
                            Log.i(TAG, "download try pass=" + (pass + 1) + " " + (i + 1) + "/" + candidates.length
                                    + " resume_from=" + already + " url=" + url);
                            transfer(task, url, partial, info, target, callback,
                                    i < candidates.length - 1 || pass < DOWNLOAD_PASSES - 1);
                        }
                        boolean hasMoreRetries = i < candidates.length - 1 || pass < DOWNLOAD_PASSES - 1;
                        if (finalizePartialApk(appContext, partial, target, info, callback, hasMoreRetries)) {
                            rewardDownloadRoute(url);
                            return;
                        }
                    } catch (Exception error) {
                        String message = error.getClass().getSimpleName()
                                + (error.getMessage() == null ? "" : (": " + error.getMessage()));
                        failures.add(message);
                        if (!task.isCancelled()) {
                            penalizeDownloadRoute(url);
                        }
                        Log.w(TAG, "download failed pass=" + (pass + 1) + " " + (i + 1) + "/" + candidates.length
                                + " kept=" + (partial.exists() ? partial.length() : 0) + " : " + message);
                    }
                }
            }
            String summary = failures.isEmpty() ? "没有可用地址" : failures.get(0);
            Log.w(TAG, "download failed on every candidate (" + failures.size() + "): " + failures
                    + " kept=" + (partial.exists() ? partial.length() : 0));
            final long kept = partial.exists() ? partial.length() : 0L;
            post(() -> callback.onError("下载失败（" + failures.size() + " 次尝试都不可用）：" + summary
                    + (kept > 0 ? "。已保留 " + (kept / 1024 / 1024) + " MB，重试会接着下。" : "")));
        });
        return task;
    }

    /**
     * 校验已落盘的 .part 文件并完成重命名、SHA-256、签名/版本校验与回调。
     * 返回 true 表示本次下载流程已终结（成功或不可恢复的校验失败）；抛出 IOException 表示可继续尝试候选源。
     */
    private static boolean finalizePartialApk(Context appContext, File partial, File target,
                                              Info info, DownloadCallback callback,
                                              boolean hasMoreRetries) throws IOException {
        long partialBytes = partial.exists() ? partial.length() : 0L;
        if (info.apkSize > 0 && partialBytes < info.apkSize) {
            throw new IOException("下载未完成（" + partialBytes + "/" + info.apkSize + " 字节）");
        }
        if (info.apkSize > 0 && partialBytes > info.apkSize) {
            delete(partial);
            throw new IOException("安装包大小不匹配，已重置下载");
        }
        if (partialBytes < MIN_APK_BYTES) {
            delete(partial);
            throw new IOException("内容过小（" + partialBytes + " 字节），可能是错误页");
        }
        if (!partial.renameTo(target)) {
            throw new IOException("无法重命名到 " + target.getName());
        }
        post(() -> callback.onProgress(target.length(), target.length()));
        if (info.sha256 != null && info.sha256.length() == 64) {
            String actual = sha256(target);
            if (!actual.equalsIgnoreCase(info.sha256)) {
                delete(target);
                delete(partial);
                Log.w(TAG, "sha256 mismatch expected=" + info.sha256
                        + " actual=" + actual);
                if (hasMoreRetries) {
                    throw new IOException("安装包校验失败（SHA-256 不一致），将重新下载");
                }
                post(() -> callback.onError("安装包校验失败（SHA-256 不一致），已删除，请重试"));
                return true;
            }
            Log.i(TAG, "sha256 ok " + actual);
        }
        String problem = verify(appContext, target);
        if (problem != null) {
            delete(target);
            // 连半成品一起删：包名/签名/版本对不上时，续传也补不回来。
            delete(partial);
            Log.w(TAG, "verify failed: " + problem);
            post(() -> callback.onError(problem));
            return true;
        }
        post(() -> callback.onDone(target));
        return true;
    }

    /**
     * 是否属于「可信直连发布源」：官方旧域名，或 R2 分发域名。
     *
     * <p>这类地址不能套 gh 镜像前缀（镜像只代理 github.com，套上去必然 404），
     * 也不能被替换成任何第三方主机 —— R2 侧还会再校验一次 https + 主机名白名单。</p>
     */
    private static boolean isOfficialUrl(String url) {
        if (url == null) return false;
        String lower = url.toLowerCase(Locale.ROOT);
        return lower.contains("://" + OFFICIAL_HOST + "/")
                || lower.contains("://" + R2_HOST + "/");
    }
    /** 流式计算文件 SHA-256（大写十六进制），用于比对官方清单。 */
    private static String sha256(File file) throws IOException {
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (Exception error) {
            throw new IOException("SHA-256 不可用");
        }
        try (InputStream in = new java.io.FileInputStream(file)) {
            byte[] buffer = new byte[128 * 1024];
            int read;
            while ((read = in.read(buffer)) > 0) digest.update(buffer, 0, read);
        }
        byte[] hash = digest.digest();
        StringBuilder builder = new StringBuilder(64);
        for (byte value : hash) builder.append(String.format("%02X", value));
        return builder.toString();
    }

    /** 把资产地址前缀拆出来，供下载候选排序用。 */
    private static String prefixOf(String urlWithPrefix, String rawUrl) {
        if (urlWithPrefix == null || rawUrl == null) return "";
        if (!urlWithPrefix.endsWith(rawUrl)) return "";
        String prefix = urlWithPrefix.substring(0, urlWithPrefix.length() - rawUrl.length());
        return prefix;
    }

    /**
     * 候选地址探测：GitHub 资产域名在部分车机网络下能解析却拿不到首字节，
     * 而同一资产的 gh 镜像 1–2 秒就能回 206。下载前先短超时并发探测，
     * 把「确实能拿到 APK 字节」的地址排到前面，避免用户长时间停在 0%。
     */
    /**
     * 展开全部可实测的 HTTPS 下载候选：R2 主源 + 配对的 GitHub Release 全部可用镜像节点 + 直连兜底。
     * 所有地址最终都指向同一份签名 APK，支持跨通道 Range 断点续传与 SHA-256 / 证书校验。
     */
    public static String[] expandDownloadCandidates(Info info, GitHubCdn cdn) {
        if (info == null) return new String[0];
        return UpdateVersion.expandDownloadCandidates(OWNER, REPO, R2_BASE, R2_PROJECT,
                info.apkUrl, info.apkUrlRaw, info.apkName, info.remoteVersion, info.tag, cdn);
    }

    private static void penalizeDownloadRoute(String url) {
        String host = GitHubCdn.hostOf(url);
        String origin = GitHubCdn.canonical(url);
        if (host != null && origin != null && GitHubCdn.node(host) != null) {
            GitHubCdn.shared().failure(host, origin, 0, false);
            Log.w(TAG, "penalized slow/failed mirror node=" + host);
        }
    }

    private static void rewardDownloadRoute(String url) {
        String host = GitHubCdn.hostOf(url);
        String origin = GitHubCdn.canonical(url);
        if (host != null && origin != null && GitHubCdn.node(host) != null) {
            GitHubCdn.shared().success(host, origin);
        }
    }

    private static final int PROBE_CONNECT_TIMEOUT_MS = 4000;
    private static final int PROBE_READ_TIMEOUT_MS = 5000;
    private static final int PROBE_CALL_TIMEOUT_MS = 7000;
    private static final int PROBE_PARALLEL = 9;
    private static final int PROBE_MAX_CANDIDATES = 9;
    /** 探测读满 128 KB 计算真实吞吐，避开“仅回 200 头 / 前 1 KB 快后面卡死”的假活节点。 */
    private static final int PROBE_BYTES = 128 * 1024;
    /** 已有至少 2 个 >= 200 KB/s 的可用节点且已等满 2.5s 时立即提前结束探测，避免空等死节点超时。 */
    private static final long PROBE_EARLY_DONE_MIN_MS = 2500L;
    private static final int PROBE_FAST_KBPS = 200;

    private static final OkHttpClient PROBE_CLIENT = PlainHttp.systemDnsWithDohFallback().newBuilder()
            .connectTimeout(PROBE_CONNECT_TIMEOUT_MS, java.util.concurrent.TimeUnit.MILLISECONDS)
            .readTimeout(PROBE_READ_TIMEOUT_MS, java.util.concurrent.TimeUnit.MILLISECONDS)
            .callTimeout(PROBE_CALL_TIMEOUT_MS, java.util.concurrent.TimeUnit.MILLISECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .retryOnConnectionFailure(false)
            .build();

    private static int[] probe(String url, List<okhttp3.Call> activeCalls) {
        Request request = new Request.Builder()
                .url(url)
                .header("User-Agent", "TVBox-Car/probe")
                .header("Range", "bytes=0-" + (PROBE_BYTES - 1))
                .tag(GitHubCdnInterceptor.PinnedRoute.class, GitHubCdnInterceptor.PinnedRoute.INSTANCE)
                .tag(GitHubCdnInterceptor.StreamingRequest.class, GitHubCdnInterceptor.StreamingRequest.INSTANCE)
                .build();
        long started = System.currentTimeMillis();
        okhttp3.Call call = PROBE_CLIENT.newCall(request);
        if (activeCalls != null) activeCalls.add(call);
        try (Response response = call.execute()) {
            ResponseBody body = response.body();
            if (!response.isSuccessful() || body == null) return null;
            byte[] buffer = new byte[16 * 1024];
            int total = 0;
            int first = -1;
            int second = -1;
            boolean headerChecked = false;
            int read;
            while (total < PROBE_BYTES && (read = body.byteStream().read(buffer)) > 0) {
                if (!headerChecked) {
                    if (total == 0) {
                        first = buffer[0] & 0xFF;
                        if (read > 1) {
                            second = buffer[1] & 0xFF;
                        }
                    } else if (total == 1) {
                        second = buffer[0] & 0xFF;
                    }
                    if (total + read >= 2) {
                        headerChecked = true;
                        if (first != 'P' || second != 'K') return null;
                    }
                }
                total += read;
            }
            if (!headerChecked || total <= 0) return null;
            long elapsed = Math.max(1L, System.currentTimeMillis() - started);
            int kbps = (int) (total * 1000L / elapsed / 1024L);
            return new int[]{(int) elapsed, kbps};
        } catch (Exception error) {
            return null;
        } finally {
            if (activeCalls != null) activeCalls.remove(call);
        }
    }

    private static final int DIRECT_OVERRIDE_FACTOR = 3;

    static String[] orderByProbe(String[] candidates) {
        if (candidates == null || candidates.length <= 1) return candidates;
        int limit = Math.min(candidates.length, PROBE_MAX_CANDIDATES);
        ExecutorService pool = Executors.newFixedThreadPool(Math.min(PROBE_PARALLEL, limit));
        CompletionService<int[]> cs = new ExecutorCompletionService<>(pool);
        List<okhttp3.Call> activeCalls = Collections.synchronizedList(new ArrayList<>(limit));
        long startedAt = System.currentTimeMillis();
        long deadline = startedAt + PROBE_CALL_TIMEOUT_MS + 1000L;
        try {
            for (int i = 0; i < limit; i++) {
                final int index = i;
                cs.submit(() -> {
                    int[] measured = probe(candidates[index], activeCalls);
                    return measured == null ? null : new int[]{index, measured[0], measured[1]};
                });
            }
            List<int[]> measured = new ArrayList<>();
            int fastCount = 0;
            for (int completed = 0; completed < limit; completed++) {
                long remaining = deadline - System.currentTimeMillis();
                if (remaining <= 0) break;
                if (fastCount >= 2 && System.currentTimeMillis() - startedAt >= PROBE_EARLY_DONE_MIN_MS) {
                    break;
                }
                long pollMs = (fastCount >= 2)
                        ? Math.max(1L, Math.min(remaining, PROBE_EARLY_DONE_MIN_MS - (System.currentTimeMillis() - startedAt)))
                        : remaining;
                try {
                    Future<int[]> future = cs.poll(pollMs, TimeUnit.MILLISECONDS);
                    if (future == null) {
                        if (fastCount >= 2) break;
                        continue;
                    }
                    int[] result = future.get();
                    if (result != null) {
                        measured.add(result);
                        if (result[2] >= PROBE_FAST_KBPS) fastCount++;
                    }
                } catch (Exception ignored) {
                }
            }
            int bestMirrorKbps = 0;
            for (int[] item : measured) {
                if (!isDirectGithubUrl(candidates[item[0]])) {
                    bestMirrorKbps = Math.max(bestMirrorKbps, item[2]);
                }
            }
            List<int[]> rankable = new ArrayList<>();
            List<String> fallback = new ArrayList<>();
            for (int[] item : measured) {
                boolean direct = isDirectGithubUrl(candidates[item[0]]);
                if (direct && bestMirrorKbps > 0
                        && item[2] < bestMirrorKbps * DIRECT_OVERRIDE_FACTOR) {
                    fallback.add(candidates[item[0]]);
                } else {
                    rankable.add(item);
                }
            }
            rankable.sort((left, right) -> {
                if (left[2] != right[2]) return right[2] - left[2];
                return left[1] - right[1];
            });
            List<String> ordered = new ArrayList<>();
            boolean[] used = new boolean[candidates.length];
            for (int[] item : rankable) {
                ordered.add(candidates[item[0]]);
                used[item[0]] = true;
            }
            ordered.addAll(fallback);
            for (int i = 0; i < candidates.length; i++) {
                if (!used[i] && !ordered.contains(candidates[i])) ordered.add(candidates[i]);
            }
            if (!ordered.isEmpty()) {
                int first = rankable.isEmpty() ? -1 : rankable.get(0)[2];
                Log.i(TAG, "probe ok first=" + ordered.get(0) + " measured=" + measured.size()
                        + " best_kbps=" + first + " best_mirror_kbps=" + bestMirrorKbps
                        + " elapsedMs=" + (System.currentTimeMillis() - startedAt)
                        + " fallback=" + fallback.size() + "/" + limit);
            } else {
                Log.w(TAG, "probe found no reachable candidate, keeping original order");
            }
            return ordered.toArray(new String[0]);
        } finally {
            synchronized (activeCalls) {
                for (okhttp3.Call c : activeCalls) {
                    try { c.cancel(); } catch (Throwable ignored) {}
                }
            }
            pool.shutdownNow();
        }
    }

    /** 直连 GitHub 资产地址（未套镜像前缀）。 */
    private static boolean isDirectGithubUrl(String url) {
        return url != null && (url.startsWith("https://github.com/")
                || url.startsWith("http://github.com/"));
    }

    /** 更新弹窗复制链接前调用：返回当前网络下确实可下载的地址。 */
    public interface UrlCallback {
        void onUrl(String url);
    }

    public static void resolveDownloadUrl(final Info info, final UrlCallback callback) {
        if (info == null) {
            post(() -> callback.onUrl(null));
            return;
        }
        POOL.execute(() -> {
            String raw = info.apkUrlRaw != null ? info.apkUrlRaw : info.apkUrl;
            String best = null;
            String[] candidates = expandDownloadCandidates(info, GitHubCdn.shared());
            if (candidates.length > 0) {
                String[] ordered = orderByProbe(candidates);
                if (ordered.length > 0) best = ordered[0];
            }
            if (best == null) best = raw;
            final String result = best != null ? best : info.releasePage;
            post(() -> callback.onUrl(result));
        });
    }

    /** 整份清单最多跑几轮（第二轮靠 Range 续传补齐断流的部分）。 */
    private static final int DOWNLOAD_PASSES = 2;

    // 慢速切换：GitHub 资产域名常被限速到几十 KB/s，而它「不报错」，用户只会看着进度条
    // 十几分钟不动。所以前几个候选若在观察窗内太慢就主动放弃，把机会给镜像。
    private static final long EARLY_STALL_WINDOW_MS = 10000L;
    private static final long EARLY_STALL_MIN_BYTES = 128 * 1024L;
    private static final long SLOW_WINDOW_MS = 20000L;
    // 观察窗内至少要拿到总大小的这个比例（约 50 KB/s @50MB），否则判定为慢速。
    // 车机走 4G 常见 60~150 KB/s，阈值定高会把本来能下完的直连误杀。
    private static final double SLOW_MIN_FRACTION = 0.02;
    // 最后一个候选是兜底：允许它慢速跑完，不再放弃。
    private static final long SLOW_MIN_BYTES = 1024 * 1024L;

    /** 下载专用客户端：系统 DNS + 放宽读超时（75 秒），并允许断点续传。 */
    private static OkHttpClient downloadClient() {
        return DownloadClient.STREAMING;
    }

    private static final class DownloadClient {
        static final OkHttpClient HOLDER = PlainHttp.systemDnsWithDohFallback().newBuilder()
                // 首字节超时：直连 GitHub 资产常见「连上但永远不回数据」，
                // 75 秒读超时会让进度条长时间停在 0%。15 秒拿不到首字节就换镜像。
                .readTimeout(15, java.util.concurrent.TimeUnit.SECONDS)
                .connectTimeout(8, java.util.concurrent.TimeUnit.SECONDS)
                .retryOnConnectionFailure(true)
                .build();

        /** 镜像可用但很慢时，下载本体用长读超时，避免 15 秒首字节限制误杀大文件传输。 */
        static final OkHttpClient STREAMING = HOLDER.newBuilder()
                .readTimeout(75, java.util.concurrent.TimeUnit.SECONDS)
                .build();
    }

    /**
     * 单地址下载到 partial；取消/超时/太慢会抛异常，由调用方换下一个地址或下一轮。
     *
     * <p>已经存在的 partial 会用 {@code Range} 请求续传：服务端支持就只补缺的那段（206），
     * 不支持就整体重下（200）。这样弱网断流不用每次都丢掉已下载的几十 MB。</p>
     */
    private static void transfer(Task task, String url, File partial, Info info, File target,
                                 DownloadCallback callback, boolean allowSlowAbort) throws IOException {
        OkHttpClient client = downloadClient();
        long resumeFrom = partial.exists() ? partial.length() : 0L;
        Request.Builder builder = new Request.Builder()
                .url(url)
                .header("User-Agent", "TVBox-Car/" + info.localVersion)
                .tag(GitHubCdnInterceptor.PinnedRoute.class, GitHubCdnInterceptor.PinnedRoute.INSTANCE)
                .tag(GitHubCdnInterceptor.StreamingRequest.class, GitHubCdnInterceptor.StreamingRequest.INSTANCE);
        if (resumeFrom > 0) builder.header("Range", "bytes=" + resumeFrom + "-");
        Request request = builder.build();
        long lastPost = 0L;
        long startedAt = System.currentTimeMillis();
        okhttp3.Call call = client.newCall(request);
        task.setActiveCall(call);
        try (Response response = call.execute()) {
            ResponseBody body = response.body();
            if (response.code() == 416) {
                delete(partial);
                throw new IOException("HTTP 416 (range reset)");
            }
            if (!response.isSuccessful() || body == null) {
                throw new IOException("HTTP " + response.code());
            }
            // 206 = 服务端按 Range 补了后半段，必须校验 Content-Range 起点与 resumeFrom 一致。
            boolean append = response.code() == 206 && resumeFrom > 0;
            if (append) {
                String contentRange = response.header("Content-Range");
                String expectedPrefix = "bytes " + resumeFrom + "-";
                if (contentRange == null || !contentRange.trim().toLowerCase(Locale.ROOT).startsWith(expectedPrefix)) {
                    delete(partial);
                    throw new IOException("Range 起点不匹配（" + contentRange + "），已重置续传");
                }
            }
            long resumeDone = append ? resumeFrom : 0L;
            long contentLength = body.contentLength();
            long total = contentLength > 0 ? contentLength + resumeDone : info.apkSize;
            long slowTarget = Math.max(SLOW_MIN_BYTES, (long) (total * SLOW_MIN_FRACTION));
            long done = resumeDone;
            try (InputStream in = body.byteStream();
                 FileOutputStream out = new FileOutputStream(partial, append)) {
                byte[] buffer = new byte[64 * 1024];
                int read;
                while ((read = in.read(buffer)) > 0) {
                    if (task.isCancelled()) throw new IOException("已取消");
                    if (info.apkSize > 0 && read > info.apkSize - done) throw new IOException("安装包超过预期长度");
                    out.write(buffer, 0, read);
                    done += read;
                    long now = System.currentTimeMillis();
                    long elapsed = now - startedAt;
                    long gained = done - resumeDone;
                    // 10s 早期死流快切（<128 KB 即 ~12 KB/s）+ 20s 慢速切换；最后一个候选放行跑完。
                    if (allowSlowAbort && ((elapsed >= EARLY_STALL_WINDOW_MS && gained < EARLY_STALL_MIN_BYTES)
                            || (elapsed >= SLOW_WINDOW_MS && gained < slowTarget))) {
                        out.flush();
                        long kbps = gained * 1000L / Math.max(1L, elapsed) / 1024L;
                        throw new IOException("速度过慢（" + kbps + " KB/s，"
                                + Math.max(1, elapsed / 1000L) + " 秒仅 " + gained + " 字节）");
                    }
                    if (now - lastPost >= PROGRESS_INTERVAL_MS) {
                        lastPost = now;
                        final long posted = done;
                        final long postedTotal = total;
                        post(() -> callback.onProgress(posted, postedTotal));
                    }
                }
                out.flush();
            }
            if ((info.apkSize > 0 && done < info.apkSize)
                    || (contentLength > 0 && done < resumeDone + contentLength)) {
                throw new IOException("truncated (" + done + "/" + total + ")");
            }
        } finally {
            task.clearActiveCall(call);
        }
    }

    private static File apkFile(Context context, Info info) {
        File dir = context.getExternalFilesDir("apk");
        if (dir == null) dir = new File(context.getCacheDir(), "apk");
        if (!dir.exists() && !dir.mkdirs()) Log.w(TAG, "无法创建下载目录 " + dir);
        String rawName = info.apkName != null ? info.apkName : ("TVBox-" + info.tag + ".apk");
        String baseName = new File(rawName).getName();
        String sanitized = baseName.replaceAll("[^A-Za-z0-9._-]", "_");
        while (sanitized.startsWith(".")) sanitized = sanitized.substring(1);
        if (sanitized.isEmpty() || sanitized.contains("..")) {
            sanitized = "TVBox-update.apk";
        }
        if (!sanitized.toLowerCase(Locale.ROOT).endsWith(".apk")) sanitized = sanitized + ".apk";
        return new File(dir, sanitized);
    }

    // ---------------- 校验 ----------------

    /** 返回 null 表示可以安装；否则返回给用户看的原因。 */
    @SuppressWarnings("deprecation")
    public static String verify(Context context, File apk) {
        PackageManager pm = context.getPackageManager();
        int sigFlags = PackageManager.GET_SIGNING_CERTIFICATES;
        PackageInfo archive = pm.getPackageArchiveInfo(apk.getAbsolutePath(), sigFlags);
        if (archive == null) return "安装包无法解析，已删除下载文件";
        if (!context.getPackageName().equals(archive.packageName)) {
            return "安装包包名不匹配（" + archive.packageName + "），已删除";
        }
        PackageInfo installed;
        try {
            installed = pm.getPackageInfo(context.getPackageName(), sigFlags);
        } catch (PackageManager.NameNotFoundException error) {
            return "读取当前安装信息失败";
        }
        if (archive.versionCode <= installed.versionCode) {
            return "安装包版本（" + archive.versionCode + "）不高于当前版本（"
                    + installed.versionCode + "），已删除";
        }
        Signature[] archiveSigs = extractSignatures(archive);
        if (archiveSigs == null || archiveSigs.length == 0) {
            PackageInfo legacyArchive = pm.getPackageArchiveInfo(apk.getAbsolutePath(), PackageManager.GET_SIGNATURES);
            archiveSigs = legacyArchive != null ? legacyArchive.signatures : null;
        }
        Signature[] installedSigs = extractSignatures(installed);
        if (installedSigs == null || installedSigs.length == 0) {
            try {
                PackageInfo legacyInstalled = pm.getPackageInfo(context.getPackageName(), PackageManager.GET_SIGNATURES);
                installedSigs = legacyInstalled != null ? legacyInstalled.signatures : null;
            } catch (PackageManager.NameNotFoundException ignored) {
            }
        }
        String archiveSign = signatureDigest(archiveSigs);
        String installedSign = signatureDigest(installedSigs);
        if (archiveSign == null || !archiveSign.equals(installedSign)) {
            return "安装包签名与当前应用不一致，无法覆盖安装，已删除";
        }
        Log.i(TAG, "verify ok package=" + archive.packageName + " versionCode=" + archive.versionCode
                + " sig=" + shortDigest(archiveSign));
        return null;
    }

    @SuppressWarnings("deprecation")
    private static Signature[] extractSignatures(PackageInfo info) {
        if (info == null) return null;
        SigningInfo signingInfo = info.signingInfo;
        if (signingInfo != null) {
            Signature[] signers = signingInfo.getApkContentsSigners();
            if (signers != null && signers.length > 0) {
                return signers;
            }
        }
        return info.signatures;
    }

    private static String signatureDigest(Signature[] signatures) {
        if (signatures == null || signatures.length != 1 || signatures[0] == null) return null;
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(signatures[0].toByteArray());
            StringBuilder builder = new StringBuilder();
            for (byte value : hash) builder.append(String.format("%02X", value));
            return builder.toString();
        } catch (Exception error) {
            return null;
        }
    }

    private static String shortDigest(String digest) {
        return digest == null || digest.length() < 16 ? digest : digest.substring(0, 16) + "…";
    }

    // ---------------- 安装 ----------------

    /** 是否需要用户去系统里打开「安装未知应用」权限。 */
    public static boolean needsInstallPermission(Context context) {
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                && !context.getPackageManager().canRequestPackageInstalls();
    }

    /** 跳到「安装未知应用」授权页。 */
    public static void openInstallPermissionSettings(Context context) {
        try {
            Intent intent = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES);
            intent.setData(Uri.parse("package:" + context.getPackageName()));
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            context.startActivity(intent);
            Log.i(TAG, "opened unknown-app-sources settings");
        } catch (Exception error) {
            Log.w(TAG, "无法打开安装权限设置: " + error);
        }
    }

    /**
     * 唤起系统安装器。返回 false 表示缺「安装未知应用」权限（调用方应提示用户）。
     */
    public static boolean install(Context context, File apk) {
        if (apk == null || !apk.exists()) return false;
        if (needsInstallPermission(context)) {
            openInstallPermissionSettings(context);
            return false;
        }
        try {
            Uri uri = FileProvider.getUriForFile(context,
                    context.getPackageName() + ".fileprovider", apk);
            Intent intent = new Intent(Intent.ACTION_VIEW);
            intent.setDataAndType(uri, "application/vnd.android.package-archive");
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            context.startActivity(intent);
            Log.i(TAG, "install launched file=" + apk.getName() + " uri=" + uri);
            return true;
        } catch (Exception error) {
            Log.w(TAG, "install failed: " + error);
            return false;
        }
    }

    // ---------------- 小工具 ----------------
    /**
     * 两类客户端：
     * <ul>
     *   <li>{@code plain=true}：<b>系统 DNS</b> + 短超时。GitHub 域名用这一条最稳 ——
     *       App 自己的 {@link OkHttp#client} 带用户配置的 DoH/代理规则，实测会出现
     *       「系统 ping 能解析、OkHttp 却 UnknownHostException」，而且每个域名要卡 20 秒。</li>
     *   <li>{@code plain=false}：沿用 App 网络栈，给必须走 DoH/代理才能出网的网络兜底。</li>
     * </ul>
     */
    private static OkHttpClient client(boolean plain) {
        if (!plain) {
            // App 网络栈（OkDns/DoH + 用户代理规则）。同样给 DNS 加超时，
            // 某些网络下 netd 会卡满 20 秒才报 UnknownHostException。
            return AppStackClient.HOLDER;
        }
        // 系统 DNS + DoH 兜底：绕开 App 栈在部分车机上 DNS 全挂的问题，
        // 同时在「系统 DNS 整体不可用」的车机上靠 IP 直连的 DoH 解析出来。
        return PlainHttp.systemDnsWithDohFallback();
    }

    private static final class AppStackClient {
        static final OkHttpClient HOLDER = PlainHttp.withDnsTimeout(OkHttp.client(TIMEOUT_MS));
        static final OkHttpClient NO_REDIRECT = HOLDER.newBuilder()
                .followRedirects(false)
                .followSslRedirects(false)
                .build();
    }


    /** 统一异常描述，失败原因要能直接进日志和弹窗。 */
    static String describe(Throwable error) {
        if (error == null) return "未知错误";
        String message = error.getMessage();
        return error.getClass().getSimpleName() + (message == null ? "" : (": " + message));
    }

    private static void post(Runnable runnable) {
        MAIN.post(runnable);
    }

    private static void delete(File file) {
        if (file != null && file.exists() && !file.delete()) {
            Log.w(TAG, "无法删除 " + file);
        }
    }
}
