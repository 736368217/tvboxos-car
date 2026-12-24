package xyz.doikki.videoplayer.exo;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import okhttp3.Call;
import okhttp3.Dns;
import okhttp3.EventListener;
import okhttp3.Interceptor;
import okhttp3.Protocol;

/**
 * Multi-IP aware DNS resolver for media streaming & parallel HLS prefetch.
 *
 * <p>Solves two real-car streaming bottlenecks observed on multi-edge CDN hosts
 * (e.g. Cloudflare reverse-proxy hosts returning 8-9 IPv4 addresses where one or more
 * edges time out or congest) and car-VPN Fake-IP blackholes ({@code 198.18.0.0/15}):
 * <ol>
 *   <li>Caches normal DNS lookups briefly (60s), prefers IPv4 ahead of IPv6, and
 *       <b>never caches RFC 2544 Fake-IPs</b> ({@code 198.18.0.0/15}) so Clash/VPN restarts
 *       never pin stale mappings.</li>
 *   <li>Rotates healthy IPs round-robin across concurrent HTTP/1.1 prefetch connections,
 *       evicts stale DNS entries on connect failure, and applies a 60s cooldown penalty.</li>
 *   <li>When a Fake-IP or all system-DNS IPs for a host fail to connect, automatically
 *       switches that host to the optional direct IP-bootstrap DoH fallback resolver for
 *       60s so dead Clash/VPN routes self-heal without restarting the app.</li>
 * </ol>
 */
public final class SmartMediaDns implements Dns {

    static final long CACHE_TTL_MS = 60_000L;
    static final long FAILURE_COOLDOWN_MS = 60_000L;
    /** Dead Clash/VPN Fake-IPs (198.18.0.0/15) stay stale for hours; keep DoH fallback sticky longer. */
    static final long FAKE_IP_FALLBACK_COOLDOWN_MS = 10 * 60_000L;

    public interface Clock {
        long nowMs();
    }

    private static final Clock MONOTONIC_CLOCK = () -> System.nanoTime() / 1_000_000L;

    private static final class CacheEntry {
        final List<InetAddress> addresses;
        final long expiresAtMs;

        CacheEntry(List<InetAddress> addresses, long expiresAtMs) {
            this.addresses = addresses;
            this.expiresAtMs = expiresAtMs;
        }
    }

    private final Dns delegate;
    private final Dns fallbackResolver;
    private final Clock clock;
    private final ConcurrentHashMap<String, CacheEntry> cache = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, CacheEntry> fallbackCache = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Long> penalizedUntilMs = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Long> fallbackModeUntilMs = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Boolean> fakeIpFallbackHosts = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, AtomicInteger> cursors = new ConcurrentHashMap<>();

    public SmartMediaDns(Dns delegate) {
        this(delegate, null, MONOTONIC_CLOCK);
    }

    public SmartMediaDns(Dns delegate, Clock clock) {
        this(delegate, null, clock);
    }

    public SmartMediaDns(Dns delegate, Dns fallbackResolver, Clock clock) {
        this.delegate = delegate != null ? delegate : Dns.SYSTEM;
        this.fallbackResolver = fallbackResolver;
        this.clock = clock != null ? clock : MONOTONIC_CLOCK;
    }

    /** Returns true for RFC 2544 benchmark / Clash Fake-IP addresses ({@code 198.18.0.0/15}). */
    public static boolean isFakeIp(InetAddress addr) {
        if (!(addr instanceof Inet4Address)) return false;
        byte[] b = addr.getAddress();
        if (b == null || b.length != 4) return false;
        int b0 = b[0] & 0xFF;
        int b1 = b[1] & 0xFF;
        return b0 == 198 && (b1 == 18 || b1 == 19);
    }

    public static boolean isFakeIpString(String ipAddress) {
        return ipAddress != null && (ipAddress.startsWith("198.18.") || ipAddress.startsWith("198.19."));
    }

