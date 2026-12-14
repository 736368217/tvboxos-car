package xyz.doikki.videoplayer.exo;

import java.net.URI;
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
            base = URI.create(baseUrl);
        } catch (IllegalArgumentException e) {
            return Collections.emptyList();
        }
        List<String> resolved = new ArrayList<>(rawSegs.size());
        for (String seg : rawSegs) {
            try {
                String full = base.resolve(seg).toString();
                if (full.startsWith("http://") || full.startsWith("https://")) {
                    resolved.add(full);
                }
            } catch (IllegalArgumentException ignored) {
                // Skip malformed entry
            }
        }
        return resolved.size() >= 4 ? resolved : Collections.emptyList();
    }
}
