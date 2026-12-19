package com.github.tvbox.osc.diag;

import android.content.Context;
import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;

import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/** Device-only diagnostic authorization. Not part of the APK, playback backup, or diagnostic export. */
final class UploadCredential {
    private static final String ALIAS = "diagnostic-upload-v1";
    private static final String PROVIDER = "AndroidKeyStore";
    private static final String CIPHER = "AES/GCM/NoPadding";

    private static SecretKey key(boolean create) throws Exception {
        KeyStore store = KeyStore.getInstance(PROVIDER);
        store.load(null);
        SecretKey key = (SecretKey) store.getKey(ALIAS, null);
        if (key != null || !create) return key;
        KeyGenerator gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, PROVIDER);
        gen.init(new KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256).build());
        return gen.generateKey();
    }

    static String read(Context context) {
        try {
            SharedPreferences prefs = context.getSharedPreferences(ALIAS, Context.MODE_PRIVATE);
            String value = prefs.getString("value", null);
            if (value == null) return "";
            byte[] iv = Base64.decode(prefs.getString("iv", ""), Base64.NO_WRAP);
            Cipher cipher = Cipher.getInstance(CIPHER);
            cipher.init(Cipher.DECRYPT_MODE, key(false), new GCMParameterSpec(128, iv));
            return new String(cipher.doFinal(Base64.decode(value, Base64.NO_WRAP)), StandardCharsets.UTF_8);
        } catch (Exception unavailable) {
            return "";
        }
    }

    static boolean write(Context context, String token) {
        SharedPreferences.Editor prefs = context.getSharedPreferences(ALIAS, Context.MODE_PRIVATE).edit();
        if (token.isEmpty()) return prefs.clear().commit();
        if (!token.matches("[!-~]{1,512}")) return false;
        try {
            Cipher cipher = Cipher.getInstance(CIPHER);
            cipher.init(Cipher.ENCRYPT_MODE, key(true));
            byte[] sealed = cipher.doFinal(token.getBytes(StandardCharsets.UTF_8));
            return prefs.putString("iv", Base64.encodeToString(cipher.getIV(), Base64.NO_WRAP))
                    .putString("value", Base64.encodeToString(sealed, Base64.NO_WRAP)).commit();
        } catch (Exception unavailable) {
            return false;
        }
    }
}
