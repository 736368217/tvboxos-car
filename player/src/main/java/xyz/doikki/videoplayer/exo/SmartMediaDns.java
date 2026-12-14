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
 * edges time out or congest):
 * <ol>
 *   <li>Caches DNS lookups briefly (60s) and prefers IPv4 ahead of IPv6 to avoid cellular
 *       IPv6 blackhole stalls.</li>
 *   <li>Rotates healthy IPs round-robin across concurrent HTTP/1.1 prefetch connections and
 *       applies a 60s cooldown penalty to any IP that suffers a connect/IO failure.</li>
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
    private final Clock clock;
    private final ConcurrentHashMap<String, CacheEntry> cache = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Long> penalizedUntilMs = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, AtomicInteger> cursors = new ConcurrentHashMap<>();

    public SmartMediaDns(Dns delegate) {
        this(delegate, System::currentTimeMillis);
    }

    public SmartMediaDns(Dns delegate, Clock clock) {
        this.delegate = delegate != null ? delegate : Dns.SYSTEM;
        this.clock = clock != null ? clock : System::currentTimeMillis;
    }

    @Override
    public List<InetAddress> lookup(String hostname) throws UnknownHostException {
        long now = clock.nowMs();
        List<InetAddress> resolved = getCachedOrResolve(hostname, now);
        if (resolved.size() <= 1) {
            return resolved;
        }

        List<InetAddress> healthy = new ArrayList<>(resolved.size());
        List<InetAddress> penalized = new ArrayList<>();
        for (InetAddress addr : resolved) {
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

        List<InetAddress> ordered = new ArrayList<>(resolved.size());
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
        penalizedUntilMs.put(penaltyKey(hostname, ipAddress), clock.nowMs() + FAILURE_COOLDOWN_MS);
    }

    public void reportSuccess(String hostname, String ipAddress) {
        if (hostname == null || ipAddress == null || ipAddress.isEmpty()) return;
        penalizedUntilMs.remove(penaltyKey(hostname, ipAddress));
    }

    public void clearCache() {
        cache.clear();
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

    private List<InetAddress> getCachedOrResolve(String hostname, long now) throws UnknownHostException {
        CacheEntry entry = cache.get(hostname);
        if (entry != null && entry.expiresAtMs > now && !entry.addresses.isEmpty()) {
            return entry.addresses;
        }
        List<InetAddress> raw = delegate.lookup(hostname);
        if (raw == null || raw.isEmpty()) {
            throw new UnknownHostException("Empty DNS result for " + hostname);
        }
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
        List<InetAddress> unmodifiable = Collections.unmodifiableList(combined);
        cache.put(hostname, new CacheEntry(unmodifiable, now + CACHE_TTL_MS));
        return unmodifiable;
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
