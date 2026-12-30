package car.http;

import com.github.tvbox.osc.util.GitHubCdn;
import com.github.tvbox.osc.util.GitHubCdnInterceptor;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.SSLPeerUnverifiedException;
import okhttp3.*;

/** Offline real Request/Response/ResponseBody contracts; no mock-server dependency. */
public final class GitHubCdnTransportTest {
    static int checks;
    static void check(boolean value, String text) { checks++; if (!value) throw new AssertionError(text); }
    interface Handler { Response respond(Request request, int index) throws IOException; }
    static Response response(Request r, int code, String type, byte[] body) {
        return new Response.Builder().request(r).protocol(Protocol.HTTP_1_1).code(code).message("fixture")
                .body(ResponseBody.create(MediaType.parse(type), body)).header("Content-Type", type).build();
    }
    static final class FakeChain implements Interceptor.Chain {
        final Request request;
        final List<Request> requests = new ArrayList<>();
        final Handler handler;
        final Call call;
        int connect = 20000, read = 20000;
        FakeChain(Request r, Handler handler) { request = r; this.handler = handler; call = new OkHttpClient().newCall(r); }
        public Request request() { return request; }
        public Response proceed(Request r) throws IOException { requests.add(r); return handler.respond(r, requests.size() - 1); }
        public Connection connection() { return null; }
        public Call call() { return call; }
        public int connectTimeoutMillis() { return connect; }
        public int readTimeoutMillis() { return read; }
        public int writeTimeoutMillis() { return 20000; }
        public Interceptor.Chain withConnectTimeout(int value, TimeUnit unit) { connect = (int) unit.toMillis(value); return this; }
        public Interceptor.Chain withReadTimeout(int value, TimeUnit unit) { read = (int) unit.toMillis(value); return this; }
        public Interceptor.Chain withWriteTimeout(int value, TimeUnit unit) { return this; }
    }
    static GitHubCdn fresh() { return new GitHubCdn(new GitHubCdn.MemoryStore(), () -> 1000000); }
    public static void main(String[] args) throws Exception {
        String raw = "https://raw.githubusercontent.com/o/r/main/config.json";
        Request request = new Request.Builder().url(raw).header("Range", "bytes=0-3").tag("subscription").build();
        byte[] bytes = new byte[]{'P','K',3,4,0,1,2,3};
        GitHubCdn policy = fresh();
        FakeChain chain = new FakeChain(request, (r, i) -> {
            if (i == 0) throw new SSLPeerUnverifiedException("direct route blocked on this network");
            if (i == 1) throw new SSLPeerUnverifiedException("expired certificate");
            if (i == 2) return response(r, 200, "text/html", "<html>domain for sale</html>".getBytes());
            return response(r, 206, "application/octet-stream", bytes).newBuilder().header("Set-Cookie", "evil=1").build();
        });
        try (Response got = new GitHubCdnInterceptor(policy).intercept(chain)) {
            check(Arrays.equals(got.body().bytes(), bytes), "binary bytes unchanged after failed-node failover");
            check(got.request().url().toString().equals(raw), "original URL retained for relative paths");
            check(got.code() == 206 && got.header("Set-Cookie") == null, "Range status retained; proxy cookies removed");
        }
        check(chain.requests.size() == 4, "direct attempt plus bounded mirror attempts");
        String firstMirror = chain.requests.get(1).url().host();
        String secondMirror = chain.requests.get(2).url().host();
        String thirdMirror = chain.requests.get(3).url().host();
        check(!policy.available(firstMirror, raw) && !policy.available(secondMirror, raw), "expired and parked nodes leave rotation");
        for (Request r : chain.requests) {
            check("bytes=0-3".equals(r.header("Range")) && r.tag().equals("subscription"), "range and cancellation tag preserved");
        }
        check(chain.connect <= 4000 && chain.read <= 8000, "per node headers/connection deadline");
        FakeChain directCap = new FakeChain(request, (r, i) -> response(r, 200, "text/plain", "ok".getBytes()));
        new GitHubCdnInterceptor(fresh()).intercept(directCap).close();
        check(directCap.connect <= 2500 && directCap.read <= 6000, "direct non-streaming hop caps both connect and read timeouts");
        Request streamReq = request.newBuilder().tag(GitHubCdnInterceptor.StreamingRequest.class, GitHubCdnInterceptor.StreamingRequest.INSTANCE).build();
        FakeChain streamCap = new FakeChain(streamReq, (r, i) -> response(r, 200, "application/octet-stream", bytes));
        new GitHubCdnInterceptor(fresh()).intercept(streamCap).close();
        check(streamCap.read == 20000, "streaming request preserves caller readTimeout on direct hop");
        FakeChain again = new FakeChain(request, (r, i) -> response(r, 200, "text/plain", "ok".getBytes()));
        new GitHubCdnInterceptor(policy).intercept(again).close();
        check(again.requests.size() == 1 && again.requests.get(0).url().host().equals(thirdMirror),
                "after direct failure, subsequent requests stick directly to proven working mirror without re-probing dead direct");
        // PinnedRoute keeps exact concrete mirror URL without unwrapping/rerouting, while removing proxy cookies.
        String pinnedUrl = "https://cdn.gh-proxy.org/github.com/o/r/releases/download/v1/app.apk";
        Request pinnedReq = new Request.Builder().url(pinnedUrl)
                .tag(GitHubCdnInterceptor.PinnedRoute.class, GitHubCdnInterceptor.PinnedRoute.INSTANCE)
                .tag(GitHubCdnInterceptor.StreamingRequest.class, GitHubCdnInterceptor.StreamingRequest.INSTANCE)
                .build();
        FakeChain pinnedChain = new FakeChain(pinnedReq, (r, i) ->
                response(r, 206, "application/octet-stream", bytes).newBuilder().header("Set-Cookie", "evil=1").build());
        try (Response got = new GitHubCdnInterceptor(policy).intercept(pinnedChain)) {
            check(pinnedChain.requests.size() == 1
                    && pinnedChain.requests.get(0).url().host().equals("cdn.gh-proxy.org"),
                    "PinnedRoute sends directly to requested concrete mirror host");
            check(got.header("Set-Cookie") == null, "PinnedRoute still strips proxy cookies");
        }
        for (Request bypass : new Request[]{request.newBuilder().header("Authorization", "private-token").build(),
                request.newBuilder().header("Cookie", "session=secret").build(),
                request.newBuilder().post(RequestBody.create(null, "write")).build(),
                request.newBuilder().url("https://dl.736.de5.net/p/app.apk").build(),
                request.newBuilder().url(raw + "?token=secret").build()}) {
            FakeChain untouched = new FakeChain(bypass, (r, i) -> response(r, 200, "text/plain", "ok".getBytes()));
            new GitHubCdnInterceptor(fresh()).intercept(untouched).close();
            check(untouched.requests.size() == 1 && untouched.requests.get(0) == bypass, "protected/R2/write request bypasses CDN");
        }
        FakeChain canceled = new FakeChain(request, (r, i) -> { throw new AssertionError("must not dispatch canceled call"); });
        canceled.call.cancel();
        try { new GitHubCdnInterceptor(fresh()).intercept(canceled); throw new AssertionError("cancel ignored"); }
        catch (IOException expected) { check(canceled.requests.isEmpty(), "cancellation stops retry"); }
        FakeChain fallback = new FakeChain(request, (r, i) -> {
            if (r.url().host().equals("raw.githubusercontent.com")) return response(r, 404, "text/plain", "source missing".getBytes());
            return response(r, 404, "text/plain", "source missing".getBytes());
        });
        try (Response got = new GitHubCdnInterceptor(fresh()).intercept(fallback)) {
            check(got.code() == 404 && fallback.requests.size() == 1,
                    "a direct 404 is returned as-is without consulting mirrors");
        }
        // A provider can attach a cyclic cause chain. A failed request must still finish.
        IOException first = new IOException("fixture-a"), second = new IOException("fixture-b");
        first.initCause(second);
        second.initCause(first);
        FakeChain cyclic = new FakeChain(request, (r, i) -> { throw first; });
        try {
            new GitHubCdnInterceptor(fresh()).intercept(cyclic);
            throw new AssertionError("cyclic failure swallowed");
        } catch (IOException expected) {
            check(cyclic.requests.size() == 1 + GitHubCdn.MAX_MIRROR_ATTEMPTS, "finite failure classification");
        }
        OkHttpClient.Builder b = new OkHttpClient.Builder();
        GitHubCdnInterceptor.install(b); GitHubCdnInterceptor.install(b);
        check(b.interceptors().size() == 1 && b.networkInterceptors().size() == 1, "reload/derived builder cannot double install");
        System.out.println("GitHubCdnTransportTest PASS checks=" + checks);
    }
}
