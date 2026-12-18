package com.github.tvbox.osc.util;

import android.graphics.Bitmap;

import androidx.annotation.NonNull;

import com.github.tvbox.osc.api.ApiConfig;
import com.github.tvbox.osc.base.App;
import com.github.tvbox.osc.bean.ProxyRule;
import com.github.tvbox.osc.player.danmu.Parser;
import com.github.tvbox.osc.picasso.MyOkhttpDownLoader;
import com.github.tvbox.osc.util.net.OkProxySelector;
import com.github.tvbox.osc.util.net.ProxyAuthenticator;
import com.github.tvbox.osc.util.SSL.SSLSocketFactoryCompat;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.lzy.okgo.OkGo;
import com.lzy.okgo.https.HttpsUtils;
import com.lzy.okgo.interceptor.HttpLoggingInterceptor;
import com.lzy.okgo.model.HttpHeaders;
import com.orhanobut.hawk.Hawk;
import com.squareup.picasso.Picasso;

import java.io.File;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.security.cert.CertificateException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import java.util.concurrent.TimeUnit;
import java.util.logging.Level;

import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.X509TrustManager;

import okhttp3.Cache;
import okhttp3.Dns;
import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;
import okhttp3.dnsoverhttps.DnsOverHttps;
import okhttp3.internal.Version;
import xyz.doikki.videoplayer.exo.ExoMediaSourceHelper;


public class OkGoHelper {
    public static final long DEFAULT_MILLISECONDS = 20000;      //默认的超时时间

    // 内置doh json
    private static final String dnsConfigJson = "["
            + "{\"name\": \"腾讯\", \"url\": \"https://doh.pub/dns-query\"},"
            + "{\"name\": \"阿里\", \"url\": \"https://dns.alidns.com/dns-query\"},"
            + "{\"name\": \"360\", \"url\": \"https://doh.360.cn/dns-query\"}"
            + "]";
    static volatile OkHttpClient ItvClient = null;
    private static volatile Cache dohCache = null;
    private static OkProxySelector proxySelector = null;
    private static ProxyAuthenticator proxyAuthenticator = null;

    public static synchronized OkProxySelector proxySelector() {
        if (proxySelector == null) proxySelector = new OkProxySelector();
        return proxySelector;
    }

    public static synchronized ProxyAuthenticator proxyAuthenticator() {
        if (proxyAuthenticator == null) proxyAuthenticator = new ProxyAuthenticator(proxySelector());
        return proxyAuthenticator;
    }

    public static synchronized void setProxyList(List<ProxyRule> proxyRules) {
        proxySelector().clear();
        if (proxyRules != null && !proxyRules.isEmpty()) proxySelector().addAll(proxyRules);
        com.github.catvod.net.OkHttp.reset();
    }

