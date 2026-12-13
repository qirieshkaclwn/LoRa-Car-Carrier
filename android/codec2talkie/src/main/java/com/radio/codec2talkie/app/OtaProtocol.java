/* BLE OTA framing helper for ESP32-C3 updates, GPL-2.0. */
package com.radio.codec2talkie.app;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.UUID;

/** Encodes and decodes LoRa Car BLE OTA control/data packets (MTU-aware). */
public final class OtaProtocol {
    public static final UUID OTA_CHARACTERISTIC_UUID =
            UUID.fromString("00000004-ba2a-46c9-ae49-01b0961f68bb");

    public static final byte CMD_BEGIN = 0x01;
    public static final byte CMD_DATA = 0x02;
    public static final byte CMD_END = 0x03;
    public static final byte CMD_ABORT = 0x04;

    public static final byte EV_READY = (byte) 0x81;
    public static final byte EV_PROGRESS = (byte) 0x82;
    public static final byte EV_DONE = (byte) 0x83;
    public static final byte EV_ERROR = (byte) 0x8f;

    public static final int MAX_FIRMWARE_BYTES = 1310720;
    public static final int CONTROL_SIZE = 37;
    public static final int DATA_HEADER_SIZE = 5;
    private static final int MAX_CHUNK_BYTES = 480;
    public static final int FLOW_WINDOW_BYTES = 4096;

    public static final class Event {
        public final byte code;
        public final long value;

        public Event(byte code, long value) {
            this.code = code;
            this.value = value;
        }
    }

    private OtaProtocol() {}

    static byte[] verifyImage(byte[] image, String expectedHash) throws IOException {
        // ESP image header, ESP32-C3 chip ID, then esp_app_desc_t after the
        // first segment header. A merged USB image starts with a bootloader.
        ByteBuffer header = ByteBuffer.wrap(image).order(ByteOrder.LITTLE_ENDIAN);
        if (image.length < 36 || image.length > MAX_FIRMWARE_BYTES
                || header.get(0) != (byte) 0xe9 || header.getShort(12) != 5
                || header.getInt(32) != 0xabcd5432) {
            throw new IOException("Нужен OTA-образ приложения ESP32-C3");
        }
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(image);
            if (!AppUpdater.toHex(hash).equalsIgnoreCase(expectedHash)) {
                throw new IOException("Не совпадает SHA-256 прошивки");
            }
            return hash;
        } catch (NoSuchAlgorithmException impossible) {
            throw new IOException(impossible);
        }
    }

    public static byte[] encodeBegin(int totalBytes, byte[] sha256) {
        return encodeControl(CMD_BEGIN, totalBytes, sha256);
    }

    public static byte[] encodeEnd(int totalBytes, byte[] sha256) {
        return encodeControl(CMD_END, totalBytes, sha256);
    }

    public static byte[] encodeAbort() {
        return new byte[]{CMD_ABORT};
    }

    public static byte[] encodeChunk(int offset, byte[] source, int srcOffset, int length) {
        if (length <= 0 || length > MAX_CHUNK_BYTES || offset < 0 || offset > MAX_FIRMWARE_BYTES - length
                || source == null || srcOffset < 0 || srcOffset > source.length - length) {
            throw new IllegalArgumentException("Invalid OTA chunk range");
        }
        ByteBuffer buf = ByteBuffer.allocate(DATA_HEADER_SIZE + length);
        buf.put(CMD_DATA).putInt(offset).put(source, srcOffset, length);
        return buf.array();
    }

    public static Event decodeEvent(byte[] packet) {
        if (packet == null || packet.length != 5) return null;
        long val = ((packet[1] & 0xffL) << 24)
                | ((packet[2] & 0xffL) << 16)
                | ((packet[3] & 0xffL) << 8)
                | (packet[4] & 0xffL);
        return new Event(packet[0], val);
    }

    /** Returns zero if even BEGIN and END cannot fit a single GATT write. */
    public static int chunkPayloadSize(int maxWritePayload) {
        if (maxWritePayload < CONTROL_SIZE) return 0;
        int available = Math.min(MAX_CHUNK_BYTES, maxWritePayload - DATA_HEADER_SIZE);
        return (available / 16) * 16;
    }

    private static byte[] encodeControl(byte cmd, int totalBytes, byte[] sha256) {
        if (totalBytes <= 0 || totalBytes > MAX_FIRMWARE_BYTES) {
            throw new IllegalArgumentException("Invalid firmware size");
        }
        if (sha256 == null || sha256.length != 32) {
            throw new IllegalArgumentException("Expected 32-byte SHA-256");
        }
        return ByteBuffer.allocate(CONTROL_SIZE).put(cmd).putInt(totalBytes).put(sha256).array();
    }
}
