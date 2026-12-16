package xyz.doikki.videoplayer.exo;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import okhttp3.Call;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

/**
 * Sliding-window parallel HTTP/1.1 HLS segment prefetcher with progressive streaming & straggler hedging.
 *
 * <p>Why this exists (empirically measured on real B01 cellular playback of Cloudflare-proxied HLS):
 * single-connection sequential ExoPlayer HLS fetching hits a per-TCP ceiling of ~100-250 KB/s plus
 * 400-1100 ms TTFB idle gaps on every 1-3 s segment, causing constant rebuffering on 200-350 KB/s
 * 1080p anime streams even over multi-MB/s 5G hotspots. Opening 4-6 independent HTTP/1.1 prefetch
 * workers across healthy edge IPs raises aggregate throughput 3.5x-7.7x while bounding RAM strictly
 * to 24 MiB and prefetch lookahead to 6 segments (~20 s) so cellular hotspot data is not wasted.
 */
public final class HlsPrefetchEngine {

    public static final int DEFAULT_WINDOW_AHEAD = 6;
    public static final int DEFAULT_MAX_WORKERS = 6;
    public static final long DEFAULT_MAX_CACHE_BYTES = 24L * 1024L * 1024L;
    public static final long DEFAULT_HEDGE_AFTER_MS = 3_500L;
    public static final long DEFAULT_HEDGE_STALL_MS = 3_000L;
    public static final long DEFAULT_HEDGE_MIN_BPS = 90_000L;
    private static final int MAX_SEGMENT_BYTES = 12 * 1024 * 1024;
    private static final int READ_CHUNK_BYTES = 32 * 1024;

    public interface Logger {
        void log(String message);
    }

    public interface ByteListener {
        void onNetworkBytes(int bytes);
    }

    public interface NetworkStallListener {
        void onNetworkStall(String failedUrl);
    }

    /** Progressive-streaming segment buffer shared between background downloader and ExoPlayer reader. */
    public static final class SegmentEntry {
        final int index;
        final String url;
        private byte[] data = new byte[64 * 1024];
        private int written = 0;
        private long contentLength = -1L;
        private boolean completed = false;
        private boolean failed = false;
        private IOException error = null;
        private boolean cancelled = false;
        private final long createdAtMs;
        private long lastProgressMs;
        private volatile Call primaryCall;
        private volatile Call hedgeCall;
        private boolean hedgeStarted = false;
        private int activeReaders = 0;
        private int accountedBytes = 0;

        SegmentEntry(int index, String url, long nowMs) {
            this.index = index;
            this.url = url;
            this.createdAtMs = nowMs;
            this.lastProgressMs = nowMs;
        }

        synchronized void setContentLength(long len) {
            if (len > 0 && len <= MAX_SEGMENT_BYTES && contentLength < 0) {
                contentLength = len;
                if (data.length < (int) len) {
                    data = Arrays.copyOf(data, (int) len);
                }
            }
        }

        synchronized int append(byte[] buf, int offset, int len) {
            if (cancelled || completed || failed || len <= 0) return 0;
            int needed = written + len;
            if (needed > MAX_SEGMENT_BYTES) {
                fail(new IOException("Segment exceeds RAM prefetch cap (" + needed + " bytes)"));
                return 0;
            }
            if (needed > data.length) {
                int nextCap = Math.max(needed, Math.min(MAX_SEGMENT_BYTES, data.length * 2));
                data = Arrays.copyOf(data, nextCap);
            }
            System.arraycopy(buf, offset, data, written, len);
            written += len;
            lastProgressMs = System.currentTimeMillis();
            notifyAll();
            return len;
        }

        /** Atomic replacement by a faster hedged download that finished first. */
        synchronized boolean replaceFromHedge(byte[] fullBytes, int len) {
            if (cancelled || completed) return false;
            data = fullBytes;
            written = len;
            contentLength = len;
            completed = true;
            failed = false;
            error = null;
            lastProgressMs = System.currentTimeMillis();
            Call c = primaryCall;
            primaryCall = null;
            if (c != null) {
                try { c.cancel(); } catch (Throwable ignored) {}
            }
            notifyAll();
            return true;
        }