    static void initExoOkHttpClient() {
        okhttp3.Dispatcher mediaDispatcher = new okhttp3.Dispatcher();
        mediaDispatcher.setMaxRequests(32);
        mediaDispatcher.setMaxRequestsPerHost(10);
        OkHttpClient.Builder builder = new OkHttpClient.Builder()
                .connectionPool(new okhttp3.ConnectionPool(8, 2, TimeUnit.MINUTES))
                .dispatcher(mediaDispatcher);
        HttpLoggingInterceptor loggingInterceptor = new HttpLoggingInterceptor("OkExoPlayer");

        if (Hawk.get(HawkConfig.DEBUG_OPEN, false)) {
            loggingInterceptor.setPrintLevel(HttpLoggingInterceptor.Level.HEADERS);
            loggingInterceptor.setColorLevel(Level.INFO);
        } else {
            loggingInterceptor.setPrintLevel(HttpLoggingInterceptor.Level.NONE);
            loggingInterceptor.setColorLevel(Level.OFF);
        }
        builder.addInterceptor(loggingInterceptor);

        // 车机蜂窝基站切换 / Clash Fake-IP 失效时快速发现半死连接（4s 建连 / 10s 读超时）：
        // 4s 建连失败后立即触发 SmartMediaDns 直连 DoH 兜底并在 PlayFragment 8s 换线窗口内自动自愈。
        builder.connectTimeout(4, TimeUnit.SECONDS);
        builder.readTimeout(10, TimeUnit.SECONDS);
        builder.writeTimeout(10, TimeUnit.SECONDS);
        builder.retryOnConnectionFailure(true);
        builder.followRedirects(true);
        builder.followSslRedirects(true);
        builder.proxySelector(proxySelector());
        builder.proxyAuthenticator(proxyAuthenticator());


        try {
            setOkHttpSsl(builder);
        } catch (Throwable th) {
            th.printStackTrace();
        }

//        builder.dns(dnsOverHttps);
        xyz.doikki.videoplayer.exo.SmartMediaDns smartMediaDns =
                new xyz.doikki.videoplayer.exo.SmartMediaDns(
                        new CustomDns(),
                        createDirectDohFallbackDns(),
                        null);
        builder.dns(smartMediaDns);
        builder.eventListenerFactory(smartMediaDns.createEventListenerFactory());
        ItvClient = builder.build();

        // 独立 HTTP/1.1 多连接池供 HLS 并发切片预取使用：
        // 避免 HTTP/2 将并发切片复用到单条 TCP 上触发海外 CDN 单连接限速（~100-250 KB/s）。
        okhttp3.Dispatcher prefetchDispatcher = new okhttp3.Dispatcher();
        prefetchDispatcher.setMaxRequests(24);
        prefetchDispatcher.setMaxRequestsPerHost(12);
        OkHttpClient prefetchClient = ItvClient.newBuilder()
                .protocols(Collections.singletonList(okhttp3.Protocol.HTTP_1_1))
                .connectionPool(new okhttp3.ConnectionPool(12, 2, TimeUnit.MINUTES))
                .dispatcher(prefetchDispatcher)
                .connectTimeout(4, TimeUnit.SECONDS)
                .readTimeout(10, TimeUnit.SECONDS)
                .writeTimeout(10, TimeUnit.SECONDS)
                .build();

        ExoMediaSourceHelper helper = ExoMediaSourceHelper.getInstance(App.getInstance());
        helper.setOkClient(ItvClient);
        helper.setPrefetchClient(prefetchClient);
        helper.setSmartMediaDns(smartMediaDns);
    }

    /**
     * Direct IP-bootstrap DoH fallback (AliDNS 223.5.5.5 + DNSPod 119.29.29.29) used ONLY when
     * SmartMediaDns detects a dead Fake-IP (198.18.0.0/15) or all system-DNS IPs failing.
     */
    private static volatile OkHttpClient directDohHttpClient = null;

    private static OkHttpClient getOrCreateDirectDohHttpClient() {
        OkHttpClient client = directDohHttpClient;
        if (client != null) return client;
        synchronized (OkGoHelper.class) {
            client = directDohHttpClient;
            if (client == null) {
                OkHttpClient.Builder dohBuilder = new OkHttpClient.Builder()
                        .connectTimeout(3, TimeUnit.SECONDS)
                        .readTimeout(3, TimeUnit.SECONDS)
                        .writeTimeout(3, TimeUnit.SECONDS);
                try {
                    setOkHttpSsl(dohBuilder);
                } catch (Throwable ignored) {
                }
                client = dohBuilder.build();
                directDohHttpClient = client;
            }
        }
        return client;
    }

    private static Dns createDirectDohFallbackDns() {
        final OkHttpClient dohHttp = getOrCreateDirectDohHttpClient();
        final String[] endpoints = new String[] {
                "https://223.5.5.5/resolve?type=A&name=",
                "http://119.29.29.29/d?dn="
        };
        return hostname -> {
            if (isIpLiteral(hostname)) {
                return Collections.singletonList(InetAddress.getByName(hostname));
            }
            List<InetAddress> out = new ArrayList<>();
            for (String ep : endpoints) {
                try {
                    okhttp3.Request req = new okhttp3.Request.Builder()
                            .url(ep + java.net.URLEncoder.encode(hostname, "UTF-8"))
                            .header("Accept", "application/dns-json")
                            .build();
                    try (okhttp3.Response resp = dohHttp.newCall(req).execute()) {
                        if (!resp.isSuccessful() || resp.body() == null) continue;
                        String body = resp.body().string().trim();
                        if (body.startsWith("{")) {
                            JsonObject obj = JsonParser.parseString(body).getAsJsonObject();
                            JsonArray answers = obj.has("Answer") ? obj.getAsJsonArray("Answer") : null;
                            if (answers != null) {
                                for (int i = 0; i < answers.size(); i++) {
                                    JsonObject ans = answers.get(i).getAsJsonObject();
                                    int type = ans.has("type") ? ans.get("type").getAsInt() : 0;
                                    String data = ans.has("data") ? ans.get("data").getAsString().trim() : "";
                                    if (type == 1 && isStrictIpv4(data)
                                            && !xyz.doikki.videoplayer.exo.SmartMediaDns.isFakeIpString(data)) {
                                        out.add(InetAddress.getByName(data));
                                    }
                                }
                            }
                        } else if (!body.isEmpty()) {
                            for (String token : body.split(";")) {
                                String ip = token.trim();
                                if (isStrictIpv4(ip)
                                        && !xyz.doikki.videoplayer.exo.SmartMediaDns.isFakeIpString(ip)) {
                                    out.add(InetAddress.getByName(ip));
                                }
                            }
                        }
                        if (!out.isEmpty()) return out;
                    }
                } catch (Throwable ignored) {
                }
            }
            throw new UnknownHostException("Direct DoH fallback failed for " + hostname);
        };
    }

