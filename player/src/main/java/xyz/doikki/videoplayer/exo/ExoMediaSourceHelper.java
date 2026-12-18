package xyz.doikki.videoplayer.exo;

import android.content.Context;
import android.net.Uri;
import android.text.TextUtils;
import android.util.Log;

import com.google.android.exoplayer2.C;
import com.google.android.exoplayer2.MediaItem;
import com.google.android.exoplayer2.database.ExoDatabaseProvider;
import com.google.android.exoplayer2.ext.rtmp.RtmpDataSourceFactory;
import com.google.android.exoplayer2.source.MediaSource;
import com.google.android.exoplayer2.source.ProgressiveMediaSource;
import com.google.android.exoplayer2.source.dash.DashMediaSource;
import com.google.android.exoplayer2.source.hls.HlsMediaSource;
import com.google.android.exoplayer2.source.rtsp.RtspMediaSource;
import com.google.android.exoplayer2.upstream.DataSource;
import com.google.android.exoplayer2.upstream.cache.Cache;
import com.google.android.exoplayer2.upstream.cache.CacheDataSource;
import com.google.android.exoplayer2.upstream.cache.LeastRecentlyUsedCacheEvictor;
import com.google.android.exoplayer2.upstream.cache.SimpleCache;

import java.io.File;
import java.util.HashMap;
import java.util.Map;

import okhttp3.OkHttpClient;

public final class ExoMediaSourceHelper {
    public static final String HEADER_FORMAT = "TVBox-Format";

    private static ExoMediaSourceHelper sInstance;

    private final Context mAppContext;
    private Cache mCache;
    private volatile OkHttpClient mClient;
    private volatile OkHttpClient mPrefetchClient;
    private volatile OkHttpClient mFallbackClient;
    private volatile OkHttpClient mFallbackPrefetchClient;
    private volatile SmartMediaDns mSmartMediaDns;
    private final Object mPrefetchLock = new Object();
    private final java.util.concurrent.ConcurrentHashMap<Object, HlsPrefetchEngine> mPrefetchEnginesByOwner =
            new java.util.concurrent.ConcurrentHashMap<>();

    private ExoMediaSourceHelper(Context context) {
        mAppContext = context.getApplicationContext();
    }

    public static ExoMediaSourceHelper getInstance(Context context) {
        if (sInstance == null) {
            synchronized (ExoMediaSourceHelper.class) {
                if (sInstance == null) {
                    sInstance = new ExoMediaSourceHelper(context);
                }
            }
        }
        return sInstance;
    }

    public void setOkClient(OkHttpClient client) {
        mClient = client;
    }

    /** Dedicated HTTP/1.1 multi-connection client for parallel HLS segment prefetching. */
    public void setPrefetchClient(OkHttpClient client) {
        mPrefetchClient = client;
    }

    /** Registers the shared SmartMediaDns so stall/refresh recovery can evict stale Fake-IP/DNS entries. */
    public void setSmartMediaDns(SmartMediaDns dns) {
        mSmartMediaDns = dns;
    }

    /**
     * Flushes dead/half-open media connections and evicts stale DNS for the given URL's host
     * (or all hosts if {@code uri} is null). Called on network timeout, stall recovery, and manual refresh.
     */
    public void onNetworkFailure(String uri) {
        String host = null;
        if (!TextUtils.isEmpty(uri)) {
            try {
                host = Uri.parse(uri).getHost();
            } catch (Throwable ignored) {}
        }
        SmartMediaDns dns = mSmartMediaDns;
        if (dns != null) {
            dns.evictHost(host);
        }
        evictClientPool(mClient);
        evictClientPool(mPrefetchClient);
        evictClientPool(mFallbackClient);
        evictClientPool(mFallbackPrefetchClient);
        Log.i("HlsPrefetch", "network recovery flush host=" + (host != null ? host : "*"));
    }

    private static void evictClientPool(OkHttpClient client) {
        if (client == null) return;
        try {
            client.connectionPool().evictAll();
        } catch (Throwable ignored) {}
    }

