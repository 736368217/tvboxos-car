import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import okhttp3.Dns;
import xyz.doikki.videoplayer.exo.SmartMediaDns;

/**
 * Host JVM behavioral tests for {@link SmartMediaDns}:
 * - Single-IP failure must NOT trigger DoH fallback (allCachedPenalized evaluated before cache.remove).
 * - All-IPs failure and Fake-IP (198.18.0.5) failure DO trigger DoH fallback and short-circuit dead delegate.lookup().
 * - IPv4-first independent rotation across 10 consecutive lookups.
 * - Case-insensitive host normalization & evictHost() clearing cache, fallbackModeUntilMs, and penalties.
 */
public final class SmartMediaDnsHostTest {

    private static int checks = 0;
    private static final List<String> failures = new ArrayList<>();

    private static void check(boolean cond, String msg) {
        checks++;
        if (!cond) failures.add(msg);
    }

    private static InetAddress ip(String literal) throws UnknownHostException {
        return InetAddress.getByName(literal);
    }

    public static void main(String[] args) throws Exception {
        testSingleIpFailureDoesNotTriggerFallback();
        testAllIpsFailureTriggersFallbackAndShortCircuitsDelegate();
        testFakeIpFailureTriggersFallbackAndShortCircuitsDelegate();
        testIpv4FirstIndependentRotation10Lookups();
        testCaseInsensitiveAndEvictHost();

        if (failures.isEmpty()) {
            System.out.println("SmartMediaDnsHostTest PASS (" + checks + " checks)");
        } else {
            for (String f : failures) System.out.println("FAIL: " + f);
            throw new AssertionError(failures.size() + " of " + checks + " checks failed");
        }
    }

    private static void testSingleIpFailureDoesNotTriggerFallback() throws Exception {
        AtomicLong now = new AtomicLong(10_000L);
        AtomicInteger delegateCalls = new AtomicInteger(0);
        AtomicInteger fallbackCalls = new AtomicInteger(0);
        List<InetAddress> primary = Arrays.asList(ip("1.1.1.1"), ip("1.1.1.2"), ip("1.1.1.3"));
        List<InetAddress> doh = Arrays.asList(ip("9.9.9.1"), ip("9.9.9.2"));

        Dns delegate = host -> {
            delegateCalls.incrementAndGet();
            return primary;
        };
        Dns fallback = host -> {
            fallbackCalls.incrementAndGet();
            return doh;
        };

        SmartMediaDns dns = new SmartMediaDns(delegate, fallback, now::get);
        List<InetAddress> first = dns.lookup("cdn.example.com");
        check(first.size() == 3, "initial lookup returns 3 IPs");
        check(delegateCalls.get() == 1 && fallbackCalls.get() == 0, "initial lookup uses delegate only");

        // Fail only ONE of the 3 cached IPs -> must NOT enter fallback mode.
        dns.reportFailure("cdn.example.com", "1.1.1.1");
        List<InetAddress> afterSingleFail = dns.lookup("cdn.example.com");
        check(fallbackCalls.get() == 0,
                "single-IP failure must NOT trigger DoH fallback, fallbackCalls=" + fallbackCalls.get());
        check(delegateCalls.get() == 2,
                "single-IP failure evicts cache and re-resolves via delegate, delegateCalls=" + delegateCalls.get());
        check("1.1.1.1".equals(afterSingleFail.get(afterSingleFail.size() - 1).getHostAddress()),
                "penalized IP demoted to tail, got " + afterSingleFail);
        check(!"1.1.1.1".equals(afterSingleFail.get(0).getHostAddress()),
                "healthy IP placed first after single failure");
    }