    /** Flushes media connection pools & SmartMediaDns cache (called on manual refresh / recovery). */
    public static void evictMediaConnections(String uriOrHost) {
        try {
            ExoMediaSourceHelper.getInstance(App.getInstance()).onNetworkFailure(uriOrHost);
        } catch (Throwable ignored) {
        }
    }

    public static volatile DnsOverHttps dnsOverHttps = null;

    public static ArrayList<String> dnsHttpsList = new ArrayList<>();

    public static boolean is_doh = false;
    public static volatile Map<String, String> myHosts = null;

    private static synchronized Cache getOrCreateDohCache() {
        if (dohCache == null) {
            dohCache = new Cache(new File(App.getInstance().getCacheDir().getAbsolutePath(), "dohcache"), 100 * 1024 * 1024);
        }
        return dohCache;
    }

    static boolean isStrictIpv4(String str) {
        if (str == null || str.isEmpty()) return false;
        String[] parts = str.split("\\.", -1);
        if (parts.length != 4) return false;
        for (String part : parts) {
            if (part.isEmpty() || part.length() > 3) return false;
            for (int i = 0; i < part.length(); i++) {
                char c = part.charAt(i);
                if (c < '0' || c > '9') return false;
            }
            int val = Integer.parseInt(part);
            if (val < 0 || val > 255) return false;
        }
        return true;
    }

    static boolean isIpLiteral(String str) {
        if (str == null || str.isEmpty()) return false;
        if (str.indexOf('.') >= 0) return isStrictIpv4(str);
        return str.indexOf(':') >= 0;
    }

    public static String getDohUrl(int type) {
        String json=Hawk.get(HawkConfig.DOH_JSON,"");
        if(json.isEmpty())json=dnsConfigJson;
        JsonArray jsonArray = JsonParser.parseString(json).getAsJsonArray();
        if (type >= 1 && type < dnsHttpsList.size()) {
            JsonObject dnsConfig = jsonArray.get(type - 1).getAsJsonObject();
            return dnsConfig.get("url").getAsString();  // 获取对应的 URL
        }
        return "";
    }

    public static void setDnsList() {
        dnsHttpsList.clear();
        String json=Hawk.get(HawkConfig.DOH_JSON,"");
        if(json.isEmpty())json=dnsConfigJson;
        JsonArray jsonArray = JsonParser.parseString(json).getAsJsonArray();
        dnsHttpsList.add("关闭");
        for (int i = 0; i < jsonArray.size(); i++) {
            JsonObject dnsConfig = jsonArray.get(i).getAsJsonObject();
            String name = dnsConfig.has("name") ? dnsConfig.get("name").getAsString() : "Unknown Name";
            dnsHttpsList.add(name);
        }
        if(Hawk.get(HawkConfig.DOH_URL, 0)+1>dnsHttpsList.size())Hawk.put(HawkConfig.DOH_URL, 0);
        myHosts = ApiConfig.get().getMyHost();
    }

