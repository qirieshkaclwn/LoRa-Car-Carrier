/* Local storage for the shared call key, GPL-2.0. */
package com.radio.codec2talkie.app;

import android.content.Context;
import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.SecureRandom;
import java.util.Arrays;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

public final class CallKeyStore {
    private static final String PREF = "encrypted_call_key";
    private static final String ALIAS = "loracar_call_key_wrap_v1";
    private static final int NONCE_SIZE = 12;

    private CallKeyStore() {}

    private static SharedPreferences preferences(Context context) {
        return context.getSharedPreferences("call_key", Context.MODE_PRIVATE);
    }

    public static boolean hasKey(Context context) {
        return preferences(context).contains(PREF);
    }

    public static byte[] generate() {
        byte[] key = new byte[32];
        new SecureRandom().nextBytes(key);
        return key;
    }

    public static String format(byte[] key) {
        return Base64.encodeToString(key, Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING);
    }

    public static byte[] parse(String text) {
        String value = text.trim();
        if (!value.matches("[A-Za-z0-9_-]{43}")) throw new IllegalArgumentException("Invalid key");
        byte[] key = Base64.decode(value, Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING);
        if (key.length != 32 || !format(key).equals(value)) {
            Arrays.fill(key, (byte)0);
            throw new IllegalArgumentException("Invalid key");
        }
        return key;
    }

    public static void save(Context context, byte[] key) throws GeneralSecurityException, IOException {
        if (key.length != 32) throw new IllegalArgumentException("Invalid key");
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, wrappingKey(true));
        byte[] iv = cipher.getIV();
        if (iv.length != NONCE_SIZE) throw new GeneralSecurityException("Unexpected key nonce size");
        byte[] sealed = cipher.doFinal(key);
        byte[] blob = ByteBuffer.allocate(iv.length + sealed.length).put(iv).put(sealed).array();
        if (!preferences(context).edit().putString(PREF, Base64.encodeToString(blob, Base64.NO_WRAP)).commit()) {
            throw new IOException("Could not save call key");
        }
    }

    public static byte[] load(Context context) throws GeneralSecurityException, IOException {
        String value = preferences(context).getString(PREF, null);
        if (value == null) throw new GeneralSecurityException("Call key is missing");
        byte[] encrypted = Base64.decode(value, Base64.NO_WRAP);
        if (encrypted.length != NONCE_SIZE + 32 + 16) throw new GeneralSecurityException("Invalid key record");
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, wrappingKey(false), new GCMParameterSpec(128, encrypted, 0, NONCE_SIZE));
        return cipher.doFinal(encrypted, NONCE_SIZE, encrypted.length - NONCE_SIZE);
    }

    private static synchronized SecretKey wrappingKey(boolean create) throws GeneralSecurityException, IOException {
        KeyStore store = KeyStore.getInstance("AndroidKeyStore");
        store.load(null);
        SecretKey key = (SecretKey)store.getKey(ALIAS, null);
        if (key != null) return key;
        if (!create) throw new GeneralSecurityException("Android Keystore key is missing");
        KeyGenerator generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        generator.init(new KeyGenParameterSpec.Builder(ALIAS,
                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setKeySize(256)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build());
        return generator.generateKey();
    }
}
