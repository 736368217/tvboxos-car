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

    @NonNull
    @Override
    public List<InetAddress> lookup(@NonNull String hostname) throws UnknownHostException {
        String target = get(hostname);
        if (OkGoHelper.isIpLiteral(target)) {
            return Collections.singletonList(InetAddress.getByName(target));
        }
        Dns dns = OkGoHelper.dnsOverHttps != null ? OkGoHelper.dnsOverHttps : Dns.SYSTEM;
        return dns.lookup(target);
    }
}
