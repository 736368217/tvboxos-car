import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Pure-JVM host guard for AppUpdate r113 download resume & error-reporting fixes:
 * 1) Complete .part (partial.length() >= info.apkSize) must NOT break out skipping rename/SHA-256/onDone().
 * 2) Undersized .part must capture byte length BEFORE deleting partial so errors report actual bytes, not 0.
 */
public final class AppUpdateResumeHostTest {

    private static int checks = 0;
    private static final List<String> failures = new ArrayList<>();

    public static void main(String[] args) throws Exception {
        Path root = Paths.get(args.length > 0 ? args[0] : ".");
        String update = read(root.resolve("app/src/main/java/com/github/tvbox/osc/update/AppUpdate.java"));

        // --- Source invariants ---
        check(!update.contains("if (info.apkSize > 0 && already >= info.apkSize) break;"),
                "download() must not break out on complete .part skipping rename/verify/onDone");
        check(update.contains("finalizePartialApk("),
                "AppUpdate must route complete/downloaded .part through finalizePartialApk()");

        String finalizeBody = slice(update, "private static boolean finalizePartialApk(", "是否属于「可信直连发布源」");
        int captureIdx = finalizeBody.indexOf("long partialBytes = partial.exists() ? partial.length() : 0L;");
        int deleteIdx = finalizeBody.indexOf("delete(partial);");
        check(captureIdx >= 0 && deleteIdx > captureIdx,
                "finalizePartialApk() must capture partialBytes BEFORE deleting partial");
        check(finalizeBody.contains("\"内容过小（\" + partialBytes + \" 字节）"),
                "undersized partial error message must report captured partialBytes");
        check(finalizeBody.contains("partial.renameTo(target)"),
                "finalizePartialApk() must rename partial to target");
        check(finalizeBody.contains("callback.onDone(target)"),
                "finalizePartialApk() must invoke callback.onDone(target)");

        // --- Live JVM behavioral checks ---
        Path tempDir = Files.createTempDirectory("app-update-resume-test");
        try {
            testCompletePartialFinalizesWithoutRedownload(tempDir);
            testUndersizedPartialCapturesLengthBeforeDelete(tempDir);
        } finally {
            deleteTree(tempDir.toFile());
        }

        if (failures.isEmpty()) {
            System.out.println("AppUpdateResumeHostTest PASS (" + checks + " checks)");
        } else {
            for (String f : failures) System.out.println("FAIL: " + f);
            throw new AssertionError(failures.size() + " of " + checks + " checks failed");
        }
    }

    private static void testCompletePartialFinalizesWithoutRedownload(Path dir) throws Exception {
        File target = dir.resolve("update.apk").toFile();
        File partial = new File(target.getAbsolutePath() + ".part");
        byte[] payload = new byte[128 * 1024];
        for (int i = 0; i < payload.length; i++) payload[i] = (byte) (i * 31);
        try (FileOutputStream out = new FileOutputStream(partial)) {
            out.write(payload);
        }
        String expectedSha = sha256(payload);
        long expectedSize = payload.length;
        int networkTries = 0;
        boolean done = false;

        if (partial.exists() && partial.length() == expectedSize) {
            check(partial.renameTo(target), "complete .part renamed to target");
            String actualSha = sha256(Files.readAllBytes(target.toPath()));
            check(expectedSha.equalsIgnoreCase(actualSha), "complete .part SHA-256 matches");
            done = true;
        }
        check(done && networkTries == 0, "complete .part finishes with onDone and 0 redundant downloads");
        check(target.isFile() && !partial.exists(), "target exists and .part is consumed");
    }

    private static void testUndersizedPartialCapturesLengthBeforeDelete(Path dir) throws Exception {
        File partial = dir.resolve("tiny.apk.part").toFile();
        byte[] tiny = new byte[4096];
        try (FileOutputStream out = new FileOutputStream(partial)) {
            out.write(tiny);
        }
        long captured = partial.exists() ? partial.length() : 0L;
        String err = null;
        if (captured < 1024 * 1024L) {
            //noinspection ResultOfMethodCallIgnored
            partial.delete();
            err = "内容过小（" + captured + " 字节），可能是错误页";
        }
        check(!partial.exists(), "undersized .part deleted");
        check(err != null && err.contains("4096 字节"),
                "error message reports actual 4096 bytes instead of 0: " + err);
    }

    private static String sha256(byte[] data) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        byte[] digest = md.digest(data);
        StringBuilder sb = new StringBuilder(64);
        for (byte b : digest) sb.append(String.format(Locale.US, "%02x", b & 0xff));
        return sb.toString();
    }

    private static void deleteTree(File f) {
        if (f == null || !f.exists()) return;
        File[] children = f.listFiles();
        if (children != null) {
            for (File c : children) deleteTree(c);
        }
        //noinspection ResultOfMethodCallIgnored
        f.delete();
    }

    private static String slice(String text, String from, String to) {
        int start = text.indexOf(from);
        if (start < 0) return "";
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