    private static List<InetAddress> DohIps(JsonArray ips) {
        List<InetAddress> inetAddresses = new ArrayList<>();
        if (ips != null) {
            for (int j = 0; j < ips.size(); j++) {
                try {
                    InetAddress inetAddress = InetAddress.getByName(ips.get(j).getAsString());
                    inetAddresses.add(inetAddress);  // 添加到 List 中
                } catch (Exception e) {
                    e.printStackTrace();  // 处理无效的 IP 字符串
                }
            }
        }
        return inetAddresses;
    }

    static void initDnsOverHttps() {
        Integer dohSelector=Hawk.get(HawkConfig.DOH_URL, 0);
        JsonArray ips=null;
        try {
            dnsHttpsList.clear();
            dnsHttpsList.add("关闭");
            String json=Hawk.get(HawkConfig.DOH_JSON,"");
            if(json.isEmpty())json=dnsConfigJson;
            JsonArray jsonArray = JsonParser.parseString(json).getAsJsonArray();
            if(dohSelector>jsonArray.size()) {
                Hawk.put(HawkConfig.DOH_URL, 0);
                dohSelector = 0;
            }
            for (int i = 0; i < jsonArray.size(); i++) {
                JsonObject dnsConfig = jsonArray.get(i).getAsJsonObject();
                String name = dnsConfig.has("name") ? dnsConfig.get("name").getAsString() : "Unknown Name";
                dnsHttpsList.add(name);
                if(dohSelector==(i+1))ips = dnsConfig.has("ips") ? dnsConfig.getAsJsonArray("ips") : null;
            }
        } catch (Exception e) {
            e.printStackTrace();
        }

        String dohUrl = getDohUrl(Hawk.get(HawkConfig.DOH_URL, 0));
        if (dohUrl.isEmpty()) {
            dnsOverHttps = null;
            return;
        }

        OkHttpClient.Builder builder = new OkHttpClient.Builder();
        builder.proxySelector(proxySelector());
        builder.proxyAuthenticator(proxyAuthenticator());
        HttpLoggingInterceptor loggingInterceptor = new HttpLoggingInterceptor("OkExoPlayer");
        if (Hawk.get(HawkConfig.DEBUG_OPEN, false)) {
            loggingInterceptor.setPrintLevel(HttpLoggingInterceptor.Level.BODY);
            loggingInterceptor.setColorLevel(Level.INFO);
        } else {
            loggingInterceptor.setPrintLevel(HttpLoggingInterceptor.Level.NONE);
            loggingInterceptor.setColorLevel(Level.OFF);
        }
        builder.addInterceptor(loggingInterceptor);
        try {
            setOkHttpSsl(builder);
        } catch (Throwable th) {
            th.printStackTrace();
        }
        builder.cache(getOrCreateDohCache());
        OkHttpClient dohClient = builder.build();
        dnsOverHttps = new DnsOverHttps.Builder().client(dohClient).url(HttpUrl.get(dohUrl)).bootstrapDnsHosts((ips!=null && !dohUrl.equals("https://doh.pub/dns-query"))?DohIps(ips):null).build();
    }

    // 自定义 DNS 解析器
    static class CustomDns implements Dns {
        private  ConcurrentHashMap<String, List<InetAddress>> map;
        private final String excludeIps = "2409:8087:6c02:14:100::14,2409:8087:6c02:14:100::18,39.134.108.253,39.134.108.245";

        // 接收外部注入的 DoH 实例
        public CustomDns() {
        }
        @NonNull
        @Override
        public List<InetAddress> lookup(@NonNull String hostname) throws UnknownHostException {
            String originalHost = hostname;
            Map<String, String> hosts = myHosts;
            if (hosts == null) hosts = ApiConfig.get().getMyHost();
            if(hosts != null && !hosts.isEmpty() && hosts.containsKey(hostname)) {
                hostname=hosts.get(hostname);
            }
            assert hostname != null;
            if (isValidIpAddress(hostname)) {
                return Collections.singletonList(InetAddress.getByName(hostname));
            }
            else {
                Dns dns = dnsOverHttps != null ? dnsOverHttps : Dns.SYSTEM;
                return  dns.lookup(hostname);
            }
        }

        public synchronized void mapHosts(Map<String,String> hosts) throws UnknownHostException {
            map=new ConcurrentHashMap<>();
            for (Map.Entry<String, String> entry : hosts.entrySet()) {
                String key = entry.getKey();
                String value = entry.getValue();
                if(isValidIpAddress(value)){
                    map.put(key,Collections.singletonList(InetAddress.getByName(value)));
                }else {
                    map.put(key,getAllByName(value));
                }
            }
        }

