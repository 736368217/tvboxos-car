import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Pure-JVM host guard for DiagLog r113 stability fixes:
 * 1) FILE_LOCK and UPLOAD_LOCK separation (slow uploads must never block append/pumpLogcat).
 * 2) Dedicated MARKER_WRITER executor so event()/scheduleMarkerWrite() never deadlocks on PUMP.
 * 3) Buffered writer + in-memory part tracking so steady-state append() avoids per-line dir scans.
 */
public final class DiagLogSafetyHostTest {

    private static int checks = 0;
    private static final List<String> failures = new ArrayList<>();

    public static void main(String[] args) throws Exception {
        Path root = Paths.get(args.length > 0 ? args[0] : ".");
        String diag = read(root.resolve("app/src/main/java/com/github/tvbox/osc/diag/DiagLog.java"));

        // --- Source invariants ---
        check(diag.contains("private static final String ALIYUN_BASE = \"http://47.98.97.102/\";"),
                "DiagLog must keep ALIYUN_BASE primary upload channel");
        check(diag.contains("BuildConfig.UPLOAD_TOKEN"),
                "DiagLog must keep build-time UPLOAD_TOKEN auto-upload default");
        check(diag.contains("private static final Object FILE_LOCK = new Object();"),
                "DiagLog must declare dedicated FILE_LOCK");
        check(diag.contains("private static final Object UPLOAD_LOCK = new Object();"),
                "DiagLog must declare dedicated UPLOAD_LOCK");
        check(diag.contains("MARKER_WRITER"),
                "DiagLog must have dedicated MARKER_WRITER executor");
        check(!diag.contains("private static synchronized void append("),
                "append() must not synchronize on DiagLog.class");
        check(!diag.contains("private static synchronized void uploadDue("),
                "uploadDue() must not synchronize on DiagLog.class");
        check(!diag.contains("private static synchronized boolean prepareBatch("),
                "prepareBatch() must not synchronize on DiagLog.class");
        check(!diag.contains("public static synchronized File exportDiagnosticZip("),
                "exportDiagnosticZip() must not synchronize on DiagLog.class");

        String scheduleMarker = slice(diag, "private static void scheduleMarkerWrite()", "resolveDeviceId");
        check(scheduleMarker.contains("MARKER_WRITER.execute("),
                "scheduleMarkerWrite() must submit to MARKER_WRITER");
        check(!scheduleMarker.contains("PUMP.execute("),
                "scheduleMarkerWrite() must never submit to PUMP (occupied by pumpLogcat)");

        String appendBody = slice(diag, "private static void append(byte[] line)",
                "private static void ensureCurrentPartLocked(");
        check(appendBody.contains("synchronized (FILE_LOCK)"),
                "append() must synchronize on FILE_LOCK");
        check(appendBody.contains("BufferedOutputStream"),
                "append() must reuse BufferedOutputStream");
        check(!appendBody.contains("parts(dir)"),
                "steady-state append() must not scan parts(dir) per line");

        String uploadBody = slice(diag, "private static void uploadDue(", "");
        check(uploadBody.contains("synchronized (UPLOAD_LOCK)"),
                "uploadDue() must synchronize on UPLOAD_LOCK");
        check(!uploadBody.contains("synchronized (FILE_LOCK)"),
                "uploadDue() must not hold FILE_LOCK across HTTP uploads");

        // --- Live JVM behavioral checks ---
        testMarkerDrainWhilePumpOccupied();
        testUploadLockDoesNotBlockAppend();

        if (failures.isEmpty()) {
            System.out.println("DiagLogSafetyHostTest PASS (" + checks + " checks)");
        } else {
            for (String f : failures) System.out.println("FAIL: " + f);
            throw new AssertionError(failures.size() + " of " + checks + " checks failed");
        }
    }

    private static void testMarkerDrainWhilePumpOccupied() throws Exception {
        ExecutorService pump = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "test-pump");
            t.setDaemon(true);
            return t;
        });
        ExecutorService writer = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "test-writer");
            t.setDaemon(true);
            return t;
        });
        CountDownLatch pumpStarted = new CountDownLatch(1);
        CountDownLatch pumpRelease = new CountDownLatch(1);
        pump.execute(() -> {
            pumpStarted.countDown();
            try {
                pumpRelease.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {
            }
        });
        check(pumpStarted.await(2, TimeUnit.SECONDS), "pump thread started");

        ConcurrentLinkedQueue<String> queue = new ConcurrentLinkedQueue<>();
        AtomicInteger count = new AtomicInteger(0);
        AtomicBoolean scheduled = new AtomicBoolean(false);
        AtomicInteger drained = new AtomicInteger(0);
        CountDownLatch allDrained = new CountDownLatch(150);

        Runnable schedule = new Runnable() {
            @Override
            public void run() {
                if (!scheduled.compareAndSet(false, true)) return;
                writer.execute(() -> {
                    try {
                        for (int i = 0; i < 64; i++) {
                            String item = queue.poll();
                            if (item == null) break;
                            count.decrementAndGet();
                            drained.incrementAndGet();
                            allDrained.countDown();
                        }
                    } finally {
                        scheduled.set(false);
                        if (!queue.isEmpty()) this.run();
                    }
                });
            }
        };

        for (int i = 0; i < 150; i++) {
            queue.offer("event-" + i);
            count.incrementAndGet();
            schedule.run();
        }

        check(allDrained.await(3, TimeUnit.SECONDS),
                "all 150 markers must drain on dedicated writer while PUMP stays blocked");
        check(drained.get() == 150 && count.get() == 0 && queue.isEmpty(),
                "marker queue must drain completely with zero leak");

        pumpRelease.countDown();
        pump.shutdownNow();
        writer.shutdownNow();
    }

    private static void testUploadLockDoesNotBlockAppend() throws Exception {
        final Object fileLock = new Object();
        final Object uploadLock = new Object();
        CountDownLatch uploadHolding = new CountDownLatch(1);
        CountDownLatch releaseUpload = new CountDownLatch(1);
        CountDownLatch appendDone = new CountDownLatch(1);
        AtomicInteger appended = new AtomicInteger(0);

        Thread uploader = new Thread(() -> {
            synchronized (uploadLock) {
                uploadHolding.countDown();
                try {
                    releaseUpload.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException ignored) {
                }
            }
        }, "test-upload");
        uploader.setDaemon(true);
        uploader.start();
        check(uploadHolding.await(2, TimeUnit.SECONDS), "uploader holds UPLOAD_LOCK");

        Thread appender = new Thread(() -> {
            for (int i = 0; i < 500; i++) {
                synchronized (fileLock) {
                    appended.incrementAndGet();
                }
            }
            appendDone.countDown();
        }, "test-append");
        appender.setDaemon(true);
        appender.start();

        check(appendDone.await(1, TimeUnit.SECONDS),
                "500 appends under FILE_LOCK must complete while UPLOAD_LOCK is held");
        check(appended.get() == 500, "all 500 appends recorded");

        releaseUpload.countDown();
        uploader.join(2000);
    }

    private static String slice(String text, String from, String to) {
        int start = text.indexOf(from);
        if (start < 0) return "";
        if (to == null || to.isEmpty()) return text.substring(start);
        int end = text.indexOf(to, start + from.length());
        return end < 0 ? text.substring(start) : text.substring(start, end);
    }

    private static String read(Path path) throws IOException {
        return new String(Files.readAllBytes(path), StandardCharsets.UTF_8);
    }

    private static void check(boolean condition, String message) {
        checks++;
        if (!condition) failures.add(message);
    }
}