    @Override
    public List<InetAddress> lookup(String hostname) throws UnknownHostException {
        long now = clock.nowMs();
        String hostKey = normalizeHost(hostname);

        // If a Fake-IP or all system IPs recently failed for this host, use direct DoH fallback
        // directly without blocking on a potentially dead delegate.lookup().
        boolean fallbackAttempted = false;
        List<InetAddress> pool = new ArrayList<>();
        Long fbUntil = fallbackModeUntilMs.get(hostKey);
        if (fallbackResolver != null && fbUntil != null) {
            if (fbUntil > now) {
                fallbackAttempted = true;
                List<InetAddress> fallbackIps = tryResolveFallback(hostname, hostKey, now);
                if (fallbackIps != null && !fallbackIps.isEmpty()) {
                    for (InetAddress addr : fallbackIps) {
                        if (!isFakeIp(addr) && !pool.contains(addr)) {
                            pool.add(addr);
                        }
                    }
                }
            } else {
                fallbackModeUntilMs.remove(hostKey, fbUntil);
            }
        }

        UnknownHostException primaryError = null;
        if (pool.isEmpty()) {
            try {
                List<InetAddress> resolved = getCachedOrResolve(hostname, hostKey, now);
                if (resolved != null) {
                    for (InetAddress addr : resolved) {
                        if (!pool.contains(addr)) {
                            pool.add(addr);
                        }
                    }
                }
            } catch (UnknownHostException uhe) {
                primaryError = uhe;
            }
        }

        if (pool.isEmpty()) {
            if (fallbackResolver != null && !fallbackAttempted) {
                List<InetAddress> lastChance = tryResolveFallback(hostname, hostKey, now);
                if (lastChance != null && !lastChance.isEmpty()) {
                    for (InetAddress addr : lastChance) {
                        if (!isFakeIp(addr) && !pool.contains(addr)) {
                            pool.add(addr);
                        }
                    }
                }
            }
            if (pool.isEmpty()) {
                throw primaryError != null ? primaryError : new UnknownHostException("Empty DNS result for " + hostname);
            }
        }
        if (pool.size() <= 1) {
            return pool;
        }

        List<InetAddress> healthy = new ArrayList<>(pool.size());
        List<InetAddress> penalized = new ArrayList<>();
        for (InetAddress addr : pool) {
            String key = penaltyKey(hostKey, addr.getHostAddress());
            Long until = penalizedUntilMs.get(key);
            if (until != null && until > now) {
                penalized.add(addr);
            } else {
                if (until != null) {
                    penalizedUntilMs.remove(key, until);
                }
                healthy.add(addr);
            }
        }

        List<InetAddress> healthyV4 = new ArrayList<>(healthy.size());
        List<InetAddress> healthyV6 = new ArrayList<>();
        for (InetAddress addr : healthy) {
            if (addr instanceof Inet4Address) {
                healthyV4.add(addr);
            } else {
                healthyV6.add(addr);
            }
        }

        int seq = cursorFor(hostKey).getAndIncrement();
        List<InetAddress> ordered = new ArrayList<>(pool.size());
        appendRotated(ordered, healthyV4, seq);
        appendRotated(ordered, healthyV6, seq);
        // Keep penalized IPs at the tail as last-resort fallback so a transient outage never dead-ends.
        ordered.addAll(penalized);
        return ordered;
    }

    public boolean hasActiveFallback(String hostname) {
        Long until = fallbackModeUntilMs.get(normalizeHost(hostname));
        return until != null && until > clock.nowMs();
    }

    public void reportFailure(String hostname, String ipAddress) {
        if (hostname == null || ipAddress == null || ipAddress.isEmpty()) return;
        long now = clock.nowMs();
        String hostKey = normalizeHost(hostname);
        penalizedUntilMs.put(penaltyKey(hostKey, ipAddress), now + FAILURE_COOLDOWN_MS);
        // Evaluate whether all known cached IPs are now penalized BEFORE removing the cache entry.
        boolean allPenalized = allCachedPenalized(hostKey, now);
        // Evict stale DNS cache immediately so the next retry re-resolves fresh IPs.
        cache.remove(hostKey);
        // If a Clash/VPN Fake-IP failed OR all known system IPs for this host are now penalized,
        // activate direct DoH fallback so dead Fake-IP routes self-heal.
        boolean fakeIp = isFakeIpString(ipAddress);
        if (fallbackResolver != null && (fakeIp || allPenalized)) {
            long cooldown = fakeIp ? FAKE_IP_FALLBACK_COOLDOWN_MS : FAILURE_COOLDOWN_MS;
            if (fakeIp) {
                fakeIpFallbackHosts.put(hostKey, Boolean.TRUE);
            }
            Long prev = fallbackModeUntilMs.put(hostKey, now + cooldown);
            if (prev == null || prev <= now) {
                logInfo("doh_fallback_active host=" + hostKey + " failedIp=" + ipAddress
                        + " fakeIp=" + fakeIp + " allPenalized=" + allPenalized
                        + " cooldownMs=" + cooldown);
            }
        }
    }

    private static void logInfo(String message) {
        try { android.util.Log.i("SmartMediaDns", message); } catch (RuntimeException ignored) { /* host JVM */ }
    }

    public void reportSuccess(String hostname, String ipAddress) {
        if (hostname == null || ipAddress == null || ipAddress.isEmpty()) return;
        String hostKey = normalizeHost(hostname);
        penalizedUntilMs.remove(penaltyKey(hostKey, ipAddress));
        // If direct DoH is actively succeeding for a host whose system DNS returned a dead Fake-IP,
        // slide the DoH fallback window forward so a long episode never falls back into 198.18.x.x mid-stream.
        if (!isFakeIpString(ipAddress) && Boolean.TRUE.equals(fakeIpFallbackHosts.get(hostKey))) {
            long now = clock.nowMs();
            Long until = fallbackModeUntilMs.get(hostKey);
            if (until != null && until > now) {
                fallbackModeUntilMs.put(hostKey, now + FAKE_IP_FALLBACK_COOLDOWN_MS);
            }
        }
    }