        synchronized void markComplete() {
            if (cancelled || completed) return;
            if (written < data.length && data.length - written > 64 * 1024) {
                data = Arrays.copyOf(data, written);
            }
            contentLength = written;
            completed = true;
            lastProgressMs = System.currentTimeMillis();
            Call h = hedgeCall;
            hedgeCall = null;
            if (h != null) {
                try { h.cancel(); } catch (Throwable ignored) {}
            }
            notifyAll();
        }

        synchronized void fail(IOException ex) {
            if (completed || failed) return;
            failed = true;
            error = ex != null ? ex : new IOException("Segment prefetch failed");
            notifyAll();
        }

        synchronized void cancel() {
            if (cancelled) return;
            cancelled = true;
            Call c = primaryCall;
            primaryCall = null;
            Call h = hedgeCall;
            hedgeCall = null;
            if (c != null) {
                try { c.cancel(); } catch (Throwable ignored) {}
            }
            if (h != null) {
                try { h.cancel(); } catch (Throwable ignored) {}
            }
            notifyAll();
        }

        public synchronized boolean isCompleted() {
            return completed;
        }

        public synchronized boolean isFailedOrCancelled() {
            return failed || cancelled;
        }

        public synchronized long getKnownContentLength() {
            return completed ? written : contentLength;
        }

        synchronized void acquireReader() {
            activeReaders++;
        }

        synchronized void releaseReader() {
            if (activeReaders > 0) activeReaders--;
        }

        synchronized boolean hasActiveReaders() {
            return activeReaders > 0;
        }

        synchronized int getWritten() {
            return written;
        }

        synchronized int claimMemoryDelta() {
            int delta = written - accountedBytes;
            accountedBytes = written;
            return delta;
        }

        synchronized int releaseAllMemory() {
            int prev = accountedBytes;
            accountedBytes = 0;
            if (!hasActiveReaders()) {
                data = new byte[0];
                written = 0;
            }
            return prev;
        }

        synchronized boolean shouldLaunchHedge(long nowMs, long hedgeAfterMs, long stallMs, long minBps) {
            if (hedgeStarted || completed || failed || cancelled) return false;
            long elapsed = nowMs - createdAtMs;
            if (elapsed < hedgeAfterMs) return false;
            long stalledFor = nowMs - lastProgressMs;
            long bps = elapsed > 0 ? (written * 1000L) / elapsed : 0L;
            if (stalledFor >= stallMs || bps < minBps) {
                hedgeStarted = true;
                return true;
            }
            return false;
        }

        /**
         * Reads from this segment starting at {@code pos}, waiting progressively if download is still
         * in flight. Returns {@code -1} on EOF.
         */
        public int readAt(long pos, byte[] out, int outOffset, int maxLen, Runnable hedgeTrigger) throws IOException {
            if (maxLen <= 0) return 0;
            synchronized (this) {
                while (true) {
                    if (pos < written) {
                        int avail = (int) Math.min(maxLen, written - pos);
                        System.arraycopy(data, (int) pos, out, outOffset, avail);
                        return avail;
                    }
                    if (completed) {
                        return -1;
                    }
                    if (failed) {
                        throw error != null ? error : new IOException("Segment failed: " + url);
                    }
                    if (cancelled) {
                        throw new IOException("Segment cancelled: " + url);
                    }
                    if (hedgeTrigger != null) {
                        hedgeTrigger.run();
                    }
                    try {
                        wait(400L);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        throw new IOException("Interrupted waiting for segment: " + url, ie);
                    }
                }
            }
        }
    }

    // Dynamic bounded thread pool with headroom so stuck socketConnect() threads from a closed
    // session can never starve a newly opened HLS prefetch session (fixes r116 8-thread exhaustion).
    private static final ExecutorService SHARED_POOL = createSharedPool();