    private static void testAllIpsFailureTriggersFallbackAndShortCircuitsDelegate() throws Exception {
        AtomicLong now = new AtomicLong(20_000L);
        AtomicInteger delegateCalls = new AtomicInteger(0);
        AtomicInteger fallbackCalls = new AtomicInteger(0);
        List<InetAddress> primary = Arrays.asList(ip("2.2.2.1"), ip("2.2.2.2"));
        List<InetAddress> doh = Arrays.asList(ip("8.8.4.4"), ip("8.8.8.8"));

        Dns delegate = host -> {
            delegateCalls.incrementAndGet();
            return primary;
        };
        Dns fallback = host -> {
            fallbackCalls.incrementAndGet();
            return doh;
        };

        SmartMediaDns dns = new SmartMediaDns(delegate, fallback, now::get);
        dns.lookup("media.example.com");
        check(delegateCalls.get() == 1, "seed cache via delegate");

        // Fail first IP -> still one healthy IP left in cache -> no fallback yet.
        dns.reportFailure("media.example.com", "2.2.2.1");
        dns.lookup("media.example.com"); // re-populates cache with [2.2.2.1, 2.2.2.2]
        check(fallbackCalls.get() == 0, "1 of 2 penalized must not activate fallback");

        // Now fail second IP while cache holds [2.2.2.1, 2.2.2.2] -> all cached IPs penalized -> fallback activates!
        int delegateBeforeFallback = delegateCalls.get();
        dns.reportFailure("media.example.com", "2.2.2.2");

        List<InetAddress> healed = dns.lookup("media.example.com");
        check(fallbackCalls.get() == 1, "all-IPs failure must activate DoH fallback");
        check(delegateCalls.get() == delegateBeforeFallback,
                "fallback mode must short-circuit dead delegate.lookup(), calls="
                        + delegateCalls.get() + " expected=" + delegateBeforeFallback);
        check(healed.size() == 2 && healed.contains(ip("8.8.4.4")) && healed.contains(ip("8.8.8.8")),
                "fallback returns DoH IPs: " + healed);
    }

    private static void testFakeIpFailureTriggersFallbackAndShortCircuitsDelegate() throws Exception {
        check(SmartMediaDns.isFakeIp(ip("198.18.0.5")), "198.18.0.5 is Fake-IP");
        check(SmartMediaDns.isFakeIp(ip("198.19.255.254")), "198.19.255.254 is Fake-IP");
        check(!SmartMediaDns.isFakeIp(ip("198.17.0.1")), "198.17.0.1 is not Fake-IP");
        check(!SmartMediaDns.isFakeIp(ip("198.20.0.1")), "198.20.0.1 is not Fake-IP");
        check(SmartMediaDns.isFakeIpString("198.18.0.5"), "isFakeIpString(198.18.0.5)");
        check(!SmartMediaDns.isFakeIpString("1.1.1.1"), "!isFakeIpString(1.1.1.1)");

        AtomicLong now = new AtomicLong(30_000L);
        AtomicInteger delegateCalls = new AtomicInteger(0);
        AtomicInteger fallbackCalls = new AtomicInteger(0);
        List<InetAddress> fakeList = Collections.singletonList(ip("198.18.0.5"));
        List<InetAddress> dohList = Arrays.asList(ip("104.16.1.1"), ip("104.16.1.2"));

        Dns delegate = host -> {
            delegateCalls.incrementAndGet();
            return fakeList;
        };
        Dns fallback = host -> {
            fallbackCalls.incrementAndGet();
            return dohList;
        };

        SmartMediaDns dns = new SmartMediaDns(delegate, fallback, now::get);
        List<InetAddress> first = dns.lookup("akua.example.com");
        List<InetAddress> second = dns.lookup("akua.example.com");
        check(first.size() == 1 && "198.18.0.5".equals(first.get(0).getHostAddress()), "initial Fake-IP returned");
        check(delegateCalls.get() == 2, "Fake-IP must NOT be cached across lookups: calls=" + delegateCalls.get());

        // Fake-IP connect failure must immediately activate DoH fallback and short-circuit delegate.lookup().
        dns.reportFailure("akua.example.com", "198.18.0.5");
        check(dns.hasActiveFallback("akua.example.com"), "failed Fake-IP permits site recovery");
        List<InetAddress> recovered = dns.lookup("akua.example.com");
        check(fallbackCalls.get() == 1, "Fake-IP failure activates DoH fallback");
        check(delegateCalls.get() == 2,
                "Fake-IP fallback must short-circuit delegate.lookup(), calls=" + delegateCalls.get());
        check(recovered.contains(ip("104.16.1.1")) && recovered.contains(ip("104.16.1.2")),
                "Fake-IP fallback returns real DoH IPs: " + recovered);
        check(!recovered.contains(ip("198.18.0.5")), "Fake-IP excluded from fallback pool");
    }

