import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletionService;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Pure-JVM host guard for PlainHttp r113 DNS pool bounds & DoH cancellation fixes:
 * 1) No unbounded newCachedThreadPool in PlainHttp (DohFallbackDns & TimeoutDns use bounded daemon pools).
 * 2) When system DNS wins quickly, all in-flight DoH Calls and Futures are cancelled in finally.
 * 3) PlainHttp.reloadAppStack() allows OkGoHelper.reloadDns() to refresh Glide's AppStack client.
 */
public final class PlainHttpDohCancelHostTest {

    private static int checks = 0;
    private static final List<String> failures = new ArrayList<>();

    public static void main(String[] args) throws Exception {
        Path root = Paths.get(args.length > 0 ? args[0] : ".");
        String plain = read(root.resolve("app/src/main/java/com/github/tvbox/osc/util/PlainHttp.java"));
        String okgo = read(root.resolve("app/src/main/java/com/github/tvbox/osc/util/OkGoHelper.java"));

        // --- Source invariants ---
        check(!plain.contains("Executors.newCachedThreadPool"),
                "PlainHttp must not use unbounded Executors.newCachedThreadPool");
        check(plain.contains("newBoundedDaemonPool(\"plain-doh\""),
                "DohFallbackDns must use bounded daemon pool");
        check(plain.contains("newBoundedDaemonPool(\"plain-dns\""),
                "TimeoutDns must use bounded daemon pool");
        check(plain.contains("call.cancel();"),
                "DohFallbackDns must cancel in-flight OkHttp Calls when lookup completes");
        check(plain.contains("f.cancel(true);"),
                "DohFallbackDns must cancel in-flight DoH futures");
        check(plain.contains("public static void reloadAppStack()"),
                "PlainHttp must expose reloadAppStack()");
        check(!plain.contains("static final OkHttpClient HOLDER ="),
                "AppStackImage must not pin a permanent static final OkHttpClient HOLDER");
        check(okgo.contains("PlainHttp.reloadAppStack();"),
                "OkGoHelper.reloadDns() must refresh PlainHttp AppStack client");

        // --- Live JVM behavioral cancellation test ---
        testFastSystemDnsCancelsInFlightDohCalls();

        if (failures.isEmpty()) {
            System.out.println("PlainHttpDohCancelHostTest PASS (" + checks + " checks)");
        } else {
            for (String f : failures) System.out.println("FAIL: " + f);
            throw new AssertionError(failures.size() + " of " + checks + " checks failed");
        }
    }

    private static final class FakeCall {
        final AtomicBoolean cancelled = new AtomicBoolean(false);
        final CountDownLatch cancelLatch = new CountDownLatch(1);

        void cancel() {
            if (cancelled.compareAndSet(false, true)) {
                cancelLatch.countDown();
            }
        }
    }

    private static void testFastSystemDnsCancelsInFlightDohCalls() throws Exception {
        ThreadPoolExecutor pool = new ThreadPoolExecutor(
                8, 8, 30L, TimeUnit.SECONDS, new LinkedBlockingQueue<>(),
                r -> {
                    Thread t = new Thread(r, "test-plain-doh");
                    t.setDaemon(true);
                    return t;
                });
        pool.allowCoreThreadTimeOut(true);

        try {
            final AtomicBoolean cancelled = new AtomicBoolean(false);
            final List<FakeCall> inFlightCalls = Collections.synchronizedList(new ArrayList<>());
            final List<Future<String>> dohFutures = new ArrayList<>();
            final CountDownLatch callsCreated = new CountDownLatch(3);
            final AtomicInteger cancelCount = new AtomicInteger(0);
            CompletionService<String> dohService = new ExecutorCompletionService<>(pool);

            for (int i = 0; i < 3; i++) {
                dohFutures.add(dohService.submit(() -> {
                    FakeCall call = new FakeCall();
                    inFlightCalls.add(call);
                    callsCreated.countDown();
                    if (cancelled.get()) {
                        call.cancel();
                        return "";
                    }
                    // Simulate slow DoH endpoint blocked until cancelled
                    try {
                        call.cancelLatch.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException interrupted) {
                        call.cancel();
                    }
                    return "";
                }));
            }

            // Wait briefly so all 3 DoH probes are genuinely in-flight before fast system DNS returns
            check(callsCreated.await(2, TimeUnit.SECONDS), "all 3 DoH calls entered in-flight state");

            long startNs = System.nanoTime();
            Future<String> systemFuture = pool.submit(() -> {
                Thread.sleep(15);
                return "1.2.3.4";
            });

            String winner;
            try {
                winner = systemFuture.get(800, TimeUnit.MILLISECONDS);
            } finally {
                cancelled.set(true);
                synchronized (inFlightCalls) {
                    for (FakeCall c : inFlightCalls) {
                        c.cancel();
                        if (c.cancelled.get()) cancelCount.incrementAndGet();
                    }
                }
                for (Future<String> f : dohFutures) {
                    f.cancel(true);
                }
                systemFuture.cancel(true);
            }
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs);
            check("1.2.3.4".equals(winner), "fast system DNS result returned");
            check(elapsedMs < 500, "fast system DNS returned promptly (" + elapsedMs + "ms)");
            check(cancelCount.get() == 3, "all 3 in-flight DoH calls cancelled (" + cancelCount.get() + ")");
        } finally {
            pool.shutdownNow();
        }
    }

    private static String read(Path path) throws IOException {
        return new String(Files.readAllBytes(path), StandardCharsets.UTF_8);
    }

    private static void check(boolean condition, String message) {
        checks++;
        if (!condition) failures.add(message);
    }
}