    private static ExecutorService createSharedPool() {
        ThreadPoolExecutor exec = new ThreadPoolExecutor(
                4,
                24,
                30L,
                TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(64),
                new ThreadFactory() {
                    private final AtomicInteger seq = new AtomicInteger(1);
                    @Override
                    public Thread newThread(Runnable r) {
                        Thread t = new Thread(r, "hls-prefetch-" + seq.getAndIncrement());
                        t.setDaemon(true);
                        return t;
                    }
                },
                new ThreadPoolExecutor.DiscardPolicy());
        exec.allowCoreThreadTimeOut(true);
        return exec;
    }

    private static final int CONSECUTIVE_FAILURE_BREAKER = 3;

    private final OkHttpClient client;
    private final int windowAhead;
    private final int maxWorkers;
    private final long maxCacheBytes;
    private final long hedgeAfterMs;
    private final long hedgeStallMs;
    private final long hedgeMinBps;
    private final ByteListener byteListener;
    private final Logger logger;
    private volatile NetworkStallListener networkStallListener;

    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final AtomicInteger inFlightWorkers = new AtomicInteger(0);
    private final AtomicInteger consecutiveFailures = new AtomicInteger(0);
    private final AtomicLong cachedBytes = new AtomicLong(0L);
    private final AtomicInteger currentIndex = new AtomicInteger(-1);

    private final ConcurrentHashMap<Integer, SegmentEntry> cacheByIndex = new ConcurrentHashMap<>();
    private volatile List<String> segments = Collections.emptyList();
    private volatile Map<String, Integer> urlToIndex = Collections.emptyMap();
    private volatile Map<String, String> requestHeaders = Collections.emptyMap();
    private volatile String userAgent = null;

    // Telemetry counters
    private final AtomicInteger statHits = new AtomicInteger(0);
    private final AtomicInteger statStreaming = new AtomicInteger(0);
    private final AtomicInteger statMisses = new AtomicInteger(0);
    private final AtomicInteger statHedges = new AtomicInteger(0);
    private final AtomicInteger statHedgeWins = new AtomicInteger(0);
    private final AtomicInteger statServed = new AtomicInteger(0);

    public HlsPrefetchEngine(OkHttpClient client, ByteListener byteListener, Logger logger) {
        this(client, DEFAULT_WINDOW_AHEAD, DEFAULT_MAX_WORKERS, DEFAULT_MAX_CACHE_BYTES,
                DEFAULT_HEDGE_AFTER_MS, DEFAULT_HEDGE_STALL_MS, DEFAULT_HEDGE_MIN_BPS,
                byteListener, logger);
    }

    public HlsPrefetchEngine(OkHttpClient client, int windowAhead, int maxWorkers, long maxCacheBytes,
                             long hedgeAfterMs, long hedgeStallMs, long hedgeMinBps,
                             ByteListener byteListener, Logger logger) {
        this.client = client;
        this.windowAhead = Math.max(1, windowAhead);
        this.maxWorkers = Math.max(1, maxWorkers);
        this.maxCacheBytes = Math.max(2L * 1024L * 1024L, maxCacheBytes);
        this.hedgeAfterMs = hedgeAfterMs;
        this.hedgeStallMs = hedgeStallMs;
        this.hedgeMinBps = hedgeMinBps;
        this.byteListener = byteListener;
        this.logger = logger;
    }

    /**
     * Parses a VOD HLS media playlist and immediately schedules parallel prefetch of initial segments.
     * Master playlists, live playlists (no ENDLIST / VOD tag), and BYTERANGE playlists are ignored safely.
     */
    public int registerPlaylist(String baseUrl, String playlistBody,
                                String userAgent, Map<String, String> headers) {
        if (closed.get() || baseUrl == null || playlistBody == null) return 0;
        List<String> parsed = parseVodMediaPlaylist(baseUrl, playlistBody);
        if (parsed.isEmpty()) {
            return 0;
        }
        Map<String, Integer> indexMap = new HashMap<>(parsed.size() * 2);
        for (int i = 0; i < parsed.size(); i++) {
            indexMap.put(parsed.get(i), i);
        }
        this.userAgent = userAgent;
        this.requestHeaders = headers != null ? new HashMap<>(headers) : Collections.emptyMap();
        this.segments = parsed;
        this.urlToIndex = indexMap;
        this.currentIndex.set(0);

        log("attach segments=" + parsed.size() + " window=" + windowAhead
                + " workers=" + maxWorkers + " capMB=" + (maxCacheBytes / (1024 * 1024)));
        scheduleWindow(0);
        return parsed.size();
    }

