package xyz.doikki.videoplayer.exo;

import java.io.IOException;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Response;
import okhttp3.ResponseBody;

/** Real prefetch scheduler with an in-memory OkHttp transport. Never opens a network connection. */
public final class HlsRecoveryHostTest {
    private static void check(boolean ok, String msg) {
        if (!ok) throw new AssertionError(msg);
    }

    public static void main(String[] args) throws Exception {
        HlsReadProgress reads = new HlsReadProgress();
        check(!reads.shouldWait(0, 0), "background bandwidth alone is not progress");
        reads.record(-1);
        reads.record(65535);
        check(!reads.shouldWait(0, 0), "EOF and trickle don't extend the watchdog");
        reads.record(1);
        check(reads.shouldWait(0, 0) && reads.shouldWait(0, 4), "still consuming a large segment");
        check(!reads.shouldWait(0, 5), "bounded wait even with traffic");
        check(!reads.shouldWait(65536, 1), "no repeated credit for previous bytes");
        check(!new HlsReadProgress().shouldWait(0, 0), "new source independent");

        CountDownLatch enter = new CountDownLatch(1), allow = new CountDownLatch(1), ahead = new CountDownLatch(1);
        List<String> calls = new CopyOnWriteArrayList<>();
        AtomicLong downloaded = new AtomicLong();
        OkHttpClient client = new OkHttpClient.Builder().addInterceptor(chain -> {
            String path = chain.request().url().encodedPath();
            calls.add(path);
            if (path.equals("/36.ts")) {
                enter.countDown();
                try {
                    if (!allow.await(5, TimeUnit.SECONDS)) throw new IOException("test release missing");
                } catch (InterruptedException e) { throw new IOException(e); }
            } else ahead.countDown();
            return new Response.Builder().request(chain.request()).code(200).protocol(Protocol.HTTP_1_1)
                    .message("ok").body(ResponseBody.create(null, new byte[81920])).build();
        }).build();
        HlsPrefetchEngine engine = new HlsPrefetchEngine(client, downloaded::addAndGet, null);
        StringBuilder text = new StringBuilder("#EXTM3U\n#EXT-X-TARGETDURATION:3\n");
        for (int i = 0; i < 44; ++i) text.append("#EXTINF:3,\n").append(i).append(".ts\n");
        text.append("#EXT-X-ENDLIST\n");
        try {
            engine.prioritizeRecoverySegment();
            check(engine.registerPlaylist("https://media.invalid/a.m3u8", text.toString(), null,
                    Collections.emptyMap()) == 44, "fixture registered");
            HlsPrefetchEngine.SegmentEntry entry = engine.acquireSegment("https://media.invalid/36.ts");
            check(entry != null && enter.await(3, TimeUnit.SECONDS), "recovery requested 36");
            check(!ahead.await(150, TimeUnit.MILLISECONDS) && calls.equals(Collections.singletonList("/36.ts")),
                    "no segment 0 or future loads competing with recovery: " + calls);
            allow.countDown();
            check(ahead.await(3, TimeUnit.SECONDS), "normal prefetch resumes once segment 36 is ready");
            check(entry.isCompleted() && downloaded.get() >= 81920 && engine.readProgress().bytes() == 0,
                    "network downloads do not count as delivered");
            check(!calls.contains("/0.ts") && calls.contains("/36.ts"), "no wrong-position replay");
            engine.releaseReader(entry);
        } finally {
            allow.countDown();
            engine.close();
        }
        System.out.println("HlsRecoveryHostTest PASS first=36 noHead=true bounded=true resumedPrefetch=true");
    }
}
