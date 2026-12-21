import java.io.IOException;
import java.net.InetAddress;
import java.net.Proxy;
import java.net.Socket;
import java.net.SocketAddress;
import java.net.SocketTimeoutException;
import java.util.Collections;
import java.util.concurrent.atomic.AtomicInteger;
import javax.net.SocketFactory;

import okhttp3.Call;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import xyz.doikki.videoplayer.exo.SmartMediaDns;

/** Offline OkHttp 3.12: real interceptor and connectFailed events; no socket can reach the network. */
public final class SiteRetryHostTest {
    private static void check(boolean ok, String why) {
        if (!ok) throw new AssertionError(why);
    }

    private static final class NoNetwork extends SocketFactory {
        int attempts;
        @Override public Socket createSocket() {
            return new Socket() {
                @Override public void connect(SocketAddress endpoint, int timeout) throws IOException {
                    attempts++;
                    throw new SocketTimeoutException("test connect");
                }
            };
        }
        @Override public Socket createSocket(String h, int p) { throw new AssertionError(); }
        @Override public Socket createSocket(String h, int p, InetAddress l, int lp) { throw new AssertionError(); }
        @Override public Socket createSocket(InetAddress h, int p) { throw new AssertionError(); }
        @Override public Socket createSocket(InetAddress h, int p, InetAddress l, int lp) { throw new AssertionError(); }
    }

    private static Request.Builder request() {
        return new Request.Builder().url("http://site.invalid/test").tag("js_okhttp_tag")
                .tag(SmartMediaDns.SiteAttempt.class, new SmartMediaDns.SiteAttempt());
    }

    private static void expectFailure(Call call) throws IOException {
        check("js_okhttp_tag".equals(call.request().tag()), "cancellation tag preserved");
        try {
            call.execute().close();
            throw new AssertionError("unexpected success");
        } catch (SocketTimeoutException expected) {
            check(expected.getMessage().startsWith("test "), "unexpected timeout: " + expected);
        } catch (IOException failure) {
            if (!call.isCanceled()) throw failure;
        }
    }

    public static void main(String[] args) throws Exception {
        AtomicInteger alternate = new AtomicInteger();
        SmartMediaDns dns = new SmartMediaDns(
                host -> Collections.singletonList(InetAddress.getByName("198.18.0.42")),
                host -> {
                    alternate.incrementAndGet();
                    return Collections.singletonList(InetAddress.getByName("192.0.2.11"));
                }, null);
        NoNetwork sockets = new NoNetwork();
        OkHttpClient client = new OkHttpClient.Builder().proxy(Proxy.NO_PROXY).socketFactory(sockets)
                .dns(dns).eventListenerFactory(dns.createEventListenerFactory())
                .addInterceptor(dns.siteRetryInterceptor()).build();
        expectFailure(client.newCall(request().get().build()));
        check(sockets.attempts == 2 && alternate.get() == 1, "connect must retry once: " + sockets.attempts);
        check(dns.hasActiveFallback("site.invalid"), "same host in cooldown");
        AtomicInteger reads = new AtomicInteger();
        OkHttpClient slowRead = client.newBuilder().addInterceptor(chain -> {
            reads.incrementAndGet();
            throw new SocketTimeoutException("test read");
        }).build();
        expectFailure(slowRead.newCall(request().get().build()));
        check(reads.get() == 1, "host cooldown alone cannot replay a slow read");
        expectFailure(client.newCall(request().post(RequestBody.create(null, "post")).build()));
        check(sockets.attempts == 3, "no POST replay");
        Call cancelled = client.newCall(request().get().build());
        cancelled.cancel();
        expectFailure(cancelled);
        check(sockets.attempts == 3, "no connection for a cancelled call");

        // Multi-IP primary failure: OkHttp throws first IP's exception while EventListener records last IP's.
        // siteRetryInterceptor must still retry once via DoH fallback.
        AtomicInteger multiFallback = new AtomicInteger();
        SmartMediaDns multiDns = new SmartMediaDns(
                host -> java.util.Arrays.asList(
                        InetAddress.getByName("198.18.0.41"),
                        InetAddress.getByName("198.18.0.42")),
                host -> {
                    multiFallback.incrementAndGet();
                    return Collections.singletonList(InetAddress.getByName("192.0.2.22"));
                }, null);
        NoNetwork multiSockets = new NoNetwork();
        OkHttpClient multiClient = new OkHttpClient.Builder().proxy(Proxy.NO_PROXY).socketFactory(multiSockets)
                .dns(multiDns).eventListenerFactory(multiDns.createEventListenerFactory())
                .addInterceptor(multiDns.siteRetryInterceptor()).build();
        expectFailure(multiClient.newCall(request().get().build()));
        check(multiFallback.get() == 1 && multiSockets.attempts == 3,
                "multi-IP connect failure must retry via DoH fallback: fallback="
                        + multiFallback.get() + " attempts=" + multiSockets.attempts);
        System.out.println("SiteRetryHostTest PASS connect=2 read=1 post=1 cancelled=0 multiIpRetry=1");
    }
}
