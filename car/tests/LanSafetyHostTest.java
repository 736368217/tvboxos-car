package com.github.tvbox.osc.server;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

public final class LanSafetyHostTest {
    private static void check(boolean ok, String what) { if (!ok) throw new AssertionError(what); }
    public static void main(String[] args) throws Exception {
        LanAccess panel = new LanAccess(500), diagnostics = new LanAccess(100);
        check(!panel.accepts("", 0), "no default access");
        String key = panel.issue(1000);
        String cookie = "x=1; " + LanAccess.COOKIE + "=" + key;
        check(panel.acceptsCookie(cookie, 1499), "paired cookie");
        check(!panel.acceptsCookie(cookie, 1500), "expired");
        check(!panel.acceptsCookie("x" + cookie.substring(5), 1100), "wrong cookie");
        check(!diagnostics.accepts(key, 1050), "independent export grant");
        String second = panel.issue(1200);
        check(!panel.accepts(key, 1200) && panel.accepts(second, 1200), "rotate");
        panel.clear(); check(!panel.accepts(second, 1200), "shutdown");
        check(LanAccess.entryPage("/api.html") && !LanAccess.entryPage("/action"), "entry pages only");
        for (String bad : new String[]{null, "", "-1", "1x", "1001", "9999999999999999999"})
            check(!LanAccess.validBody(bad, null, 1000), "invalid length");
        check(!LanAccess.validBody("100", "chunked", 1000), "ambiguous length");
        check(LanAccess.validBody("1000", null, 1000), "exact limit");
        Path work = Files.createTempDirectory("lan-safety");
        try {
            Path root = Files.createDirectory(work.resolve("files"));
            for (String bad : new String[]{"", "..", "a/../b", "a\\..\\b", "tvbox_backup/data", "Download/TVBox-Diag-123.zip"})
                check(LanFiles.resolve(root.toFile(), bad, false) == null, "out-of-scope name: " + bad);
            Path kept = Files.write(root.resolve("kept"), new byte[]{7});
            try {
                LanFiles.write(new ByteArrayInputStream(new byte[11]), kept.toFile(), 10);
                throw new AssertionError("excess input allowed");
            } catch (IOException expected) { check(Files.readAllBytes(kept)[0] == 7, "failed write changed old file"); }
            Path archive = work.resolve("fixture.zip");
            try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(archive))) {
                zip.putNextEntry(new ZipEntry("kept")); zip.write(4); zip.closeEntry();
                zip.putNextEntry(new ZipEntry("../outside")); zip.write(8); zip.closeEntry();
            }
            try {
                LanFiles.unzip(archive.toFile(), root.toFile());
                throw new AssertionError("invalid archive accepted");
            } catch (IOException expected) {
                check(Files.readAllBytes(kept)[0] == 7 && !Files.exists(work.resolve("outside")), "invalid archive modified files");
            }
            try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(archive))) {
                zip.putNextEntry(new ZipEntry("folder/item.txt")); zip.write(12); zip.closeEntry();
            }
            LanFiles.unzip(archive.toFile(), root.toFile());
            check(Files.readAllBytes(root.resolve("folder/item.txt"))[0] == 12, "valid archive");
        } finally {
            try (java.util.stream.Stream<Path> paths = Files.walk(work)) {
                for (Path file : paths.sorted(Comparator.reverseOrder()).toArray(Path[]::new)) Files.deleteIfExists(file);
            }
        }
        System.out.println("LanSafetyHostTest PASS grants/expiry, upload limits, containment and atomic writes");
    }
}