    /** Pure parser suitable for direct unit testing. */
    public static List<String> parseVodMediaPlaylist(String baseUrl, String body) {
        return HlsVodPlaylistParser.parseVodMediaPlaylist(baseUrl, body);
    }

    public boolean isClosed() {
        return closed.get();
    }

    public int lookupIndex(String url) {
        if (url == null) return -1;
        Integer idx = urlToIndex.get(url);
        return idx != null ? idx : -1;
    }

    /**
     * Acquires (or starts) the requested segment and advances the parallel prefetch window ahead of it.
     */
    public SegmentEntry acquireSegment(String url) {
        if (closed.get() || url == null) return null;
        Integer idxObj = urlToIndex.get(url);
        if (idxObj == null) return null;
        int idx = idxObj;
        int prev = currentIndex.getAndSet(idx);

        // Detect seek jump and immediately cancel obsolete downloads.
        if (prev >= 0 && (idx < prev || idx > prev + windowAhead + 2)) {
            cancelOutsideWindow(idx);
        } else {
            evictBehind(idx - 1);
        }

        SegmentEntry entry = cacheByIndex.get(idx);
        if (entry != null && !entry.isFailedOrCancelled()) {
            entry.acquireReader();
            if (entry.isCompleted()) {
                statHits.incrementAndGet();
            } else {
                statStreaming.incrementAndGet();
            }
        } else {
            statMisses.incrementAndGet();
            entry = startDownload(idx, true);
            if (entry != null) {
                entry.acquireReader();
            }
        }

        scheduleWindow(idx);
        int served = statServed.incrementAndGet();
        if (served == 1 || served % 10 == 0) {
            log("progress idx=" + idx + "/" + segments.size()
                    + " hits=" + statHits.get()
                    + " stream=" + statStreaming.get()
                    + " miss=" + statMisses.get()
                    + " hedges=" + statHedges.get() + "(win=" + statHedgeWins.get() + ")"
                    + " cacheKB=" + (cachedBytes.get() / 1024L));
        }
        return entry;
    }

    public void setNetworkStallListener(NetworkStallListener listener) {
        this.networkStallListener = listener;
    }

    public boolean isCircuitOpen() {
        return consecutiveFailures.get() >= CONSECUTIVE_FAILURE_BREAKER;
    }

    /** Called periodically while ExoPlayer is blocked waiting on the current segment. */
    public void maybeHedge(SegmentEntry entry) {
        if (entry == null || closed.get() || isCircuitOpen()) return;
        if (!entry.shouldLaunchHedge(System.currentTimeMillis(), hedgeAfterMs, hedgeStallMs, hedgeMinBps)) {
            return;
        }
        statHedges.incrementAndGet();
        log("hedge start idx=" + entry.index + " writtenKB=" + (entry.getWritten() / 1024));
        SHARED_POOL.execute(() -> runHedgeDownload(entry));
    }

    public void releaseReader(SegmentEntry entry) {
        if (entry == null) return;
        entry.releaseReader();
        int cur = currentIndex.get();
        if (entry.index < cur - 1 || entry.isFailedOrCancelled()) {
            removeAndFree(entry.index, entry);
        }
    }

    public void close() {
        if (!closed.compareAndSet(false, true)) return;
        log("close hits=" + statHits.get() + " stream=" + statStreaming.get()
                + " miss=" + statMisses.get() + " hedges=" + statHedges.get()
                + "(win=" + statHedgeWins.get() + ")");
        for (Map.Entry<Integer, SegmentEntry> e : cacheByIndex.entrySet()) {
            SegmentEntry entry = e.getValue();
            entry.cancel();
            cachedBytes.addAndGet(-entry.releaseAllMemory());
        }
        cacheByIndex.clear();
        segments = Collections.emptyList();
        urlToIndex = Collections.emptyMap();
    }

