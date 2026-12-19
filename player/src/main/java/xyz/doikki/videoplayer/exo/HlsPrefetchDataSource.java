package xyz.doikki.videoplayer.exo;

import android.net.Uri;

import androidx.annotation.Nullable;

import com.google.android.exoplayer2.C;
import com.google.android.exoplayer2.upstream.BaseDataSource;
import com.google.android.exoplayer2.upstream.DataSource;
import com.google.android.exoplayer2.upstream.DataSpec;
import com.google.android.exoplayer2.upstream.HttpDataSource;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Transparent ExoPlayer {@link DataSource} wrapping an upstream {@link HttpDataSource} with
 * {@link HlsPrefetchEngine}:
 * <ul>
 *   <li>Intercepts VOD {@code .m3u8} media playlists to register segments and trigger parallel
 *       HTTP/1.1 prefetching immediately.</li>
 *   <li>Serves prefetched / in-flight segments progressively from RAM without double-counting
 *       bytes in {@link ExoTransferSpeedTracker}.</li>
 *   <li>Passes live streams, master playlists, AES keys, subtitles, and fallback reads cleanly
 *       through upstream {@link HttpDataSource}.</li>
 * </ul>
 */
public final class HlsPrefetchDataSource extends BaseDataSource {

    private static final int MAX_PLAYLIST_CAPTURE_BYTES = 2 * 1024 * 1024;

    public static final class Factory implements DataSource.Factory {
        private final HttpDataSource.Factory upstreamFactory;
        private final HlsPrefetchEngine engine;
        @Nullable
        private final String initialPlaylistUri;
        @Nullable
        private final String userAgent;
        private final Map<String, String> headers;

        public Factory(HttpDataSource.Factory upstreamFactory,
                       HlsPrefetchEngine engine,
                       @Nullable String initialPlaylistUri,
                       @Nullable String userAgent,
                       @Nullable Map<String, String> headers) {
            this.upstreamFactory = upstreamFactory;
            this.engine = engine;
            this.initialPlaylistUri = initialPlaylistUri;
            this.userAgent = userAgent;
            this.headers = headers != null ? headers : Collections.emptyMap();
        }

        @Override
        public DataSource createDataSource() {
            return new HlsPrefetchDataSource(
                    upstreamFactory.createDataSource(), engine, initialPlaylistUri, userAgent, headers);
        }
    }

    private final HttpDataSource upstream;
    private final HlsPrefetchEngine engine;
    @Nullable
    private final String initialPlaylistUri;
    @Nullable
    private final String userAgent;
    private final Map<String, String> headers;

    // Active mode for current open() call
    private boolean opened;
    private boolean usingUpstream;
    private byte[] playlistBytes;
    private int playlistPos;
    private Map<String, List<String>> playlistResponseHeaders = Collections.emptyMap();
    private HlsPrefetchEngine.SegmentEntry segmentEntry;
    private long segmentReadPos;
    private long segmentRemaining = C.LENGTH_UNSET;
    @Nullable
    private Uri currentUri;

    private HlsPrefetchDataSource(HttpDataSource upstream,
                                  HlsPrefetchEngine engine,
                                  @Nullable String initialPlaylistUri,
                                  @Nullable String userAgent,
                                  Map<String, String> headers) {
        super(true);
        this.upstream = upstream;
        this.engine = engine;
        this.initialPlaylistUri = initialPlaylistUri;
        this.userAgent = userAgent;
        this.headers = headers;
    }

    @Override
    public long open(DataSpec dataSpec) throws IOException {
        resetState();
        currentUri = dataSpec.uri;
        String uriStr = dataSpec.uri.toString();

        // 1. Known VOD segment -> serve from parallel sliding-window prefetch engine
        if (!engine.isClosed() && engine.lookupIndex(uriStr) >= 0) {
            HlsPrefetchEngine.SegmentEntry entry = engine.acquireSegment(uriStr);
            if (entry != null) {
                segmentEntry = entry;
                segmentReadPos = dataSpec.position;
                segmentRemaining = dataSpec.length;
                opened = true;
                transferInitializing(dataSpec);
                transferStarted(dataSpec);
                if (dataSpec.length != C.LENGTH_UNSET) {
                    return dataSpec.length;
                }
                long knownLen = entry.getKnownContentLength();
                if (knownLen >= 0 && dataSpec.position <= knownLen) {
                    return knownLen - dataSpec.position;
                }
                return C.LENGTH_UNSET;
            }
        }

        // 2. Candidate HLS playlist -> fetch via upstream, capture UTF-8 body, register segments
        if (!engine.isClosed() && dataSpec.position == 0 && looksLikePlaylistUri(uriStr, initialPlaylistUri)) {
            long upstreamLen = upstream.open(dataSpec);
            Uri finalUri = upstream.getUri();
            if (finalUri != null) {
                currentUri = finalUri;
            }
            playlistResponseHeaders = upstream.getResponseHeaders();
            if (upstreamLen <= MAX_PLAYLIST_CAPTURE_BYTES) {
                try {
                    ByteArrayOutputStream baos = new ByteArrayOutputStream(
                            upstreamLen > 0 ? (int) upstreamLen : 16 * 1024);
                    byte[] buf = new byte[16 * 1024];
                    int n;
                    boolean tooLarge = false;
                    while ((n = upstream.read(buf, 0, buf.length)) != C.RESULT_END_OF_INPUT) {
                        if (n > 0) {
                            if (baos.size() + n > MAX_PLAYLIST_CAPTURE_BYTES) {
                                tooLarge = true;
                                break;
                            }
                            baos.write(buf, 0, n);
                        }
                    }
                    upstream.close();
                    if (!tooLarge) {
                        playlistBytes = baos.toByteArray();
                        playlistPos = 0;
                        opened = true;
                        String text = new String(playlistBytes, StandardCharsets.UTF_8);
                        if (text.contains("#EXTM3U")) {
                            engine.registerPlaylist(currentUri.toString(), text, userAgent, headers);
                        }
                        transferInitializing(dataSpec);
                        transferStarted(dataSpec);
                        return playlistBytes.length;
                    }
                } catch (IOException e) {
                    try { upstream.close(); } catch (IOException ignored) {}
                    throw e;
                }
                // Too large for playlist capture -> reopen cleanly as pass-through
                return openPassThrough(dataSpec);
            }
            // Length > 2 MiB -> definitely not a playlist, keep upstream open as pass-through
            usingUpstream = true;
            opened = true;
            return upstreamLen;
        }

        // 3. Everything else (keys, subtitles, live, non-HLS) -> direct upstream pass-through
        return openPassThrough(dataSpec);
    }

