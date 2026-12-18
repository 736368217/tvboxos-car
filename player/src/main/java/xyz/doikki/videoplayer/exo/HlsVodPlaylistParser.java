package xyz.doikki.videoplayer.exo;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Pure-Java VOD HLS media playlist parser used by {@link HlsPrefetchEngine}.
 *
 * <p>Kept dependency-free (zero Android / OkHttp imports) so host JVM tests can verify
 * playlist parsing, relative URL resolution, live/master/byterange bypass directly.</p>
 */
public final class HlsVodPlaylistParser {

    private static final char[] HEX = "0123456789ABCDEF".toCharArray();

    private HlsVodPlaylistParser() {
    }

    public static List<String> parseVodMediaPlaylist(String baseUrl, String body) {
        if (baseUrl == null || body == null || body.isEmpty()) return Collections.emptyList();
        boolean hasExtInf = false;
        boolean hasEndList = false;
        boolean isVod = false;
        List<String> rawSegs = new ArrayList<>();
        String[] lines = body.split("\\r?\\n");
        for (String rawLine : lines) {
            String line = rawLine.trim();
            if (line.isEmpty()) continue;
            if (line.startsWith("#")) {
                if (line.startsWith("#EXT-X-STREAM-INF")) {
                    // Master playlist: wait for variant media playlist.
                    return Collections.emptyList();
                }
                if (line.startsWith("#EXT-X-BYTERANGE")) {
                    // Byte-range HLS shares one URI across ranges: let ExoPlayer handle natively.
                    return Collections.emptyList();
                }
                if (line.startsWith("#EXTINF:")) {
                    hasExtInf = true;
                } else if (line.startsWith("#EXT-X-ENDLIST")) {
                    hasEndList = true;
                } else if (line.startsWith("#EXT-X-PLAYLIST-TYPE:") && line.toUpperCase().contains("VOD")) {
                    isVod = true;
                }
                continue;
            }
            if (hasExtInf) {
                rawSegs.add(line);
            }
        }
        if (!hasExtInf || (!hasEndList && !isVod) || rawSegs.size() < 4) {
            return Collections.emptyList();
        }
        URI base;
        try {
            base = URI.create(sanitizeForUri(baseUrl));
        } catch (IllegalArgumentException e) {
            return Collections.emptyList();
        }
        List<String> resolved = new ArrayList<>(rawSegs.size());
        for (String seg : rawSegs) {
            try {
                String full = base.resolve(sanitizeForUri(seg)).toString();
                if (full.startsWith("http://") || full.startsWith("https://")) {
                    resolved.add(full);
                }
            } catch (IllegalArgumentException ignored) {
                // Skip malformed entry
            }
        }
        return resolved.size() >= 4 ? resolved : Collections.emptyList();
    }

    /**
     * Percent-encodes spaces, CJK/non-ASCII characters, and path/query brackets so
     * {@link URI#create(String)} and {@link URI#resolve(String)} succeed on real-world CDN URLs
     * without altering valid IPv6 authority literals or already-encoded sequences.
     */
    public static String sanitizeForUri(String raw) {
        if (raw == null || raw.isEmpty()) return raw;
        int authorityStart = -1;
        int authorityEnd = -1;
        int schemeIdx = raw.indexOf("://");
        if (schemeIdx > 0) {
            authorityStart = schemeIdx + 3;
            authorityEnd = raw.length();
            for (int i = authorityStart; i < raw.length(); i++) {
                char c = raw.charAt(i);
                if (c == '/' || c == '?' || c == '#') {
                    authorityEnd = i;
                    break;
                }
            }
        }

        StringBuilder sb = null;
        int len = raw.length();
        for (int i = 0; i < len; i++) {
            char c = raw.charAt(i);
            boolean inAuthority = authorityStart >= 0 && i >= authorityStart && i < authorityEnd;
            if (!needsEncoding(c, inAuthority)) {
                if (sb != null) sb.append(c);
                continue;
            }
            if (sb == null) {
                sb = new StringBuilder(len + 16);
                sb.append(raw, 0, i);
            }
            if (Character.isHighSurrogate(c) && i + 1 < len && Character.isLowSurrogate(raw.charAt(i + 1))) {
                byte[] utf8 = raw.substring(i, i + 2).getBytes(StandardCharsets.UTF_8);
                appendPercentEncoded(sb, utf8);
                i++;
            } else {
                byte[] utf8 = String.valueOf(c).getBytes(StandardCharsets.UTF_8);
                appendPercentEncoded(sb, utf8);
            }
        }
        return sb != null ? sb.toString() : raw;
    }

    private static boolean needsEncoding(char c, boolean inAuthority) {
        if (c <= 0x20 || c >= 0x7F) return true;
        if (c == '[' || c == ']') return !inAuthority;
        switch (c) {
            case '<':
            case '>':
            case '"':
            case '{':
            case '}':
            case '|':
            case '\\':
            case '^':
            case '`':
                return true;
            default:
                return false;
        }
    }

    private static void appendPercentEncoded(StringBuilder sb, byte[] bytes) {
        for (byte b : bytes) {
            int v = b & 0xFF;
            sb.append('%');
            sb.append(HEX[(v >>> 4) & 0x0F]);
            sb.append(HEX[v & 0x0F]);
        }
    }
}