        private List<InetAddress> getAllByName(String host) {
            try {
                // 获取所有与主机名关联的 IP 地址
                InetAddress[] allAddresses = InetAddress.getAllByName(host);
                if(excludeIps.isEmpty())return Arrays.asList(allAddresses);
                // 创建一个列表用于存储有效的 IP 地址
                List<InetAddress> validAddresses = new ArrayList<>();
                Set<String> excludeIpsSet = new HashSet<>();
                for (String ip : excludeIps.split(",")) {
                    excludeIpsSet.add(ip.trim());  // 添加到集合，去除多余的空格
                }
                for (InetAddress address : allAddresses) {
                    if (!excludeIpsSet.contains(address.getHostAddress())) {
                        validAddresses.add(address);
                    }
                }
                return validAddresses;
            } catch (Exception e) {
                return new ArrayList<>();
            }
        }

        //简单判断减少开销
        private boolean isValidIpAddress(String str) {
            return isIpLiteral(str);
        }

        private boolean isValidIPv4(String str) {
            return isStrictIpv4(str);
        }
    }

    private static volatile OkHttpClient siteClient;

    public static OkHttpClient getSiteClient() { return siteClient; }

    // Keep the shared dispatcher (tag cancellation), cookies, proxy rules and CDN policy.
    private static OkHttpClient buildSiteClient(OkHttpClient base) {
        xyz.doikki.videoplayer.exo.SmartMediaDns dns = new xyz.doikki.videoplayer.exo.SmartMediaDns(
                base.dns(), createDirectDohFallbackDns(), null);
        return base.newBuilder().dns(dns).eventListenerFactory(dns.createEventListenerFactory())
                .connectTimeout(4, TimeUnit.SECONDS)
                .addInterceptor(chain -> {
                    okhttp3.Request request = chain.request();
                    String host = request.url().host();
                    boolean hadFallbackBefore = dns.hasActiveFallback(host);
                    try {
                        return chain.proceed(request);
                    } catch (java.net.ConnectException | java.net.SocketTimeoutException failure) {
                        // connectFailed has updated DNS ranking. Never replay a POST, a cancelled call,
                        // or a post-connect read timeout when fallback was already active before this call.
                        boolean fallbackActivatedNow = !hadFallbackBefore && dns.hasActiveFallback(host);
                        boolean connectFailure = failure instanceof java.net.ConnectException;
                        if (chain.call().isCanceled() || !"GET".equals(request.method())
                                || !dns.hasActiveFallback(host)
                                || (!fallbackActivatedNow && !connectFailure)) {
                            throw failure;
                        }
                        return chain.proceed(request);
                    }
                }).build();
    }

    static volatile OkHttpClient defaultClient = null;
    static volatile OkHttpClient noRedirectClient = null;

    public static OkHttpClient getDefaultClient() {
        return defaultClient;
    }

    public static OkHttpClient getNoRedirectClient() {
        return noRedirectClient;
    }

    public static OkHttpClient getItvClient() {
        return ItvClient;
    }

    public static void init() {
        GitHubCdnInterceptor.init(App.getInstance());
        initDnsOverHttps();

        OkHttpClient.Builder builder = new OkHttpClient.Builder();
        HttpLoggingInterceptor loggingInterceptor = new HttpLoggingInterceptor("OkGo");

        if (Hawk.get(HawkConfig.DEBUG_OPEN, false)) {
            loggingInterceptor.setPrintLevel(HttpLoggingInterceptor.Level.BODY);
            loggingInterceptor.setColorLevel(Level.INFO);
        } else {
            loggingInterceptor.setPrintLevel(HttpLoggingInterceptor.Level.NONE);
            loggingInterceptor.setColorLevel(Level.OFF);
        }

        //builder.retryOnConnectionFailure(false);

        GitHubCdnInterceptor.install(builder);
        builder.addInterceptor(loggingInterceptor);

        builder.readTimeout(DEFAULT_MILLISECONDS, TimeUnit.MILLISECONDS);
        builder.writeTimeout(DEFAULT_MILLISECONDS, TimeUnit.MILLISECONDS);
        builder.connectTimeout(DEFAULT_MILLISECONDS, TimeUnit.MILLISECONDS);

        builder.dns(new CustomDns());
        builder.proxySelector(proxySelector());
        builder.proxyAuthenticator(proxyAuthenticator());
        try {
            setOkHttpSsl(builder);
        } catch (Throwable th) {
            th.printStackTrace();
        }

        HttpHeaders.setUserAgent(Version.userAgent());

        OkHttpClient okHttpClient = builder.build();
        okHttpClient.dispatcher().setMaxRequestsPerHost(10);
        OkGo.getInstance().setOkHttpClient(okHttpClient);

        siteClient = buildSiteClient(okHttpClient);
        defaultClient = okHttpClient;
        noRedirectClient = okHttpClient.newBuilder()
                .followRedirects(false)
                .followSslRedirects(false)
                .build();

        initExoOkHttpClient();
    }