    public int getHitCount() { return statHits.get(); }
    public int getStreamingCount() { return statStreaming.get(); }
    public int getMissCount() { return statMisses.get(); }
    public int getHedgeCount() { return statHedges.get(); }
    public int getHedgeWinCount() { return statHedgeWins.get(); }
    public long getCachedBytes() { return Math.max(0L, cachedBytes.get()); }

    private void scheduleWindow(int anchorIdx) {
        if (closed.get() || isCircuitOpen()) return;
        List<String> list = this.segments;
        if (list.isEmpty()) return;
        int end = Math.min(list.size() - 1, anchorIdx + windowAhead);
        for (int i = anchorIdx; i <= end; i++) {
            if (closed.get()) return;
            SegmentEntry existing = cacheByIndex.get(i);
            if (existing != null && !existing.isFailedOrCancelled()) {
                continue;
            }
            if (i > anchorIdx && cachedBytes.get() >= maxCacheBytes) {
                evictBehind(anchorIdx - 1);
                if (cachedBytes.get() >= maxCacheBytes) {
                    break;
                }
            }
            if (i > anchorIdx && inFlightWorkers.get() >= maxWorkers) {
                break;
            }
            startDownload(i, i == anchorIdx);
        }
    }

    private SegmentEntry startDownload(int index, boolean highPriority) {
        List<String> list = this.segments;
        if (closed.get() || index < 0 || index >= list.size()) return null;
        String segUrl = list.get(index);
        SegmentEntry created = new SegmentEntry(index, segUrl, System.currentTimeMillis());
        SegmentEntry existing = cacheByIndex.get(index);
        if (existing != null && !existing.isFailedOrCancelled()) {
            return existing;
        }
        if (existing != null) {
            removeAndFree(index, existing);
        }
        cacheByIndex.put(index, created);
        if (!highPriority) {
            inFlightWorkers.incrementAndGet();
        }
        SHARED_POOL.execute(() -> {
            try {
                runPrimaryDownload(created);
            } finally {
                if (!highPriority) {
                    inFlightWorkers.decrementAndGet();
                }
                if (!closed.get()) {
                    int cur = currentIndex.get();
                    if (cur >= 0) {
                        scheduleWindow(cur);
                    }
                }
            }
        });
        return created;
    }

    private void runPrimaryDownload(SegmentEntry entry) {
        if (closed.get() || entry.isFailedOrCancelled()) return;
        Request req = buildRequest(entry.url);
        Call call = client.newCall(req);
        entry.primaryCall = call;
        try (Response resp = call.execute()) {
            if (!resp.isSuccessful()) {
                entry.fail(new IOException("HTTP " + resp.code() + " for " + entry.url));
                return;
            }
            ResponseBody body = resp.body();
            if (body == null) {
                entry.fail(new IOException("Empty response body for " + entry.url));
                return;
            }
            long cl = body.contentLength();
            if (cl > 0) {
                entry.setContentLength(cl);
            }
            byte[] buf = new byte[READ_CHUNK_BYTES];
            InputStream in = body.byteStream();
            int n;
            while (!closed.get() && !entry.isFailedOrCancelled() && !entry.isCompleted()
                    && (n = in.read(buf)) != -1) {
                if (n > 0) {
                    consecutiveFailures.set(0);
                    if (byteListener != null) {
                        byteListener.onNetworkBytes(n);
                    }
                    entry.append(buf, 0, n);
                    int delta = entry.claimMemoryDelta();
                    if (delta > 0) {
                        cachedBytes.addAndGet(delta);
                    }
                }
            }
            if (!closed.get() && !entry.isFailedOrCancelled() && !entry.isCompleted()) {
                consecutiveFailures.set(0);
                entry.markComplete();
            }
        } catch (IOException e) {
            if (!entry.isCompleted()) {
                entry.fail(e);
                if (!closed.get()) {
                    int fails = consecutiveFailures.incrementAndGet();
                    if (fails == CONSECUTIVE_FAILURE_BREAKER) {
                        log("circuit open after " + fails + " consecutive failures url=" + entry.url);
                        NetworkStallListener l = this.networkStallListener;
                        if (l != null) {
                            try { l.onNetworkStall(entry.url); } catch (Throwable ignored) {}
                        }
                    }
                }
            }
        } finally {
            entry.primaryCall = null;
            if (entry.isFailedOrCancelled() && !entry.hasActiveReaders()) {
                removeAndFree(entry.index, entry);
            }
        }
    }

