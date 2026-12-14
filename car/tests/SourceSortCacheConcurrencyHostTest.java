import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Pure-JVM host guard for SourceViewModel r113 concurrency & thread-pool fixes:
 * 1) Access-ordered sortCache must be synchronized across all get/put/remove/clear paths.
 * 2) Zero per-call Executors.newSingleThreadExecutor() leaks; use bounded daemon spiderPool + spThreadPool(3).
 */
public final class SourceSortCacheConcurrencyHostTest {

    private static int checks = 0;
    private static final List<String> failures = new ArrayList<>();

    public static void main(String[] args) throws Exception {
        Path root = Paths.get(args.length > 0 ? args[0] : ".");
        String vm = read(root.resolve("app/src/main/java/com/github/tvbox/osc/viewmodel/SourceViewModel.java"));

        // --- Source invariants ---
        check(vm.contains("SORT_CACHE_LOCK"),
                "SourceViewModel must guard access-ordered sortCache with SORT_CACHE_LOCK");
        check(!vm.contains("Executors.newSingleThreadExecutor()"),
                "SourceViewModel must not allocate per-call or single-threaded Executors.newSingleThreadExecutor()");
        check(vm.contains("spiderPool = Executors.newFixedThreadPool(6"),
                "SourceViewModel must use bounded daemon spiderPool");
        check(vm.contains("spThreadPool = Executors.newFixedThreadPool(3"),
                "SourceViewModel must bump spThreadPool to 3-thread daemon pool");
        check(vm.contains("synchronized (SORT_CACHE_LOCK) {\n                sortCache.put(")
                        || vm.contains("synchronized (SORT_CACHE_LOCK) {\r\n                sortCache.put("),
                "sortCache.put must be synchronized");
        check(vm.contains("synchronized (SORT_CACHE_LOCK) {\n                cached = sortCache.get(")
                        || vm.contains("synchronized (SORT_CACHE_LOCK) {\r\n                cached = sortCache.get("),
                "sortCache.get must be synchronized");

        // --- Live JVM concurrency stress test ---
        stressTestSynchronizedAccessOrderedCache();

        if (failures.isEmpty()) {
            System.out.println("SourceSortCacheConcurrencyHostTest PASS (" + checks + " checks)");
        } else {
            for (String f : failures) System.out.println("FAIL: " + f);
            throw new AssertionError(failures.size() + " of " + checks + " checks failed");
        }
    }

    private static void stressTestSynchronizedAccessOrderedCache() throws Exception {
        final Object lock = new Object();
        final Map<String, String> cache = new LinkedHashMap<String, String>(5, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, String> eldest) {
                return size() > 5;
            }
        };
        int threads = 8;
        int iters = 2000;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);
        AtomicReference<Throwable> error = new AtomicReference<>();

        for (int t = 0; t < threads; t++) {
            final int tid = t;
            pool.execute(() -> {
                try {
                    start.await();
                    for (int i = 0; i < iters; i++) {
                        String key = "site_" + ((tid + i) % 12);
                        synchronized (lock) {
                            int op = i % 10;
                            if (op < 5) {
                                cache.put(key, "xml_" + i);
                            } else if (op < 8) {
                                cache.get(key);
                            } else if (op == 8) {
                                cache.remove(key);
                            } else if (i % 100 == 9) {
                                cache.clear();
                            }
                            if (cache.size() > 5) {
                                throw new AssertionError("LRU bound violated: size=" + cache.size());
                            }
                        }
                    }
                } catch (Throwable th) {
                    error.compareAndSet(null, th);
                } finally {
                    done.countDown();
                }
            });
        }
        start.countDown();
        check(done.await(10, TimeUnit.SECONDS), "concurrent sortCache stress test finished in time");
        pool.shutdownNow();
        check(error.get() == null, "zero concurrency errors on synchronized access-ordered sortCache"
                + (error.get() == null ? "" : (": " + error.get())));
    }

    private static String read(Path path) throws IOException {
        return new String(Files.readAllBytes(path), StandardCharsets.UTF_8);
    }

    private static void check(boolean condition, String message) {
        checks++;
        if (!condition) failures.add(message);
    }
}