    /** Closes and frees the default (unowned) active HLS prefetch session. */
    public void closeActivePrefetch() {
        closeActivePrefetch(mPrefetchLock);
    }

    /** Closes and frees only the HLS prefetch session owned by {@code owner} without affecting other players. */
    public void closeActivePrefetch(Object owner) {
        Object key = owner != null ? owner : mPrefetchLock;
        HlsPrefetchEngine prev = mPrefetchEnginesByOwner.remove(key);
        if (prev != null) {
            prev.close();
        }
    }

    boolean hasDefaultPrefetch() {
        return mPrefetchEnginesByOwner.containsKey(mPrefetchLock);
    }

    public MediaSource getMediaSource(String uri) {
        return getMediaSource(mPrefetchLock, uri, null, false, inferContentType(uri, null));
    }

    public MediaSource getMediaSource(String uri, Map<String, String> headers) {
        return getMediaSource(mPrefetchLock, uri, headers, false, inferContentType(uri, headers));
    }

    public MediaSource getMediaSource(Object owner, String uri, Map<String, String> headers) {
        return getMediaSource(owner, uri, headers, false, inferContentType(uri, headers));
    }

    public MediaSource getMediaSource(String uri, boolean isCache) {
        return getMediaSource(mPrefetchLock, uri, null, isCache, inferContentType(uri, null));
    }

    public MediaSource getMediaSource(String uri, Map<String, String> headers, boolean isCache) {
        return getMediaSource(mPrefetchLock, uri, headers, isCache, inferContentType(uri, headers));
    }

    public MediaSource getHlsMediaSource(String uri, Map<String, String> headers) {
        return getMediaSource(mPrefetchLock, uri, headers, false, C.TYPE_HLS);
    }

    public MediaSource getHlsMediaSource(Object owner, String uri, Map<String, String> headers) {
        return getMediaSource(owner, uri, headers, false, C.TYPE_HLS);
    }

    private MediaSource getMediaSource(Object owner, String uri, Map<String, String> headers, boolean isCache, int contentType) {
        Object key = owner != null ? owner : mPrefetchLock;
        closeActivePrefetch(key);
        Uri contentUri = Uri.parse(uri);
        if ("rtmp".equals(contentUri.getScheme())) {
            return new ProgressiveMediaSource.Factory(new RtmpDataSourceFactory(null))
                    .createMediaSource(MediaItem.fromUri(contentUri));
        } else if ("rtsp".equals(contentUri.getScheme())) {
            return new RtspMediaSource.Factory().createMediaSource(MediaItem.fromUri(contentUri));
        }
        OkHttpDataSource.Factory httpFactory = createHttpDataSourceFactory(headers);
        DataSource.Factory baseUpstreamFactory = httpFactory;
        if (contentType == C.TYPE_HLS && isHttpScheme(contentUri)) {
            HlsPrefetchEngine engine = new HlsPrefetchEngine(
                    getOrCreatePrefetchClient(),
                    bytes -> ExoTransferSpeedTracker.get().recordBytes(bytes),
                    msg -> Log.i("HlsPrefetch", msg));
            engine.setNetworkStallListener(this::onNetworkFailure);
            HlsPrefetchEngine prev = mPrefetchEnginesByOwner.put(key, engine);
            if (prev != null && prev != engine) {
                prev.close();
            }
            String userAgent = extractUserAgent(headers);
            Map<String, String> cleanHeaders = extractRequestHeaders(headers);
            baseUpstreamFactory = new HlsPrefetchDataSource.Factory(
                    httpFactory, engine, uri, userAgent, cleanHeaders);
        }
        DataSource.Factory factory;
        if (isCache) {
            factory = getCacheDataSourceFactory(baseUpstreamFactory);
        } else {
            factory = getDataSourceFactory(baseUpstreamFactory);
        }
        switch (contentType) {
            case C.TYPE_DASH:
                return new DashMediaSource.Factory(factory).createMediaSource(MediaItem.fromUri(contentUri));
            case C.TYPE_HLS:
                return new HlsMediaSource.Factory(factory)
                        .setExtractorFactory(new ResyncHlsExtractorFactory())
                        .setLoadErrorHandlingPolicy(new HlsErrorHandlingPolicy())  // 切片快速重试并兼容TS同步异常，保留默认回退
                        .createMediaSource(MediaItem.fromUri(contentUri));
            default:
            case C.TYPE_OTHER:
                return new ProgressiveMediaSource.Factory(factory).createMediaSource(MediaItem.fromUri(contentUri));
        }
    }

