package com.github.tvbox.osc.server;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.concurrent.TimeUnit;

/** Separate short-lived grants for an explicitly opened remote panel and a diagnostic export. */
final class LanAccess {
    private static final SecureRandom RANDOM = new SecureRandom();
    static final String COOKIE = "tvbox_pair";
    private final long lifetimeMs;
    private String key;
    private long issuedAt;

    LanAccess(long lifetimeMs) { this.lifetimeMs = lifetimeMs; }

    static long now() { return TimeUnit.NANOSECONDS.toMillis(System.nanoTime()); }

    synchronized String issue(long now) {
        byte[] bytes = new byte[16];
        RANDOM.nextBytes(bytes);
        StringBuilder value = new StringBuilder(32);
        for (byte b : bytes) value.append(Character.forDigit((b & 255) >>> 4, 16)).append(Character.forDigit(b & 15, 16));
        key = value.toString();
        issuedAt = now;
        return key;
    }

    synchronized void clear() { key = null; }

    synchronized boolean accepts(String supplied, long now) {
        if (key == null || supplied == null || key.length() != supplied.length()
                || now < issuedAt || now - issuedAt >= lifetimeMs) return false;
        return MessageDigest.isEqual(key.getBytes(StandardCharsets.UTF_8), supplied.getBytes(StandardCharsets.UTF_8));
    }

    boolean acceptsCookie(String header, long now) {
        if (header == null) return false;
        for (String part : header.split(";")) {
            String pair = part.trim();
            if (pair.startsWith(COOKIE + "=") && accepts(pair.substring(COOKIE.length() + 1), now)) return true;
        }
        return false;
    }

    static boolean entryPage(String path) {
        return "/".equals(path) || "/push.html".equals(path) || "/api.html".equals(path) || "/transfer.html".equals(path);
    }

    static boolean validBody(String length, String encoding, long limit) {
        if (encoding != null || length == null || !length.matches("[0-9]{1,19}")) return false;
        try { return Long.parseLong(length) <= limit; }
        catch (NumberFormatException ignored) { return false; }
    }
}
