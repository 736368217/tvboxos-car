package com.github.tvbox.osc.update;

import java.net.URI;
import java.util.Locale;

/** Only the selected repository, tag and exact APK can supply a GitHub download. */
public final class ReleaseAsset {
    private ReleaseAsset() {}

    static String githubDigest(String value) {
        if (value == null || value.isEmpty()) return null; // Older GitHub releases have no digest.
        if (!value.matches("(?i)sha256:[a-f0-9]{64}")) throw new IllegalArgumentException("Invalid asset digest");
        return value.substring(7).toLowerCase(Locale.ROOT);
    }

    static boolean matches(String raw, String owner, String repo, String tag, String name) {
        if (raw == null || name == null || !name.matches("[A-Za-z0-9][A-Za-z0-9._-]*\\.apk")
                || tag == null || !tag.matches("[A-Za-z0-9][A-Za-z0-9._-]*")) return false;
        try {
            URI url = URI.create(raw);
            return "https".equalsIgnoreCase(url.getScheme()) && "github.com".equalsIgnoreCase(url.getRawAuthority())
                    && url.getRawQuery() == null && url.getRawFragment() == null
                    && ("/" + owner + "/" + repo + "/releases/download/" + tag + "/" + name).equals(url.getRawPath());
        } catch (IllegalArgumentException invalid) {
            return false;
        }
    }
}