    private int inferContentType(String fileName, Map<String, String> headers) {
        int formatType = inferFormatContentType(headers);
        if (formatType != C.TYPE_OTHER) {
            return formatType;
        }
        fileName = fileName.toLowerCase();
        if (fileName.contains(".mpd") || fileName.contains("type=mpd") || fileName.contains("type=dash") || fileName.contains("format=mpd") || fileName.contains("format=dash")) {
            return C.TYPE_DASH;
        } else if (isHlsUri(fileName)) {
            return C.TYPE_HLS;
        } else {
            return C.TYPE_OTHER;
        }
    }

    private int inferFormatContentType(Map<String, String> headers) {
        if (headers == null || !headers.containsKey(HEADER_FORMAT)) {
            return C.TYPE_OTHER;
        }
        String format = headers.get(HEADER_FORMAT);
        if (format == null) {
            return C.TYPE_OTHER;
        }
        format = format.trim().toLowerCase();
        if (format.equals("hls") || format.contains("mpegurl") || format.contains("m3u8")) {
            return C.TYPE_HLS;
        }
        if (format.equals("dash") || format.equals("mpd") || format.contains("dash+xml")) {
            return C.TYPE_DASH;
        }
        return C.TYPE_OTHER;
    }

    private boolean isHlsUri(String uri) {
        if (isAudioUri(uri)) {
            return false;
        }
        if (uri.contains("m3u8") || uri.contains("type=hls") || uri.contains("format=hls")) {
            return true;
        }
        Uri parsedUri = Uri.parse(uri);
        String path = parsedUri.getPath();
        if (path == null) {
            return false;
        }
        path = path.toLowerCase();
        return path.endsWith("/live.php") || path.contains("/live/");
    }

    private boolean isAudioUri(String uri) {
        Uri parsedUri = Uri.parse(uri);
        String path = parsedUri.getPath();
        if (path == null) {
            path = uri;
        }
        path = path.toLowerCase();
        return path.endsWith(".mp3")
                || path.endsWith(".m4a")
                || path.endsWith(".aac")
                || path.endsWith(".flac")
                || path.endsWith(".wav")
                || path.endsWith(".ogg")
                || path.endsWith(".opus")
                || path.endsWith(".amr");
    }