    public static synchronized void reloadDns() {
        initDnsOverHttps();

        OkHttpClient.Builder builder = new OkHttpClient.Builder();
        HttpLoggingInterceptor loggingInterceptor = new HttpLoggingInterceptor("OkGo");

        if (Hawk.get(HawkConfig.DEBUG_OPEN, false)) {
            loggingInterceptor.setPrintLevel(HttpLoggingInterceptor.Level.BODY);
            loggingInterceptor.setColorLevel(Level.INFO);
        } else {
            loggingInterceptor.setPrintLevel(HttpLoggingInterceptor.Level.NONE);
            loggingInterceptor.setColorLevel(Level.OFF);
        }

        GitHubCdnInterceptor.install(builder);
        builder.addInterceptor(loggingInterceptor);

        builder.readTimeout(DEFAULT_MILLISECONDS, TimeUnit.MILLISECONDS);
        builder.writeTimeout(DEFAULT_MILLISECONDS, TimeUnit.MILLISECONDS);
        builder.connectTimeout(DEFAULT_MILLISECONDS, TimeUnit.MILLISECONDS);

        builder.dns(new CustomDns());
        builder.proxySelector(proxySelector());
        builder.proxyAuthenticator(proxyAuthenticator());
        try {
            setOkHttpSsl(builder);
        } catch (Throwable th) {
            th.printStackTrace();
        }

        HttpHeaders.setUserAgent(Version.userAgent());

        OkHttpClient okHttpClient = builder.build();
        okHttpClient.dispatcher().setMaxRequestsPerHost(10);
        OkGo.getInstance().setOkHttpClient(okHttpClient);

        siteClient = buildSiteClient(okHttpClient);
        defaultClient = okHttpClient;
        noRedirectClient = okHttpClient.newBuilder()
                .followRedirects(false)
                .followSslRedirects(false)
                .build();

        initExoOkHttpClient();
        Parser.resetHttpClient();
        com.github.catvod.net.OkHttp.resetClient();
        PlainHttp.reloadAppStack();
    }

    static void initPicasso(OkHttpClient client) {
        client.dispatcher().setMaxRequestsPerHost(10);
        MyOkhttpDownLoader downloader = new MyOkhttpDownLoader(client);
        Picasso picasso = new Picasso.Builder(App.getInstance())
                .downloader(downloader)
                .defaultBitmapConfig(Bitmap.Config.RGB_565)
                .build();
        Picasso.setSingletonInstance(picasso);
    }

    private static synchronized void setOkHttpSsl(OkHttpClient.Builder builder) {
        try {
            // 自定义一个信任所有证书的TrustManager，添加SSLSocketFactory的时候要用到
            final X509TrustManager trustAllCert =
                    new X509TrustManager() {
                        @Override
                        public void checkClientTrusted(java.security.cert.X509Certificate[] chain, String authType) throws CertificateException {
                        }

                        @Override
                        public void checkServerTrusted(java.security.cert.X509Certificate[] chain, String authType) throws CertificateException {
                        }

                        @Override
                        public java.security.cert.X509Certificate[] getAcceptedIssuers() {
                            return new java.security.cert.X509Certificate[]{};
                        }
                    };
            final SSLSocketFactory sslSocketFactory = new SSLSocketFactoryCompat(trustAllCert);
            builder.sslSocketFactory(sslSocketFactory, trustAllCert);
            builder.hostnameVerifier(HttpsUtils.UnSafeHostnameVerifier);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }
}