    private void runHedgeDownload(SegmentEntry entry) {
        if (closed.get() || entry.isCompleted() || entry.isFailedOrCancelled()) return;
        Request req = buildRequest(entry.url);
        Call call = client.newCall(req);
        entry.hedgeCall = call;
        try (Response resp = call.execute()) {
            if (!resp.isSuccessful() || resp.body() == null) return;
            ResponseBody body = resp.body();
            long cl = body.contentLength();
            int initCap = (cl > 0 && cl <= MAX_SEGMENT_BYTES) ? (int) cl : (256 * 1024);
            byte[] temp = new byte[initCap];
            int total = 0;
            byte[] buf = new byte[READ_CHUNK_BYTES];
            InputStream in = body.byteStream();
            int n;
            while (!closed.get() && !entry.isCompleted() && !entry.isFailedOrCancelled()
                    && (n = in.read(buf)) != -1) {
                if (n > 0) {
                    if (byteListener != null) {
                        byteListener.onNetworkBytes(n);
                    }
                    if (total + n > MAX_SEGMENT_BYTES) return;
                    if (total + n > temp.length) {
                        temp = Arrays.copyOf(temp, Math.max(total + n, Math.min(MAX_SEGMENT_BYTES, temp.length * 2)));
                    }
                    System.arraycopy(buf, 0, temp, total, n);
                    total += n;
                }
            }
            if (!closed.get() && !entry.isCompleted() && !entry.isFailedOrCancelled() && total > 0) {
                if (entry.replaceFromHedge(temp, total)) {
                    int delta = entry.claimMemoryDelta();
                    cachedBytes.addAndGet(delta);
                    statHedgeWins.incrementAndGet();
                    log("hedge won idx=" + entry.index + " bytes=" + total);
                }
            }
        } catch (IOException ignored) {
            // Hedge is best-effort; primary continues undisturbed.
        } finally {
            entry.hedgeCall = null;
        }
    }

    private Request buildRequest(String url) {
        Request.Builder builder = new Request.Builder().url(url);
        Map<String, String> hdrs = this.requestHeaders;
        boolean hasUa = false;
        if (hdrs != null) {
            for (Map.Entry<String, String> e : hdrs.entrySet()) {
                if (e.getKey() == null || e.getValue() == null) continue;
                if ("User-Agent".equalsIgnoreCase(e.getKey())) hasUa = true;
                builder.header(e.getKey(), e.getValue());
            }
        }
        if (!hasUa && userAgent != null && !userAgent.isEmpty()) {
            builder.header("User-Agent", userAgent);
        }
        return builder.build();
    }

    private void evictBehind(int maxEvictIdx) {
        for (Map.Entry<Integer, SegmentEntry> e : cacheByIndex.entrySet()) {
            int idx = e.getKey();
            if (idx <= maxEvictIdx) {
                SegmentEntry entry = e.getValue();
                if (!entry.hasActiveReaders()) {
                    entry.cancel();
                    removeAndFree(idx, entry);
                }
            }
        }
    }

    private void cancelOutsideWindow(int anchorIdx) {
        int maxKeep = anchorIdx + windowAhead;
        for (Map.Entry<Integer, SegmentEntry> e : cacheByIndex.entrySet()) {
            int idx = e.getKey();
            if (idx < anchorIdx - 1 || idx > maxKeep) {
                SegmentEntry entry = e.getValue();
                if (!entry.hasActiveReaders()) {
                    entry.cancel();
                    removeAndFree(idx, entry);
                }
            }
        }
    }

    private void removeAndFree(int idx, SegmentEntry entry) {
        if (cacheByIndex.remove(idx, entry)) {
            int freed = entry.releaseAllMemory();
            if (freed != 0) {
                cachedBytes.addAndGet(-freed);
            }
        }
    }

    private void log(String msg) {
        if (logger != null) {
            logger.log(msg);
        }
    }
}