    private DataSource.Factory getCacheDataSourceFactory(DataSource.Factory upstreamFactory) {
        if (mCache == null) {
            mCache = newCache();
        }
        return new CacheDataSource.Factory()
                .setCache(mCache)
                .setUpstreamDataSourceFactory(getDataSourceFactory(upstreamFactory))
                .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR);
    }

    private Cache newCache() {
        return new SimpleCache(
                new File(externalCacheDir(), "exo-video-cache"),//缓存目录
                new LeastRecentlyUsedCacheEvictor(512 * 1024 * 1024),//缓存大小，默认512M，使用LRU算法实现
                new ExoDatabaseProvider(mAppContext));
    }

    private File externalCacheDir()
    {
        File externalCacheDir = mAppContext.getExternalCacheDir();
        if (externalCacheDir == null){
            externalCacheDir = mAppContext.getCacheDir();
        }
        return externalCacheDir;
    }
    /**
     * Returns a new DataSource factory.
     *
     * @return A new DataSource factory.
     */
    private DataSource.Factory getDataSourceFactory(DataSource.Factory upstreamFactory) {
        return new com.google.android.exoplayer2.upstream.DefaultDataSourceFactory(mAppContext, upstreamFactory);
    }

    private static boolean isHttpScheme(Uri uri) {
        if (uri == null || uri.getScheme() == null) return false;
        String s = uri.getScheme().toLowerCase();
        return "http".equals(s) || "https".equals(s);
    }

    private OkHttpClient getOrCreatePrefetchClient() {
        OkHttpClient client = mPrefetchClient;
        if (client != null) return client;
        OkHttpClient fallback = mFallbackPrefetchClient;
        if (fallback == null) {
            synchronized (this) {
                fallback = mFallbackPrefetchClient;
                if (fallback == null) {
                    okhttp3.Dispatcher dispatcher = new okhttp3.Dispatcher();
                    dispatcher.setMaxRequests(16);
                    dispatcher.setMaxRequestsPerHost(8);
                    SmartMediaDns smartDns = new SmartMediaDns(okhttp3.Dns.SYSTEM);
                    fallback = getOrCreateClient().newBuilder()
                            .protocols(java.util.Collections.singletonList(okhttp3.Protocol.HTTP_1_1))
                            .connectionPool(new okhttp3.ConnectionPool(8, 2, java.util.concurrent.TimeUnit.MINUTES))
                            .dispatcher(dispatcher)
                            .dns(smartDns)
                            .eventListenerFactory(smartDns.createEventListenerFactory())
                            .build();
                    mFallbackPrefetchClient = fallback;
                }
            }
        }
        return fallback;
    }

    private static String extractUserAgent(Map<String, String> headers) {
        if (headers == null) return null;
        for (Map.Entry<String, String> entry : headers.entrySet()) {
            if ("User-Agent".equalsIgnoreCase(entry.getKey()) && !TextUtils.isEmpty(entry.getValue())) {
                return entry.getValue().trim();
            }
        }
        return null;
    }

    private static Map<String, String> extractRequestHeaders(Map<String, String> headers) {
        Map<String, String> out = new HashMap<>();
        if (headers == null) return out;
        for (Map.Entry<String, String> entry : headers.entrySet()) {
            String key = entry.getKey();
            String value = entry.getValue();
            if (TextUtils.isEmpty(key) || TextUtils.isEmpty(value)) continue;
            if (HEADER_FORMAT.equalsIgnoreCase(key) || "User-Agent".equalsIgnoreCase(key)) continue;
            out.put(key, value.trim());
        }
        return out;
    }

    private OkHttpClient getOrCreateClient() {
        OkHttpClient client = mClient;
        if (client != null) return client;
        OkHttpClient fallback = mFallbackClient;
        if (fallback == null) {
            synchronized (this) {
                fallback = mFallbackClient;
                if (fallback == null) {
                    fallback = new OkHttpClient.Builder().build();
                    mFallbackClient = fallback;
                }
            }
        }
        return fallback;
    }

    /**
     * 为每个 MediaSource 分配独立的 OkHttpDataSource.Factory（共享底层 OkHttpClient），
     * 避免并发预加载/切线路时覆盖正在播放流的 User-Agent / Referer / Cookie 请求头。
     */
    private OkHttpDataSource.Factory createHttpDataSourceFactory(Map<String, String> headers) {
        OkHttpDataSource.Factory factory = new OkHttpDataSource.Factory(getOrCreateClient())
                .setTransferListener(ExoTransferSpeedTracker.get());
        applyHeaders(factory, headers);
        return factory;
    }

    private static void applyHeaders(OkHttpDataSource.Factory factory, Map<String, String> headers) {
        Map<String, String> requestHeaders = new HashMap<>();
        String userAgent = null;
        if (headers != null && headers.size() > 0) {
            for (Map.Entry<String, String> entry : headers.entrySet()) {
                String key = entry.getKey();
                String value = entry.getValue();
                if (TextUtils.isEmpty(key) || TextUtils.isEmpty(value)) {
                    continue;
                }
                if (HEADER_FORMAT.equalsIgnoreCase(key)) {
                    continue;
                }
                if ("User-Agent".equalsIgnoreCase(key)) {
                    userAgent = value.trim();
                } else {
                    requestHeaders.put(key, value.trim());
                }
            }
        }
        factory.setUserAgent(userAgent);
        factory.setDefaultRequestProperties(requestHeaders);
    }

    public void setCache(Cache cache) {
        this.mCache = cache;
    }
}
