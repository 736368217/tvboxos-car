import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;

/**
 * Host regression gate for r119 performance, memory, and network resilience optimizations.
 */
public final class R119OptimizationHostTest {

    private static int checks = 0;
    private static final List<String> failures = new ArrayList<>();

    public static void main(String[] args) throws Exception {
        Path root = Paths.get(args.length > 0 ? args[0] : ".");

        String app = read(root.resolve("app/src/main/java/com/github/tvbox/osc/base/App.java"));
        String epg = read(root.resolve("app/src/main/java/com/github/tvbox/osc/util/EpgUtil.java"));
        String fastClick = read(root.resolve("app/src/main/java/com/github/tvbox/osc/util/FastClickCheckUtil.java"));
        String vod = read(root.resolve("app/src/main/java/com/github/tvbox/osc/player/controller/VodController.java"));
        String img = read(root.resolve("app/src/main/java/com/github/tvbox/osc/util/ImgUtil.java"));
        String cover = read(root.resolve("app/src/main/java/com/github/tvbox/osc/cache/CoverStore.java"));
        String fileUtils = read(root.resolve("app/src/main/java/com/github/tvbox/osc/util/FileUtils.java"));
        String okGo = read(root.resolve("app/src/main/java/com/github/tvbox/osc/util/OkGoHelper.java"));
        String cdn = read(root.resolve("app/src/main/java/com/github/tvbox/osc/util/GitHubCdnInterceptor.java"));
        String sysUsage = read(root.resolve("app/src/main/java/com/github/tvbox/osc/util/SystemUsage.java"));

        // 1. EpgUtil must be lazy-loaded, not parsed synchronously in App.onCreate
        check(!app.contains("EpgUtil.init();"), "App.onCreate must not eagerly parse epg_data.json");
        check(epg.contains("ensureLoaded()"), "EpgUtil must lazy-load on first query");

        // 2. FastClickCheckUtil must reuse static main Handler + WeakReference
        check(fastClick.contains("Looper.getMainLooper()"), "FastClickCheckUtil must reuse main Looper Handler");
        check(fastClick.contains("WeakReference<View>"), "FastClickCheckUtil must hold WeakReference to View");
        check(!fastClick.contains("new Handler()"), "FastClickCheckUtil must not allocate Handler per click");

        // 3. VodController 1Hz tick must reuse SimpleDateFormat & Date and avoid redundant setText
        check(!vod.contains("new SimpleDateFormat(\"HH:mm\")"), "VodController 1Hz tick must not allocate SimpleDateFormat per second");
        check(vod.contains("mLastClockText") && vod.contains("mLastSpeedText"), "VodController must deduplicate clock/speed setText");

        // 4. ImgUtil skips redundant CPU RoundedCorners + uses RGB_565 inside hardware-clipped RoundedPosterLayout
        check(img.contains("RoundedPosterLayout") && img.contains("PREFER_RGB_565"),
                "ImgUtil must skip CPU RoundedCorners and prefer RGB_565 inside RoundedPosterLayout");

        // 5. CoverStore host-level cooldown for dead/DNS-poisoned poster domains
        check(cover.contains("HOST_BACKOFF_UNTIL") && cover.contains("isHostBlocked"),
                "CoverStore must short-circuit dead poster hosts with host-level cooldown");

        // 6. FileUtils atomic saveCache, StringBuilder readFileToString, ConcurrentHashMap, UTF-8 getCache expiry
        check(fileUtils.contains("new StringBuilder()") && !fileUtils.contains("jsonString += thisLine"),
                "FileUtils.readFileToString must use StringBuilder");
        check(fileUtils.contains("writeSimple(json.getBytes(\"UTF-8\"), cache)"),
                "FileUtils.saveCache must use atomic writeSimple");
        check(fileUtils.contains("ConcurrentHashMap"), "FileUtils.cachedDirFiles must be thread-safe");
        check(fileUtils.contains("getAsLong() <= System.currentTimeMillis() / 1000L"),
                "FileUtils.getCache must compare expiry with 64-bit long and reject expired cache");

        // 7. HLS prefetch connection pool headroom & GitHub direct readTimeout cap
        check(okGo.contains("prefetchDispatcher.setMaxRequestsPerHost(12)"),
                "OkGoHelper prefetch client must allow 12 concurrent requests per host for 6 workers + hedges");
        check(cdn.contains("DIRECT_READ_MS = 6000"),
                "GitHubCdnInterceptor must bound non-streaming direct read timeout");

        // 8. SystemUsage.appCpuPercent normalizes against actual elapsed wall time
        check(sysUsage.contains("lastAppWallMs") && sysUsage.contains("deltaWall * cores"),
                "SystemUsage.appCpuPercent must normalize by real elapsed wall time");

        if (failures.isEmpty()) {
            System.out.println("R119OptimizationHostTest PASS (" + checks + " checks)");
        } else {
            for (String f : failures) System.out.println("FAIL: " + f);
            throw new AssertionError(failures.size() + " of " + checks + " checks failed");
        }
    }

    private static String read(Path path) throws IOException {
        return new String(Files.readAllBytes(path), StandardCharsets.UTF_8);
    }

    private static void check(boolean cond, String msg) {
        checks++;
        if (!cond) failures.add(msg);
    }
}
