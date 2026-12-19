import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;

import xyz.doikki.videoplayer.exo.HlsPrefetchDataSource;
import xyz.doikki.videoplayer.exo.HlsVodPlaylistParser;

/**
 * Host JVM regression guard for r115-r118 parallel HTTP/1.1 HLS segment prefetch & SmartMediaDns:
 * - Verifies VOD playlist parsing (relative, root-relative, query params, absolute URLs, CJK/spaces/brackets).
 * - Verifies master playlists, live streams (no ENDLIST/VOD), and BYTERANGE playlists safely bypass.
 * - Verifies HlsPrefetchDataSource.looksLikePlaylistUri() distinguishes .ts?token= with m3u8 in path vs .m3u8?token=.
 * - Verifies OkGoHelper builds a dedicated HTTP/1.1 multi-connection prefetch client with SmartMediaDns.
 * - Verifies ExoMediaSourceHelper wires HlsPrefetchDataSource and ExoMediaPlayer closes sessions on reset/release.
 */
public final class HlsPrefetchHostTest {

    private static int checks = 0;
    private static final List<String> failures = new ArrayList<>();

    public static void main(String[] args) throws Exception {
        Path root = Paths.get(args.length > 0 ? args[0] : ".");

        // 1. Live VOD playlist parser (real akua.girigirilove.com format)
        String vodM3u8 = "#EXTM3U\n"
                + "#EXT-X-VERSION:3\n"
                + "#EXT-X-TARGETDURATION:10\n"
                + "#EXT-X-MEDIA-SEQUENCE:0\n"
                + "#EXTINF:3.003200,\n"
                + "0000.ts\n"
                + "#EXTINF:3.003200,\n"
                + "0001.ts?token=abc\n"
                + "#EXTINF:8.175378,\n"
                + "/zijian/0002.ts\n"
                + "#EXTINF:7.424578,\n"
                + "https://cdn2.example.com/0003.ts\n"
                + "#EXT-X-ENDLIST\n";
        List<String> segs = HlsVodPlaylistParser.parseVodMediaPlaylist(
                "https://akua.girigirilove.com/zijian/oldanime/2026/07/cht/Test/10/playlist.m3u8", vodM3u8);
        check(segs.size() == 4, "VOD playlist should resolve 4 segments, got " + segs.size());
        check("https://akua.girigirilove.com/zijian/oldanime/2026/07/cht/Test/10/0000.ts".equals(segs.get(0)),
                "relative segment resolution");
        check("https://akua.girigirilove.com/zijian/oldanime/2026/07/cht/Test/10/0001.ts?token=abc".equals(segs.get(1)),
                "query parameter preservation");
        check("https://akua.girigirilove.com/zijian/0002.ts".equals(segs.get(2)),
                "root-relative segment resolution");
        check("https://cdn2.example.com/0003.ts".equals(segs.get(3)),
                "absolute segment URL preservation");

        // 2. Master playlist must bypass
        String masterM3u8 = "#EXTM3U\n"
                + "#EXT-X-STREAM-INF:BANDWIDTH=2500000,RESOLUTION=1920x1080\n"
                + "1080p/index.m3u8\n";
        check(HlsVodPlaylistParser.parseVodMediaPlaylist("https://a.example/master.m3u8", masterM3u8).isEmpty(),
                "master playlist must return empty (bypass)");

        // 3. Live playlist (no ENDLIST, no VOD type) must bypass
        String liveM3u8 = "#EXTM3U\n"
                + "#EXT-X-VERSION:3\n"
                + "#EXTINF:4.0,\n1.ts\n#EXTINF:4.0,\n2.ts\n#EXTINF:4.0,\n3.ts\n#EXTINF:4.0,\n4.ts\n";
        check(HlsVodPlaylistParser.parseVodMediaPlaylist("https://live.example/ch1.m3u8", liveM3u8).isEmpty(),
                "live playlist without ENDLIST/VOD must bypass");

        // 4. BYTERANGE playlist must bypass
        String byteRangeM3u8 = "#EXTM3U\n"
                + "#EXT-X-VERSION:4\n"
                + "#EXT-X-BYTERANGE:1000@0\n"
                + "#EXTINF:4.0,\nseg.mp4\n#EXTINF:4.0,\nseg.mp4\n#EXTINF:4.0,\nseg.mp4\n#EXTINF:4.0,\nseg.mp4\n"
                + "#EXT-X-ENDLIST\n";
        check(HlsVodPlaylistParser.parseVodMediaPlaylist("https://vod.example/br.m3u8", byteRangeM3u8).isEmpty(),
                "BYTERANGE playlist must bypass");

        // 5. VOD tag without ENDLIST is accepted
        String vodTagOnly = "#EXTM3U\n#EXT-X-PLAYLIST-TYPE:VOD\n"
                + "#EXTINF:4.0,\n0.ts\n#EXTINF:4.0,\n1.ts\n#EXTINF:4.0,\n2.ts\n#EXTINF:4.0,\n3.ts\n";
        check(HlsVodPlaylistParser.parseVodMediaPlaylist("https://vod.example/v.m3u8", vodTagOnly).size() == 4,
                "PLAYLIST-TYPE:VOD should be accepted");

        // 5b. r118: CJK, spaces, and brackets in base/segment URLs resolve cleanly without URI.create crash,
        // while preserving valid IPv6 authority brackets.
        String cjkM3u8 = "#EXTM3U\n"
                + "#EXT-X-VERSION:3\n"
                + "#EXTINF:4.0,\n"
                + "片段 [01].ts\n"
                + "#EXTINF:4.0,\n"
                + "sub dir/第 2 段.ts?tag=[hd]\n"
                + "#EXTINF:4.0,\n"
                + "/根路径/seg 03[a].ts\n"
                + "#EXTINF:4.0,\n"
                + "https://cdn.example.com/动漫 [1080p]/04.ts\n"
                + "#EXT-X-ENDLIST\n";
        List<String> cjkSegs = HlsVodPlaylistParser.parseVodMediaPlaylist(
                "https://cdn.example.com/番剧 [2026]/第 1 集/playlist.m3u8", cjkM3u8);
        check(cjkSegs.size() == 4, "CJK/space/bracket VOD playlist resolves 4 segments, got " + cjkSegs.size());
        check(cjkSegs.get(0).startsWith("https://cdn.example.com/") && cjkSegs.get(0).endsWith("%5B01%5D.ts")
                && !cjkSegs.get(0).contains(" "), "relative CJK+space+bracket encoded: " + cjkSegs.get(0));
        check(cjkSegs.get(1).contains("sub%20dir/") && cjkSegs.get(1).contains("?tag=%5Bhd%5D"),
                "nested space+CJK+query bracket encoded: " + cjkSegs.get(1));
        check(cjkSegs.get(2).contains("/seg%2003%5Ba%5D.ts"),
                "root-relative CJK+space+bracket encoded: " + cjkSegs.get(2));
        check(cjkSegs.get(3).contains("%5B1080p%5D/04.ts") && !cjkSegs.get(3).contains(" "),
                "absolute CJK+space+bracket encoded: " + cjkSegs.get(3));

        List<String> ipv6Segs = HlsVodPlaylistParser.parseVodMediaPlaylist(
                "http://[2001:db8::1]:8080/hls/playlist.m3u8", vodTagOnly);
        check(ipv6Segs.size() == 4 && ipv6Segs.get(0).equals("http://[2001:db8::1]:8080/hls/0.ts"),
                "IPv6 authority brackets preserved: " + (ipv6Segs.isEmpty() ? "empty" : ipv6Segs.get(0)));

        // 5c. r118: HlsPrefetchDataSource.looksLikePlaylistUri() via reflection
        Method looksLikePlaylist = HlsPrefetchDataSource.class.getDeclaredMethod(
                "looksLikePlaylistUri", String.class, String.class);
        looksLikePlaylist.setAccessible(true);
        check(!(Boolean) looksLikePlaylist.invoke(null,
                "https://cdn.example.com/m3u8/0001.ts?token=abc", null),
                ".ts?token=abc with m3u8 in path must NOT look like playlist");
        check(!(Boolean) looksLikePlaylist.invoke(null,
                "https://cdn.example.com/m3u8/seg01.m4s?token=m3u8", null),
                ".m4s with m3u8 in path/query must NOT look like playlist");
        check(!(Boolean) looksLikePlaylist.invoke(null,
                "https://cdn.example.com/m3u8/enc.key?token=abc", null),
                ".key with m3u8 in path must NOT look like playlist");
        check((Boolean) looksLikePlaylist.invoke(null,
                "https://cdn.example.com/vod/index.m3u8?token=abc", null),
                ".m3u8?token=abc MUST look like playlist");
        check((Boolean) looksLikePlaylist.invoke(null,
                "https://cdn.example.com/stream/play?type=hls&id=42", null),
                "type=hls query param MUST look like playlist");
        check((Boolean) looksLikePlaylist.invoke(null,
                "https://cdn.example.com/opaque/stream123", "https://cdn.example.com/opaque/stream123"),
                "exact initialPlaylistUri match MUST look like playlist");

        // 6. Wiring invariants across OkGoHelper, ExoMediaSourceHelper, ExoMediaPlayer, HlsPrefetchEngine, SmartMediaDns
        String okGo = read(root.resolve("app/src/main/java/com/github/tvbox/osc/util/OkGoHelper.java"));
        String helper = read(root.resolve("player/src/main/java/xyz/doikki/videoplayer/exo/ExoMediaSourceHelper.java"));
        String player = read(root.resolve("player/src/main/java/xyz/doikki/videoplayer/exo/ExoMediaPlayer.java"));
        String engine = read(root.resolve("player/src/main/java/xyz/doikki/videoplayer/exo/HlsPrefetchEngine.java"));
        String dns = read(root.resolve("player/src/main/java/xyz/doikki/videoplayer/exo/SmartMediaDns.java"));

        check(okGo.contains("Protocol.HTTP_1_1"),
                "OkGoHelper prefetch client must force HTTP/1.1 to open independent TCP connections");
        check(okGo.contains("SmartMediaDns"),
                "OkGoHelper must install SmartMediaDns on media clients");
        check(okGo.contains("setPrefetchClient(prefetchClient)"),
                "OkGoHelper must register prefetchClient on ExoMediaSourceHelper");
        check(helper.contains("new HlsPrefetchDataSource.Factory("),
                "ExoMediaSourceHelper must wrap HLS DataSource with HlsPrefetchDataSource");
        check(helper.contains("ExoTransferSpeedTracker.get().recordBytes("),
                "HLS prefetch workers must feed real network bytes to ExoTransferSpeedTracker");
        check(helper.contains("owner.closeActivePrefetch()") && helper.contains("owner.replace(engine)"),
                "ExoMediaSourceHelper must expose and call closeActivePrefetch()");
        check(player.contains("hlsSession.closeActivePrefetch()") && player.contains("getMediaSource(hlsSession,"),
                "ExoMediaPlayer must close active HLS prefetch on reset/release");
        check(engine.contains("DEFAULT_MAX_CACHE_BYTES = 24L * 1024L * 1024L"),
                "HlsPrefetchEngine must enforce 24 MiB RAM cache ceiling");
        check(engine.contains("runHedgeDownload("),
                "HlsPrefetchEngine must support straggler hedging");
        check(dns.contains("FAILURE_COOLDOWN_MS") && dns.contains("Inet4Address"),
                "SmartMediaDns must prefer IPv4 and apply failure cooldown");
        check(dns.contains("isFakeIp") && dns.contains("fallbackResolver"),
                "SmartMediaDns must detect 198.18.0.0/15 Fake-IPs and support direct DoH fallback");
        check(engine.contains("CONSECUTIVE_FAILURE_BREAKER") && engine.contains("ThreadPoolExecutor"),
                "HlsPrefetchEngine must use dynamic bounded pool and consecutive failure circuit breaker");
        check(player.contains("isNetworkIoError") && player.contains("onNetworkFailure"),
                "ExoMediaPlayer must flush connections and avoid retryAsHls loop on HLS network timeout");
        check(okGo.contains("createDirectDohFallbackDns") && okGo.contains("setSmartMediaDns(smartMediaDns)"),
                "OkGoHelper must wire direct IP-bootstrap DoH fallback into SmartMediaDns");

        if (failures.isEmpty()) {
            System.out.println("HlsPrefetchHostTest PASS (" + checks + " checks)");
        } else {
            for (String f : failures) System.out.println("FAIL: " + f);
            throw new AssertionError(failures.size() + " of " + checks + " checks failed");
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
