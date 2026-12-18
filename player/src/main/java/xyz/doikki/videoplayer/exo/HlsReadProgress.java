package xyz.doikki.videoplayer.exo;

import java.util.concurrent.atomic.AtomicLong;

/** One per HLS media item, never shared with another player or a recovery reload.
 * Counts bytes actually read by Exo, not future segments or redundant hedge traffic. */
public final class HlsReadProgress {
    private final AtomicLong delivered = new AtomicLong();

    void record(int length) {
        if (length > 0) delivered.addAndGet(length);
    }

    public long bytes() { return delivered.get(); }

    /** Called every 10 s (first check after recovery: 15 s). Large, slowly arriving TS
     * chunks can yield no playable timestamp for several checks. Keep the wait bounded. */
    public boolean shouldWait(long previousBytes, int deferrals) {
        return deferrals < 5 && bytes() - previousBytes >= 64 * 1024L;
    }
}