    public void evictHost(String hostname) {
        if (hostname == null || hostname.isEmpty()) {
            clearCache();
            return;
        }
        String hostKey = normalizeHost(hostname);
        cache.remove(hostKey);
        fallbackCache.remove(hostKey);
        fallbackModeUntilMs.remove(hostKey);
        fakeIpFallbackHosts.remove(hostKey);
        String prefix = hostKey + "|";
        for (String key : penalizedUntilMs.keySet()) {
            if (key.startsWith(prefix)) {
                penalizedUntilMs.remove(key);
            }
        }
    }

    /**
     * Evicts cached DNS entries on automatic HLS stall/circuit recovery WITHOUT wiping an active
     * Fake-IP DoH fallback (otherwise recovery immediately reconnects to the dead 198.18.x.x Fake-IP).
     */
    public void evictHostPreservingFakeIpFallback(String hostname) {
        if (hostname == null || hostname.isEmpty()) {
            cache.clear();
            fallbackCache.clear();
            penalizedUntilMs.clear();
            return;
        }
        String hostKey = normalizeHost(hostname);
        cache.remove(hostKey);
        fallbackCache.remove(hostKey);
        if (!Boolean.TRUE.equals(fakeIpFallbackHosts.get(hostKey))) {
            fallbackModeUntilMs.remove(hostKey);
        }
        String prefix = hostKey + "|";
        for (String key : penalizedUntilMs.keySet()) {
            if (key.startsWith(prefix)) {
                penalizedUntilMs.remove(key);
            }
        }
    }

    public void clearCache() {
        cache.clear();
        fallbackCache.clear();
        fallbackModeUntilMs.clear();
        fakeIpFallbackHosts.clear();
        penalizedUntilMs.clear();
    }

    /** One typed tag per site GET. An earlier failure, a read timeout, or a concurrent
     * request for the same host must never authorize a second request. */
    public static final class SiteAttempt {
        private volatile boolean hadConnectFailure;
        private volatile boolean requestSent;
    }

    public Interceptor siteRetryInterceptor() {
        return chain -> {
            Call call = chain.call();
            okhttp3.Request request = chain.request();
            SiteAttempt attempt = call.request().tag(SiteAttempt.class);
            if (attempt == null || !"GET".equals(request.method())) return chain.proceed(request);
            attempt.hadConnectFailure = false;
            attempt.requestSent = false;
            try {
                return chain.proceed(request);
            } catch (java.net.SocketException | java.net.SocketTimeoutException
                     | javax.net.ssl.SSLException failure) {
                if (!attempt.hadConnectFailure || attempt.requestSent
                        || call.isCanceled() || Thread.currentThread().isInterrupted()
                        || !hasActiveFallback(request.url().host())) throw failure;
                logInfo("site_retry_doh host=" + request.url().host() + " err=" + failure.getClass().getSimpleName());
                attempt.hadConnectFailure = false;
                attempt.requestSent = false;
                return chain.proceed(request);
            }
        };
    }

    /** Attaches automatic per-IP connect-failure penalty & success recovery to an OkHttpClient. */
    public EventListener.Factory createEventListenerFactory() {
        return new EventListener.Factory() {
            @Override
            public EventListener create(Call call) {
                final SiteAttempt attempt = call.request().tag(SiteAttempt.class);
                return new EventListener() {
                    private String host = call.request().url().host();
                    private String lastDirectIp = null;
                    private boolean tlsInProgress = false;

                    @Override public void dnsStart(Call c, String domainName) {
                        // A CDN hop or redirect may be connecting to a different host.
                        host = domainName;
                    }

                    @Override
                    public void connectStart(Call c, InetSocketAddress inetSocketAddress, Proxy proxy) {
                        tlsInProgress = false;
                        if (proxy == null || proxy.type() == Proxy.Type.DIRECT) {
                            InetAddress addr = inetSocketAddress != null ? inetSocketAddress.getAddress() : null;
                            lastDirectIp = addr != null ? addr.getHostAddress() : null;
                        } else {
                            lastDirectIp = null;
                        }
                    }

                    @Override
                    public void secureConnectStart(Call c) {
                        tlsInProgress = true;
                    }

                    @Override
                    public void secureConnectEnd(Call c, okhttp3.Handshake handshake) {
                        tlsInProgress = false;
                    }

                    @Override
                    public void requestHeadersStart(Call c) {
                        if (attempt != null) attempt.requestSent = true;
                    }

                    @Override
                    public void connectEnd(Call c, InetSocketAddress inetSocketAddress,
                                           Proxy proxy, Protocol protocol) {
                        if (proxy == null || proxy.type() == Proxy.Type.DIRECT) {
                            InetAddress addr = inetSocketAddress != null ? inetSocketAddress.getAddress() : null;
                            if (addr != null) {
                                reportSuccess(host, addr.getHostAddress());
                            }
                        }
                    }

                    @Override
                    public void connectFailed(Call c, InetSocketAddress inetSocketAddress,
                                              Proxy proxy, Protocol protocol, java.io.IOException ioe) {
                        tlsInProgress = false;
                        if (!c.isCanceled() && (proxy == null || proxy.type() == Proxy.Type.DIRECT)) {
                            InetAddress addr = inetSocketAddress != null ? inetSocketAddress.getAddress() : null;
                            if (addr != null) {
                                if (attempt != null) attempt.hadConnectFailure = true;
                                reportFailure(host, addr.getHostAddress());
                            }
                        }
                    }

                    @Override
                    public void callFailed(Call c, java.io.IOException ioe) {
                        if (tlsInProgress && !c.isCanceled() && lastDirectIp != null) {
                            tlsInProgress = false;
                            if (attempt != null) attempt.hadConnectFailure = true;
                            reportFailure(host, lastDirectIp);
                        }
                    }
                };
            }
        };
    }

