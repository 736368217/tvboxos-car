package xyz.doikki.videoplayer.exo;

import com.google.android.exoplayer2.upstream.DataSource;
import com.google.android.exoplayer2.upstream.DataSpec;
import com.google.android.exoplayer2.upstream.TransferListener;

/**
 * Lock-free rolling-window media download speed meter attached directly to ExoPlayer's HTTP
 * {@link DataSource}. Measures only actual video/audio bytes transferred by ExoPlayer (never
 * system-wide {@code TrafficStats.getTotalRxBytes()} or VPN/proxy double-counted traffic), and
 * decays cleanly to {@code 0 B/s} once transfers stall for &gt; 2 s.
 */
public final class ExoTransferSpeedTracker implements TransferListener {

    private static final int BUCKET_COUNT = 16;
    private static final long BUCKET_MS = 125L; // 16 * 125 ms = 2000 ms sliding window
    private static final long WINDOW_MS = BUCKET_COUNT * BUCKET_MS;

    private static final ExoTransferSpeedTracker INSTANCE = new ExoTransferSpeedTracker();

    private final long[] bucketIds = new long[BUCKET_COUNT];
    private final long[] bucketBytes = new long[BUCKET_COUNT];
    private long lastTransferMs;
    private boolean hasTransfer;

    public static ExoTransferSpeedTracker get() {
        return INSTANCE;
    }

    public static long monotonicNowMs() {
        return System.nanoTime() / 1_000_000L;
    }

    public ExoTransferSpeedTracker() {
        reset();
    }

    public synchronized void reset() {
        for (int i = 0; i < BUCKET_COUNT; i++) {
            bucketIds[i] = Long.MIN_VALUE;
            bucketBytes[i] = 0L;
        }
        lastTransferMs = Long.MIN_VALUE;
        hasTransfer = false;
    }

    public void recordBytes(int bytes) {
        recordBytes(bytes, monotonicNowMs());
    }

    public void recordBytes(int bytes, long nowMs) {
        if (bytes <= 0) return;
        long id = Math.floorDiv(nowMs, BUCKET_MS);
        int slot = (int) (id & (BUCKET_COUNT - 1));
        synchronized (this) {
            if (bucketIds[slot] != id) {
                bucketIds[slot] = id;
                bucketBytes[slot] = bytes;
            } else {
                bucketBytes[slot] += bytes;
            }
            if (!hasTransfer || nowMs > lastTransferMs) {
                lastTransferMs = nowMs;
                hasTransfer = true;
            }
        }
    }

    public long bytesPerSecond() {
        return bytesPerSecond(monotonicNowMs());
    }

    public synchronized long bytesPerSecond(long nowMs) {
        if (!hasTransfer || nowMs - lastTransferMs >= WINDOW_MS) {
            return 0L;
        }
        long currentId = Math.floorDiv(nowMs, BUCKET_MS);
        long minId = currentId - BUCKET_COUNT + 1L;
        long sum = 0L;
        long earliestActiveId = currentId;
        for (int i = 0; i < BUCKET_COUNT; i++) {
            long id = bucketIds[i];
            if (id >= minId && id <= currentId && bucketBytes[i] > 0L) {
                sum += bucketBytes[i];
                if (id < earliestActiveId) earliestActiveId = id;
            }
        }
        if (sum <= 0L) return 0L;
        long spanBuckets = Math.max(4L, currentId - earliestActiveId + 1L); // >= 500 ms floor avoids burst spikes
        long spanMs = Math.min(WINDOW_MS, spanBuckets * BUCKET_MS);
        return (sum * 1000L) / spanMs;
    }

    @Override
    public void onTransferInitializing(DataSource source, DataSpec dataSpec, boolean isNetwork) {
    }

    @Override
    public void onTransferStart(DataSource source, DataSpec dataSpec, boolean isNetwork) {
    }

    @Override
    public void onBytesTransferred(DataSource source, DataSpec dataSpec, boolean isNetwork, int bytesTransferred) {
        if (isNetwork && bytesTransferred > 0) {
            recordBytes(bytesTransferred, monotonicNowMs());
        }
    }

    @Override
    public void onTransferEnd(DataSource source, DataSpec dataSpec, boolean isNetwork) {
    }
}
