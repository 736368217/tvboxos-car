package com.github.catvod.net;

import androidx.annotation.NonNull;

import com.github.tvbox.osc.util.OkGoHelper;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import okhttp3.Dns;

public class OkDns implements Dns {

    private final ConcurrentHashMap<String, String> hosts = new ConcurrentHashMap<>();

    public void addAll(List<String> hosts) {
        if (hosts == null) return;
        for (String host : hosts) {
            if (host == null) continue;
            String[] splits = host.split("=", 2);
            if (splits.length == 2) {
                String key = splits[0].trim().toLowerCase(Locale.ROOT);
                String value = splits[1].trim();
                if (!key.isEmpty() && !value.isEmpty()) {
                    this.hosts.put(key, value);
                }
            }
        }
    }

    public void clear() {
        hosts.clear();
    }

    private String get(String hostname) {
        String lower = hostname.toLowerCase(Locale.ROOT);
        String target = hosts.get(lower);
        if (target != null) return target;
        for (Map.Entry<String, String> entry : hosts.entrySet()) {
            String key = entry.getKey();
            if (lower.equals(key) || lower.endsWith("." + key)) {
                return entry.getValue();
            }
        }
        return hostname;
    }

    private static boolean isStrictIpv4(String str) {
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

    private static boolean isIpLiteral(String str) {
        if (str == null || str.isEmpty()) return false;
        if (str.indexOf('.') >= 0) return isStrictIpv4(str);
        return str.indexOf(':') >= 0;
    }

    @NonNull
    @Override
    public List<InetAddress> lookup(@NonNull String hostname) throws UnknownHostException {
        String target = get(hostname);
        if (isIpLiteral(target)) {
            return Collections.singletonList(InetAddress.getByName(target));
        }
        Dns dns = OkGoHelper.dnsOverHttps != null ? OkGoHelper.dnsOverHttps : Dns.SYSTEM;
        return dns.lookup(target);
    }
}