    private static void testIpv4FirstIndependentRotation10Lookups() throws Exception {
        AtomicLong now = new AtomicLong(40_000L);
        // Deliberately supply IPv6 first to verify IPv4-first ordering.
        List<InetAddress> mixed = Arrays.asList(
                ip("2001:db8::1"),
                ip("10.0.0.1"),
                ip("2001:db8::2"),
                ip("10.0.0.2"),
                ip("10.0.0.3")
        );
        SmartMediaDns dns = new SmartMediaDns(host -> mixed, null, now::get);

        String[] expectedV4 = {"10.0.0.1", "10.0.0.2", "10.0.0.3"};
        String[] expectedV6 = {ip("2001:db8::1").getHostAddress(), ip("2001:db8::2").getHostAddress()};

        for (int i = 0; i < 10; i++) {
            List<InetAddress> res = dns.lookup("rotate.example.com");
            check(res.size() == 5, "lookup " + i + " returns all 5 IPs");
            // First 3 must be IPv4, last 2 must be IPv6
            for (int v4Idx = 0; v4Idx < 3; v4Idx++) {
                String expected = expectedV4[(i + v4Idx) % 3];
                String actual = res.get(v4Idx).getHostAddress();
                check(expected.equals(actual),
                        "lookup " + i + " v4[" + v4Idx + "] expected " + expected + " got " + actual);
            }
            for (int v6Idx = 0; v6Idx < 2; v6Idx++) {
                String expected = expectedV6[(i + v6Idx) % 2];
                String actual = res.get(3 + v6Idx).getHostAddress();
                check(expected.equals(actual),
                        "lookup " + i + " v6[" + v6Idx + "] expected " + expected + " got " + actual);
            }
        }
    }

    private static void testCaseInsensitiveAndEvictHost() throws Exception {
        AtomicLong now = new AtomicLong(50_000L);
        AtomicInteger delegateCalls = new AtomicInteger(0);
        AtomicInteger fallbackCalls = new AtomicInteger(0);
        List<InetAddress> primary = Arrays.asList(ip("3.3.3.1"), ip("3.3.3.2"));
        List<InetAddress> doh = Collections.singletonList(ip("4.4.4.4"));

        Dns delegate = host -> {
            delegateCalls.incrementAndGet();
            return primary;
        };
        Dns fallback = host -> {
            fallbackCalls.incrementAndGet();
            return doh;
        };

        SmartMediaDns dns = new SmartMediaDns(delegate, fallback, now::get);
        // Lookup with uppercase, second lookup with lowercase hits cache (no extra delegate call).
        dns.lookup("CDN.CaseTest.COM");
        dns.lookup("cdn.casetest.com");
        check(delegateCalls.get() == 1, "case-insensitive cache hit: delegateCalls=" + delegateCalls.get());

        // Penalize via mixed case & trigger fallback via Fake-IP.
        dns.reportFailure("Cdn.CASETEST.com", "3.3.3.1");
        dns.reportFailure("CDN.CASETEST.COM", "198.18.1.9");
        List<InetAddress> inFallback = dns.lookup("cdn.casetest.com");
        check(inFallback.size() == 1 && "4.4.4.4".equals(inFallback.get(0).getHostAddress()),
                "fallback active across case variations");
        check(fallbackCalls.get() == 1, "fallback called once");

        // evictHost with another case variant must clear cache, fallbackCache, fallbackModeUntilMs, and penalties.
        int delegateBeforeEvict = delegateCalls.get();
        dns.evictHost("cDn.CaSeTeSt.CoM");
        List<InetAddress> afterEvict = dns.lookup("cdn.casetest.com");
        check(delegateCalls.get() == delegateBeforeEvict + 1,
                "evictHost clears fallbackModeUntilMs so delegate is queried fresh");
        check(fallbackCalls.get() == 1, "evictHost stops fallback routing");
        check(afterEvict.size() == 2 && afterEvict.contains(ip("3.3.3.1")) && afterEvict.contains(ip("3.3.3.2")),
                "evictHost restores primary IPs: " + afterEvict);

        // Verify penalty on 3.3.3.1 was also cleared (it can appear at index 0 across 2 rotations).
        List<InetAddress> nextRot = dns.lookup("cdn.casetest.com");
        boolean seenFirst = "3.3.3.1".equals(afterEvict.get(0).getHostAddress())
                || "3.3.3.1".equals(nextRot.get(0).getHostAddress());
        check(seenFirst, "evictHost cleared per-IP penalty on 3.3.3.1");
    }
}
