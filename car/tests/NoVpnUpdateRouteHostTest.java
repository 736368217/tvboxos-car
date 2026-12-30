import com.github.tvbox.osc.update.UpdateVersion;
import com.github.tvbox.osc.util.GitHubCdn;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.List;
import xyz.doikki.videoplayer.render.VideoDocShaders;

/**
 * Host regression gate for r127:
 * 1) No-VPN domestic update manifest mirror + multi-mirror APK download probing & slow-node cooldown;
 * 2) 24fps-only ACNet R16F luma ring + single-pass ANIME_COMPOSITE_MEMC shader contract.
 */
public final class NoVpnUpdateRouteHostTest {

    private static void check(boolean ok, String msg) {
        if (!ok) throw new AssertionError(msg);
    }

    public static void main(String[] args) throws Exception {
        Path root = Paths.get(args.length > 0 ? args[0] : ".");

        // 1. GitHubCdn includes edgeone & hk China-direct mirrors and expands distinct mirrorUrls()
        check(GitHubCdn.node("edgeone.gh-proxy.org") != null, "edgeone.gh-proxy.org registered");
        check(GitHubCdn.node("hk.gh-proxy.org") != null, "hk.gh-proxy.org registered");
        check(GitHubCdn.node("cdn.gh-proxy.org") != null, "cdn.gh-proxy.org registered");

        String ghApk = "https://github.com/736368217/tvboxos-car/releases/download/v3.1.0-car.7-r127/TVBox-Original-Feature-3.1.0-car.7-r127.apk";
        GitHubCdn cdn = new GitHubCdn(new GitHubCdn.MemoryStore(), () -> 1_000_000L);
        List<String> mirrors = cdn.mirrorUrls(ghApk);
        check(mirrors.size() >= 6, "Expected >=6 distinct GitHub mirrors, got " + mirrors.size());
        check(mirrors.get(0).startsWith("https://edgeone.gh-proxy.org/"),
                "Fastest China edgeone mirror should be first by default: " + mirrors.get(0));

        // Penalizing a slow/stalled node (like v4.gh-proxy.org at 0 KB/s) immediately excludes it
        cdn.failure("v4.gh-proxy.org", ghApk, 0, false);
        for (String m : cdn.mirrorUrls(ghApk)) {
            check(!m.contains("v4.gh-proxy.org"), "Failed/slow node must be excluded during cooldown: " + m);
        }

        // 2. UpdateVersion.expandDownloadCandidates() from R2/Aliyun manifest produces R2 + paired GitHub mirrors + direct GitHub
        String r2Base = "https://dl.736.de5.net/";
        String r2Project = "tvboxos-car-2880";
        String r2Apk = "https://dl.736.de5.net/tvboxos-car-2880/TVBox-Original-Feature-3.1.0-car.7-r127.apk";
        String[] fromR2 = UpdateVersion.expandDownloadCandidates(
                "736368217", "tvboxos-car", r2Base, r2Project,
                r2Apk, r2Apk, "TVBox-Original-Feature-3.1.0-car.7-r127.apk",
                "3.1.0-car.7-r127", "3.1.0-car.7-r127", cdn);
        List<String> listR2 = Arrays.asList(fromR2);
        check(listR2.size() >= 7, "R2 manifest must expand to R2 + GitHub mirrors + direct, got " + listR2.size());
        check(listR2.get(0).equals(r2Apk), "R2 direct HTTPS stays first before probe");
        check(listR2.contains("https://edgeone.gh-proxy.org/github.com/736368217/tvboxos-car/releases/download/v3.1.0-car.7-r127/TVBox-Original-Feature-3.1.0-car.7-r127.apk"),
                "Paired edgeone GitHub mirror included for R2/Aliyun manifest");
        check(listR2.contains(ghApk), "Direct GitHub kept as final fallback");

        // 3. UpdateVersion.expandDownloadCandidates() from GitHub fallback ALSO includes R2 + all active mirrors
        String[] fromGh = UpdateVersion.expandDownloadCandidates(
                "736368217", "tvboxos-car", r2Base, r2Project,
                ghApk, ghApk, "TVBox-Original-Feature-3.1.0-car.7-r127.apk",
                "v3.1.0-car.7-r127", "v3.1.0-car.7-r127", cdn);
        List<String> listGh = Arrays.asList(fromGh);
        check(listGh.contains(r2Apk), "GitHub fallback also derives R2 HTTPS URL");
        check(listGh.contains("https://cdn.gh-proxy.org/github.com/736368217/tvboxos-car/releases/download/v3.1.0-car.7-r127/TVBox-Original-Feature-3.1.0-car.7-r127.apk"),
                "GitHub fallback expands concrete CDN mirrors");

        // 4. Aliyun manifest URL & PinnedRoute & slow-node cooldown contracts
        String appUpdateSrc = new String(Files.readAllBytes(
                root.resolve("app/src/main/java/com/github/tvbox/osc/update/AppUpdate.java")), StandardCharsets.UTF_8);
        check(appUpdateSrc.contains("http://47.98.97.102/") && appUpdateSrc.contains("/release-latest.json"),
                "Aliyun domestic manifest endpoint matches server.py prefix and *latest.json retention");
        check(appUpdateSrc.contains("PinnedRoute.INSTANCE"), "AppUpdate probe/transfer uses PinnedRoute");
        check(appUpdateSrc.contains("penalizeDownloadRoute("), "AppUpdate penalizes slow/failed mirrors");
        check(appUpdateSrc.contains("EARLY_STALL_WINDOW_MS"), "AppUpdate enforces early 10s stall abort");
        check(appUpdateSrc.contains("queryPrimaryManifestDual("), "AppUpdate races R2 + Aliyun manifests");

        String interceptorSrc = new String(Files.readAllBytes(
                root.resolve("app/src/main/java/com/github/tvbox/osc/util/GitHubCdnInterceptor.java")), StandardCharsets.UTF_8);
        check(interceptorSrc.contains("proceedPinned(") && interceptorSrc.contains("if (!streaming)"),
                "GitHubCdnInterceptor supports PinnedRoute with Guard and does not eagerly mark streaming headers successful");

        String publishPs1 = new String(Files.readAllBytes(root.resolve("tools/publish_r2.ps1")), StandardCharsets.UTF_8);
        check(publishPs1.contains("release-latest.json") && publishPs1.contains("AliyunUrl"),
                "publish_r2.ps1 mirrors latest.json to Aliyun domestic manifest");

        // 5. Part B: 24fps ACNet R16F luma ring + ANIME_COMPOSITE_MEMC contract
        check(VideoDocShaders.ANIME_COMPOSITE_MEMC.contains("uLuma0")
                && VideoDocShaders.ANIME_COMPOSITE_MEMC.contains("uLuma1")
                && VideoDocShaders.ANIME_COMPOSITE_MEMC.contains("uLuma2")
                && VideoDocShaders.ANIME_COMPOSITE_MEMC.contains("ditherOut"),
                "ANIME_COMPOSITE_MEMC blends super-resolved R16F luma ring and applies TPDF dither");
        String renderView = new String(Files.readAllBytes(
                root.resolve("player/src/main/java/xyz/doikki/videoplayer/render/GlEnhanceRenderView.java")), StandardCharsets.UTF_8);
        check(renderView.contains("ensureSrLumaRing(") && renderView.contains("mAnimePipeline.drawTo(")
                && renderView.contains("mAnimeCompositeMemcProgram"),
                "GlEnhanceRenderView caches 24fps ACNet luma in R16F ring and runs 1-pass MEMC composite");

        System.out.println("PASS: No-VPN domestic manifest mirror, multi-mirror probe/cooldown, PinnedRoute Guard, and 24fps ACNet R16F ring");
    }
}
