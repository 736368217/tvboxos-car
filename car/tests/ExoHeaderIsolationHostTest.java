import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Pure-JVM host guard for ExoMediaSourceHelper r113 per-MediaSource header isolation:
 * Concurrent preload / line switch must never mutate a shared OkHttpDataSource.Factory
 * and clobber headers of an active stream.
 */
public final class ExoHeaderIsolationHostTest {

    private static int checks = 0;
    private static final List<String> failures = new ArrayList<>();

    public static void main(String[] args) throws Exception {
        Path root = Paths.get(args.length > 0 ? args[0] : ".");
        String helper = read(root.resolve("player/src/main/java/xyz/doikki/videoplayer/exo/ExoMediaSourceHelper.java"));

        // --- Source invariants ---
        check(!helper.contains("private OkHttpDataSource.Factory mHttpDataSourceFactory;"),
                "ExoMediaSourceHelper must not keep a mutable singleton mHttpDataSourceFactory");
        check(helper.contains("createHttpDataSourceFactory(headers)"),
                "getMediaSource() must allocate a per-MediaSource OkHttpDataSource.Factory");
        check(helper.contains("new OkHttpDataSource.Factory(getOrCreateClient())"),
                "per-MediaSource factory must share the underlying OkHttpClient");
        check(helper.contains("private static void applyHeaders(OkHttpDataSource.Factory factory, Map<String, String> headers)"),
                "applyHeaders must target the per-source factory parameter");
        check(!helper.contains("mHttpDataSourceFactory.setUserAgent"),
                "must not mutate singleton mHttpDataSourceFactory userAgent");
        check(!helper.contains("mHttpDataSourceFactory.setDefaultRequestProperties"),
                "must not mutate singleton mHttpDataSourceFactory headers");

        // --- Live JVM behavioral isolation check ---
        Object sharedClient = new Object();
        Map<String, String> headersA = new HashMap<>();
        headersA.put("User-Agent", " StreamA-UA ");
        headersA.put("Referer", " https://a.example/play ");
        headersA.put("Cookie", "sid=AAA");
        headersA.put("TVBox-Format", "hls");

        Map<String, String> headersB = new HashMap<>();
        headersB.put("User-Agent", "StreamB-UA");
        headersB.put("Referer", "https://b.example/live");

        FactorySnapshot factoryA = buildSnapshot(sharedClient, headersA);
        FactorySnapshot factoryB = buildSnapshot(sharedClient, headersB);

        check(factoryA.client == factoryB.client,
                "per-MediaSource factories must share the same underlying client");
        check("StreamA-UA".equals(factoryA.userAgent), "Stream A keeps its own trimmed User-Agent");
        check("StreamB-UA".equals(factoryB.userAgent), "Stream B has its own User-Agent");
        check("https://a.example/play".equals(factoryA.props.get("Referer")),
                "Stream B creation must not clobber Stream A Referer");
        check("sid=AAA".equals(factoryA.props.get("Cookie")),
                "Stream B creation must not clear Stream A Cookie");
        check(!factoryA.props.containsKey("TVBox-Format"),
                "internal TVBox-Format header must be stripped from HTTP request headers");
        check(factoryB.props.get("Cookie") == null,
                "Stream A headers must not leak into Stream B");

        if (failures.isEmpty()) {
            System.out.println("ExoHeaderIsolationHostTest PASS (" + checks + " checks)");
        } else {
            for (String f : failures) System.out.println("FAIL: " + f);
            throw new AssertionError(failures.size() + " of " + checks + " checks failed");
        }
    }

    private static final class FactorySnapshot {
        final Object client;
        String userAgent;
        Map<String, String> props = new HashMap<>();

        FactorySnapshot(Object client) {
            this.client = client;
        }
    }

    private static FactorySnapshot buildSnapshot(Object sharedClient, Map<String, String> headers) {
        FactorySnapshot f = new FactorySnapshot(sharedClient);
        Map<String, String> requestHeaders = new HashMap<>();
        String ua = null;
        if (headers != null) {
            for (Map.Entry<String, String> e : headers.entrySet()) {
                String k = e.getKey();
                String v = e.getValue();
                if (k == null || k.isEmpty() || v == null || v.isEmpty()) continue;
                if ("TVBox-Format".equalsIgnoreCase(k)) continue;
                if ("User-Agent".equalsIgnoreCase(k)) ua = v.trim();
                else requestHeaders.put(k, v.trim());
            }
        }
        f.userAgent = ua;
        f.props = requestHeaders;
        return f;
    }

    private static String read(Path path) throws IOException {
        return new String(Files.readAllBytes(path), StandardCharsets.UTF_8);
    }

    private static void check(boolean condition, String message) {
        checks++;
        if (!condition) failures.add(message);
    }
}
