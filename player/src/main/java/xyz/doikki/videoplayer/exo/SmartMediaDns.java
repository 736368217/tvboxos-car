package xyz.doikki.videoplayer.exo;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import okhttp3.Call;
import okhttp3.Dns;
import okhttp3.EventListener;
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

    public interface Clock {
        long nowMs();
    }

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
    private final ConcurrentHashMap<String, AtomicInteger> cursors = new ConcurrentHashMap<>();

    public SmartMediaDns(Dns delegate) {
        this(delegate, null, System::currentTimeMillis);
    }

    public SmartMediaDns(Dns delegate, Clock clock) {
        this(delegate, null, clock);
    }

    public SmartMediaDns(Dns delegate, Dns fallbackResolver, Clock clock) {
        this.delegate = delegate != null ? delegate : Dns.SYSTEM;
        this.fallbackResolver = fallbackResolver;
        this.clock = clock != null ? clock : System::currentTimeMillis;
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
        String hostKey = hostname != null ? hostname.toLowerCase() : "";

        // If a Fake-IP or all system IPs recently failed for this host, prefer direct DoH fallback first.
        List<InetAddress> fallbackIps = null;
        Long fbUntil = fallbackModeUntilMs.get(hostKey);
        if (fallbackResolver != null && fbUntil != null) {
            if (fbUntil > now) {
                fallbackIps = tryResolveFallback(hostname, hostKey, now);
            } else {
                fallbackModeUntilMs.remove(hostKey, fbUntil);
            }
        }

        List<InetAddress> resolved = null;
        UnknownHostException primaryError = null;
        try {
            resolved = getCachedOrResolve(hostname, now);
        } catch (UnknownHostException uhe) {
            primaryError = uhe;
        }

        List<InetAddress> pool = new ArrayList<>();
        if (fallbackIps != null && !fallbackIps.isEmpty()) {
            for (InetAddress addr : fallbackIps) {
                if (!isFakeIp(addr)) pool.add(addr);
            }
        }
        if (resolved != null) {
            for (InetAddress addr : resolved) {
                if (!pool.contains(addr)) pool.add(addr);
            }
        }
        if (pool.isEmpty()) {
            if (fallbackResolver != null) {
                List<InetAddress> lastChance = tryResolveFallback(hostname, hostKey, now);
                if (lastChance != null && !lastChance.isEmpty()) {
                    return lastChance;
                }
            }
            throw primaryError != null ? primaryError : new UnknownHostException("Empty DNS result for " + hostname);
        }
        if (pool.size() <= 1) {
            return pool;
        }

        List<InetAddress> healthy = new ArrayList<>(pool.size());
        List<InetAddress> penalized = new ArrayList<>();
        for (InetAddress addr : pool) {
            String key = penaltyKey(hostname, addr.getHostAddress());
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

        List<InetAddress> ordered = new ArrayList<>(pool.size());
        if (!healthy.isEmpty()) {
            int start = Math.floorMod(cursorFor(hostname).getAndIncrement(), healthy.size());
            for (int i = 0; i < healthy.size(); i++) {
                ordered.add(healthy.get((start + i) % healthy.size()));
            }
        }
        // Keep penalized IPs at the tail as last-resort fallback so a transient outage never dead-ends.
        ordered.addAll(penalized);
        return ordered;
    }

    public void reportFailure(String hostname, String ipAddress) {
        if (hostname == null || ipAddress == null || ipAddress.isEmpty()) return;
        long now = clock.nowMs();
        String hostKey = hostname.toLowerCase();
        penalizedUntilMs.put(penaltyKey(hostname, ipAddress), now + FAILURE_COOLDOWN_MS);
        // Evict stale DNS cache immediately so the next retry re-resolves fresh IPs.
        cache.remove(hostname);
        // If a Clash/VPN Fake-IP failed OR all known system IPs for this host are now penalized,
        // activate direct DoH fallback for FAILURE_COOLDOWN_MS so dead Fake-IP routes self-heal.
        if (fallbackResolver != null && (isFakeIpString(ipAddress) || allCachedPenalized(hostname, now))) {
            fallbackModeUntilMs.put(hostKey, now + FAILURE_COOLDOWN_MS);
        }
    }

    public void reportSuccess(String hostname, String ipAddress) {
        if (hostname == null || ipAddress == null || ipAddress.isEmpty()) return;
        penalizedUntilMs.remove(penaltyKey(hostname, ipAddress));
    }

    public void evictHost(String hostname) {
        if (hostname == null || hostname.isEmpty()) {
            clearCache();
            return;
        }
        cache.remove(hostname);
        fallbackCache.remove(hostname.toLowerCase());
    }

    public void clearCache() {
        cache.clear();
        fallbackCache.clear();
        penalizedUntilMs.clear();
    }

    /** Attaches automatic per-IP connect-failure penalty & success recovery to an OkHttpClient. */
    public EventListener.Factory createEventListenerFactory() {
        return new EventListener.Factory() {
            @Override
            public EventListener create(Call call) {
                final String host = call.request().url().host();
                return new EventListener() {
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
                        if (proxy == null || proxy.type() == Proxy.Type.DIRECT) {
                            InetAddress addr = inetSocketAddress != null ? inetSocketAddress.getAddress() : null;
                            if (addr != null) {
                                reportFailure(host, addr.getHostAddress());
                            }
                        }
                    }
                };
            }
        };
    }

    private boolean allCachedPenalized(String hostname, long now) {
        CacheEntry entry = cache.get(hostname);
        if (entry == null || entry.addresses.isEmpty()) return true;
        for (InetAddress addr : entry.addresses) {
            Long until = penalizedUntilMs.get(penaltyKey(hostname, addr.getHostAddress()));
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

    private List<InetAddress> getCachedOrResolve(String hostname, long now) throws UnknownHostException {
        CacheEntry entry = cache.get(hostname);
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
            cache.put(hostname, new CacheEntry(unmodifiable, now + CACHE_TTL_MS));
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

    private AtomicInteger cursorFor(String hostname) {
        AtomicInteger existing = cursors.get(hostname);
        if (existing != null) return existing;
        AtomicInteger created = new AtomicInteger(0);
        AtomicInteger prev = cursors.putIfAbsent(hostname, created);
        return prev != null ? prev : created;
    }

    private static String penaltyKey(String hostname, String ipAddress) {
        return hostname.toLowerCase() + "|" + ipAddress;
    }
}