    private boolean allCachedPenalized(String hostKey, long now) {
        CacheEntry entry = cache.get(hostKey);
        if (entry == null || entry.addresses.isEmpty()) return true;
        for (InetAddress addr : entry.addresses) {
            Long until = penalizedUntilMs.get(penaltyKey(hostKey, addr.getHostAddress()));
            if (until == null || until <= now) return false;
        }
        return true;
    }

    private List<InetAddress> tryResolveFallback(String hostname, String hostKey, long now) {
        CacheEntry entry = fallbackCache.get(hostKey);
        if (entry != null && entry.expiresAtMs > now && !entry.addresses.isEmpty()) {
            return entry.addresses;
        }
        try {
            List<InetAddress> raw = fallbackResolver.lookup(hostname);
            if (raw == null || raw.isEmpty()) return null;
            List<InetAddress> sorted = preferIpv4(raw);
            fallbackCache.put(hostKey, new CacheEntry(sorted, now + CACHE_TTL_MS));
            return sorted;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private List<InetAddress> getCachedOrResolve(String hostname, String hostKey, long now) throws UnknownHostException {
        CacheEntry entry = cache.get(hostKey);
        if (entry != null && entry.expiresAtMs > now && !entry.addresses.isEmpty()) {
            return entry.addresses;
        }
        List<InetAddress> raw = delegate.lookup(hostname);
        if (raw == null || raw.isEmpty()) {
            throw new UnknownHostException("Empty DNS result for " + hostname);
        }
        List<InetAddress> unmodifiable = preferIpv4(raw);
        // Never cache RFC 2544 Clash Fake-IPs (198.18.0.0/15): VPN restarts invalidate them instantly.
        boolean containsFakeIp = false;
        for (InetAddress addr : unmodifiable) {
            if (isFakeIp(addr)) {
                containsFakeIp = true;
                break;
            }
        }
        if (!containsFakeIp) {
            cache.put(hostKey, new CacheEntry(unmodifiable, now + CACHE_TTL_MS));
        }
        return unmodifiable;
    }

    private static List<InetAddress> preferIpv4(List<InetAddress> raw) {
        List<InetAddress> v4 = new ArrayList<>(raw.size());
        List<InetAddress> v6 = new ArrayList<>();
        for (InetAddress addr : raw) {
            if (addr instanceof Inet4Address) {
                v4.add(addr);
            } else {
                v6.add(addr);
            }
        }
        List<InetAddress> combined = new ArrayList<>(raw.size());
        combined.addAll(v4);
        combined.addAll(v6);
        return Collections.unmodifiableList(combined);
    }

    private static void appendRotated(List<InetAddress> dst, List<InetAddress> src, int seq) {
        int size = src.size();
        if (size == 0) return;
        int start = Math.floorMod(seq, size);
        for (int i = 0; i < size; i++) {
            dst.add(src.get((start + i) % size));
        }
    }

    private AtomicInteger cursorFor(String hostKey) {
        AtomicInteger existing = cursors.get(hostKey);
        if (existing != null) return existing;
        AtomicInteger created = new AtomicInteger(0);
        AtomicInteger prev = cursors.putIfAbsent(hostKey, created);
        return prev != null ? prev : created;
    }

    private static String normalizeHost(String hostname) {
        return hostname != null ? hostname.toLowerCase(Locale.ROOT) : "";
    }

    private static String penaltyKey(String hostKey, String ipAddress) {
        return hostKey + "|" + ipAddress;
    }
}
