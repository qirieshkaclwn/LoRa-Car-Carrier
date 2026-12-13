/* Authenticated LoRa Car packets, GPL-2.0. */
package com.radio.codec2talkie.app;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.Set;

import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

final class EncryptedCallPackets {
    private static final byte[] CONTEXT = "LoRa Car call v7".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] ENC_LABEL = "enc".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] MAC_LABEL = "mac".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] IV_LABEL = "iv".getBytes(StandardCharsets.US_ASCII);
    static final int CLEAR_PREFIX = 6;
    static final int TAG_SIZE = 4;
    static final int MAX_PACKET = 255;
    private static final int RECENT_NONCES = 2048;

    private final SecretKeySpec encKey;
    private final SecretKeySpec macKey;
    private final Set<ByteBuffer> received = new LinkedHashSet<>();

    EncryptedCallPackets(byte[] key) throws GeneralSecurityException {
        if (key.length != 32) throw new IllegalArgumentException("Expected a 256-bit key");
        this.encKey = new SecretKeySpec(hmacSha256(key, ENC_LABEL, new byte[0]), "AES");
        this.macKey = new SecretKeySpec(hmacSha256(key, MAC_LABEL, new byte[0]), "HmacSHA256");
    }

    byte[] seal(byte[] message) throws GeneralSecurityException {
        if (message.length > MAX_PACKET - TAG_SIZE) {
            throw new IllegalArgumentException("Radio packet too long");
        }
        int prefixLen = Math.min(CLEAR_PREFIX, message.length);
        byte[] prefix = Arrays.copyOf(message, prefixLen);
        byte[] tail = Arrays.copyOfRange(message, prefixLen, message.length);
        byte[] cipherTail = runCtr(Cipher.ENCRYPT_MODE, prefix, tail);
        byte[] tag = Arrays.copyOf(hmacSha256(macKey.getEncoded(), prefix, cipherTail), TAG_SIZE);
        return ByteBuffer.allocate(prefix.length + cipherTail.length + TAG_SIZE)
                .put(prefix).put(cipherTail).put(tag).array();
    }

    byte[] open(byte[] packet) throws GeneralSecurityException {
        return open(packet, false);
    }

    boolean hasSeenNonce(byte[] packet) {
        return packet.length >= CLEAR_PREFIX
                && received.contains(ByteBuffer.wrap(Arrays.copyOf(packet, CLEAR_PREFIX)));
    }

    byte[] open(byte[] packet, boolean allowDiagnosticReplay) throws GeneralSecurityException {
        if (packet.length < TAG_SIZE || packet.length > MAX_PACKET) return null;
        int bodyLen = packet.length - TAG_SIZE;
        int prefixLen = Math.min(CLEAR_PREFIX, bodyLen);
        byte[] prefix = Arrays.copyOf(packet, prefixLen);
        byte[] cipherTail = Arrays.copyOfRange(packet, prefixLen, bodyLen);
        byte[] tag = Arrays.copyOfRange(packet, bodyLen, packet.length);
        byte[] expectedTag = Arrays.copyOf(hmacSha256(macKey.getEncoded(), prefix, cipherTail), TAG_SIZE);
        if (!MessageDigest.isEqual(expectedTag, tag)) return null;

        ByteBuffer entry = ByteBuffer.wrap(prefix);
        if (prefixLen == CLEAR_PREFIX) {
            if (!allowDiagnosticReplay && received.contains(entry)) return null;
            received.add(entry);
            if (received.size() > RECENT_NONCES) {
                java.util.Iterator<ByteBuffer> oldest = received.iterator();
                oldest.next();
                oldest.remove();
            }
        }
        byte[] plainTail = runCtr(Cipher.DECRYPT_MODE, prefix, cipherTail);
        return ByteBuffer.allocate(bodyLen).put(prefix).put(plainTail).array();
    }

    private byte[] runCtr(int mode, byte[] prefix, byte[] data) throws GeneralSecurityException {
        if (data.length == 0) return data;
        byte[] iv = Arrays.copyOf(hmacSha256(encKey.getEncoded(), IV_LABEL, prefix), 16);
        Cipher cipher = Cipher.getInstance("AES/CTR/NoPadding");
        cipher.init(mode, encKey, new IvParameterSpec(iv));
        return cipher.doFinal(data);
    }

    private static byte[] hmacSha256(byte[] keyBytes, byte[] part1, byte[] part2)
            throws GeneralSecurityException {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(keyBytes, "HmacSHA256"));
        mac.update(CONTEXT);
        mac.update(part1);
        mac.update(part2);
        return mac.doFinal();
    }
}