    private long openPassThrough(DataSpec dataSpec) throws IOException {
        usingUpstream = true;
        opened = true;
        long len = upstream.open(dataSpec);
        Uri finalUri = upstream.getUri();
        if (finalUri != null) {
            currentUri = finalUri;
        }
        return len;
    }

    @Override
    public int read(byte[] buffer, int offset, int length) throws IOException {
        if (length == 0) return 0;

        if (usingUpstream) {
            int count = upstream.read(buffer, offset, length);
            engine.readProgress().record(count);
            return count;
        }

        if (playlistBytes != null) {
            if (playlistPos >= playlistBytes.length) {
                return C.RESULT_END_OF_INPUT;
            }
            int toCopy = Math.min(length, playlistBytes.length - playlistPos);
            System.arraycopy(playlistBytes, playlistPos, buffer, offset, toCopy);
            playlistPos += toCopy;
            bytesTransferred(toCopy);
            return toCopy;
        }

        if (segmentEntry != null) {
            if (segmentRemaining == 0) {
                return C.RESULT_END_OF_INPUT;
            }
            int want = segmentRemaining != C.LENGTH_UNSET
                    ? (int) Math.min(length, segmentRemaining)
                    : length;
            int n = segmentEntry.readAt(segmentReadPos, buffer, offset, want,
                    () -> engine.maybeHedge(segmentEntry));
            if (n < 0) {
                return C.RESULT_END_OF_INPUT;
            }
            segmentReadPos += n;
            engine.readProgress().record(n);
            if (segmentRemaining != C.LENGTH_UNSET) {
                segmentRemaining -= n;
            }
            bytesTransferred(n);
            return n;
        }

        return C.RESULT_END_OF_INPUT;
    }

    @Nullable
    @Override
    public Uri getUri() {
        return usingUpstream ? upstream.getUri() : currentUri;
    }

    @Override
    public Map<String, List<String>> getResponseHeaders() {
        if (usingUpstream) {
            return upstream.getResponseHeaders();
        }
        return playlistResponseHeaders;
    }

    @Override
    public void close() throws IOException {
        try {
            if (usingUpstream) {
                upstream.close();
            }
        } finally {
            if (segmentEntry != null) {
                engine.releaseReader(segmentEntry);
            }
            if (opened && !usingUpstream) {
                transferEnded();
            }
            resetState();
        }
    }

    private void resetState() {
        opened = false;
        usingUpstream = false;
        playlistBytes = null;
        playlistPos = 0;
        playlistResponseHeaders = Collections.emptyMap();
        segmentEntry = null;
        segmentReadPos = 0L;
        segmentRemaining = C.LENGTH_UNSET;
        currentUri = null;
    }

    private static boolean looksLikePlaylistUri(String uri, @Nullable String initialPlaylistUri) {
        if (initialPlaylistUri != null && initialPlaylistUri.equals(uri)) {
            return true;
        }
        String lower = uri.toLowerCase(Locale.ROOT);
        String pathOnly = lower;
        int qIdx = pathOnly.indexOf('?');
        if (qIdx >= 0) {
            pathOnly = pathOnly.substring(0, qIdx);
        }
        int fIdx = pathOnly.indexOf('#');
        if (fIdx >= 0) {
            pathOnly = pathOnly.substring(0, fIdx);
        }
        // Exclude obvious segment extensions (even when query params are present, e.g. 0001.ts?token=...)
        if (pathOnly.endsWith(".ts") || pathOnly.endsWith(".m4s") || pathOnly.endsWith(".mp4")
                || pathOnly.endsWith(".aac") || pathOnly.endsWith(".key")) {
            return false;
        }
        return pathOnly.contains(".m3u8") || pathOnly.contains("m3u8")
                || lower.contains("type=hls") || lower.contains("format=hls");
    }
}
