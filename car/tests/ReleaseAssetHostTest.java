package com.github.tvbox.osc.update;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import com.github.catvod.crawler.ModuleCache;
import com.github.tvbox.osc.util.MD5;

public final class ReleaseAssetHostTest {
    private static void check(boolean ok, String text) { if (!ok) throw new AssertionError(text); }
    public static void main(String[] args) throws Exception {
        String tag = "v3.1.0-car.7-r122", name = "TVBox-Original-Feature-3.1.0-car.7-r122.apk";
        String owner = "736368217", repo = "tvboxos-car";
        String url = "https://github.com/" + owner + "/" + repo + "/releases/download/" + tag + "/" + name;
        check(ReleaseAsset.matches(url, owner, repo, tag, name), "version-only release");
        for (String bad : new String[]{url.replace("https:", "http:"), url.replace(repo, repo + "-other"),
                url.replace(tag, "v3"), url + ".zip", url + "?q", url.replace("github.com", "github.com.invalid")})
            check(!ReleaseAsset.matches(bad, owner, repo, tag, name), "foreign asset");
        String digest = "aa".repeat(32);
        check(digest.equals(ReleaseAsset.githubDigest("sha256:" + digest)), "asset digest");
        check(ReleaseAsset.githubDigest(null) == null, "legacy digest absence");
        try { ReleaseAsset.githubDigest("sha256:aaa"); throw new AssertionError("bad digest accepted"); }
        catch (IllegalArgumentException expected) { }
        Path work = Files.createTempDirectory("module-replace");
        try {
            Path kept = Files.write(work.resolve("old.jar"), new byte[]{1});
            Path temp = work.resolve("download.part");
            try (ZipOutputStream out = new ZipOutputStream(Files.newOutputStream(temp))) {
                out.putNextEntry(new ZipEntry("classes.dex")); out.write(42); out.closeEntry();
            }
            try { ModuleCache.commit(temp.toFile(), kept.toFile(), "0".repeat(32)); throw new AssertionError("mismatch accepted"); }
            catch (java.io.IOException expected) { check(Files.size(kept) == 1, "original cache lost"); }
            String checksum = MD5.getFileMd5(temp.toFile());
            ModuleCache.commit(temp.toFile(), kept.toFile(), checksum);
            check(!Files.exists(temp) && checksum.equals(MD5.getFileMd5(kept.toFile())), "valid cache commit");
        } finally {
            try (java.util.stream.Stream<Path> files = Files.walk(work)) {
                for (Path f : files.sorted(Comparator.reverseOrder()).toArray(Path[]::new)) Files.deleteIfExists(f);
            }
        }
        System.out.println("ReleaseAssetHostTest PASS tag/asset/digest/atomic cache");
    }
}
