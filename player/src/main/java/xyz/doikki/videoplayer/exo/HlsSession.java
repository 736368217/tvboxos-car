package xyz.doikki.videoplayer.exo;

import java.util.concurrent.atomic.AtomicReference;

/** Owned by one player, not the process-wide source factory. Never retains an Activity. */
public final class HlsSession {
    private final AtomicReference<HlsPrefetchEngine> active = new AtomicReference<>();

    void replace(HlsPrefetchEngine next) {
        HlsPrefetchEngine previous = active.getAndSet(next);
        if (previous != null && previous != next) previous.close();
    }

    void closeActivePrefetch() { replace(null); }
}
