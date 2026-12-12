/* Authenticated LoRa Car packets, GPL-2.0. */
package com.radio.codec2talkie.app;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.Set;

import javax.crypto.AEADBadTagException;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

final class EncryptedCallPackets {
    private static final byte[] CONTEXT = "LoRa Car call v2".getBytes(StandardCharsets.US_ASCII);
    private static final int NONCE_SIZE = 12;
    private static final int TAG_SIZE = 16;
    private static final int MAX_PACKET = 180;
    private static final int RECENT_NONCES = 2048;

    private final SecretKeySpec key;
    private final SecureRandom random = new SecureRandom();
    private final Set<ByteBuffer> received = new LinkedHashSet<>();

    EncryptedCallPackets(byte[] key) {
        if (key.length != 32) throw new IllegalArgumentException("Expected a 256-bit key");
        this.key = new SecretKeySpec(key, "AES");
    }

    byte[] seal(byte[] message) throws GeneralSecurityException {
        if (message.length > MAX_PACKET - NONCE_SIZE - TAG_SIZE) {
            throw new IllegalArgumentException("Radio packet too long");
        }
        byte[] nonce = new byte[NONCE_SIZE];
        random.nextBytes(nonce);
        byte[] ciphertext = run(Cipher.ENCRYPT_MODE, nonce, message);
        return ByteBuffer.allocate(nonce.length + ciphertext.length).put(nonce).put(ciphertext).array();
    }

    byte[] open(byte[] packet) throws GeneralSecurityException {
        if (packet.length <= NONCE_SIZE + TAG_SIZE || packet.length > MAX_PACKET) return null;
        byte[] nonce = Arrays.copyOf(packet, NONCE_SIZE);
        ByteBuffer entry = ByteBuffer.wrap(nonce);
        if (received.contains(entry)) return null;
        try {
            byte[] message = run(Cipher.DECRYPT_MODE, nonce, Arrays.copyOfRange(packet, NONCE_SIZE, packet.length));
            received.add(entry);
            if (received.size() > RECENT_NONCES) {
                java.util.Iterator<ByteBuffer> oldest = received.iterator();
                oldest.next();
                oldest.remove();
            }
            return message;
        } catch (AEADBadTagException invalid) {
            return null;
        }
    }

    private byte[] run(int mode, byte[] nonce, byte[] data) throws GeneralSecurityException {
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(mode, key, new GCMParameterSpec(TAG_SIZE * 8, nonce));
        cipher.updateAAD(CONTEXT);
        return cipher.doFinal(data);
    }
}
