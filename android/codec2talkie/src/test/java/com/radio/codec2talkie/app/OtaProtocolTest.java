package com.radio.codec2talkie.app;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

public class OtaProtocolTest {
    @Test
    public void encodesControlAndChunkFramesInBigEndianLayout() {
        byte[] hash = new byte[32];
        for (int i = 0; i < 32; i++) hash[i] = (byte) (i + 1);

        byte[] begin = OtaProtocol.encodeBegin(542612, hash);
        assertEquals(37, begin.length);
        assertEquals(OtaProtocol.CMD_BEGIN, begin[0]);
        assertEquals(542612, ByteBuffer.wrap(begin, 1, 4).getInt());

        byte[] end = OtaProtocol.encodeEnd(542612, hash);
        assertEquals(37, end.length);
        assertEquals(OtaProtocol.CMD_END, end[0]);

        byte[] src = {10, 20, 30, 40, 50};
        byte[] chunk = OtaProtocol.encodeChunk(1024, src, 1, 3);
        assertEquals(8, chunk.length);
        assertEquals(OtaProtocol.CMD_DATA, chunk[0]);
        assertEquals(1024, ByteBuffer.wrap(chunk, 1, 4).getInt());
        assertArrayEquals(new byte[]{20, 30, 40}, java.util.Arrays.copyOfRange(chunk, 5, 8));
        assertArrayEquals(new byte[]{OtaProtocol.CMD_ABORT}, OtaProtocol.encodeAbort());
    }

    @Test
    public void decodesBoardEventsAndComputesAlignedChunkSize() {
        byte[] raw = {(byte) 0x82, 0x00, 0x01, 0x00, 0x00};
        OtaProtocol.Event ev = OtaProtocol.decodeEvent(raw);
        assertNotNull(ev);
        assertEquals(OtaProtocol.EV_PROGRESS, ev.code);
        assertEquals(65536L, ev.value);
        assertNull(OtaProtocol.decodeEvent(new byte[]{1, 2}));

        assertEquals(480, OtaProtocol.chunkPayloadSize(509));
        assertEquals(176, OtaProtocol.chunkPayloadSize(182));
        assertEquals(32, OtaProtocol.chunkPayloadSize(37));
        assertEquals(0, OtaProtocol.chunkPayloadSize(36));
        assertEquals(0, OtaProtocol.chunkPayloadSize(20));
    }

    private static byte[] image(int length) {
        byte[] bytes = new byte[length];
        new java.util.Random(42).nextBytes(bytes);
        bytes[0] = (byte) 0xe9;
        bytes[12] = 5;
        bytes[13] = 0;
        ByteBuffer.wrap(bytes).putInt(32, 0x3254cdab);
        return bytes;
    }

    private static String hash(byte[] bytes) throws Exception {
        return AppUpdater.toHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    private static byte[] event(byte code, int value) {
        return ByteBuffer.allocate(5).put(code).putInt(value).array();
    }

    @Test
    public void rejectsMissingHashDamagedImageAndUsbBootloaderBeforeBegin() throws Exception {
        byte[] image = image(100);
        String valid = hash(image);
        assertThrows(IOException.class, () -> OtaProtocol.verifyImage(image, ""));
        image[99] ^= 1;
        assertThrows(IOException.class, () -> OtaProtocol.verifyImage(image, valid));
        Arrays.fill(image, 32, 36, (byte) 0xff);
        assertThrows(IOException.class, () -> OtaProtocol.verifyImage(image, hash(image)));
        assertThrows(IOException.class, () -> OtaProtocol.verifyImage(new byte[0], valid));
        assertThrows(IllegalArgumentException.class, () ->
                OtaProtocol.encodeChunk(1, image, Integer.MAX_VALUE, 2));
    }

    @Test
    public void sendsImageInOrderAndWaitsForFinalAckAcrossMtuSizes() throws Exception {
        for (int payload : new int[]{37, 182, 504}) {
            byte[] image = image(9307);
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(image);
            ByteArrayOutputStream flash = new ByteArrayOutputStream();
            OtaTransfer transfer = new OtaTransfer();
            List<Integer> progress = new ArrayList<>();
            transfer.send(image, hash(image), payload, (packet, response) -> {
                assertTrue(packet.length <= payload);
                assertEquals(packet[0] != OtaProtocol.CMD_DATA, response);
                switch (packet[0]) {
                    case OtaProtocol.CMD_BEGIN:
                        assertArrayEquals(OtaProtocol.encodeBegin(image.length, digest), packet);
                        transfer.onOtaPacket(event(OtaProtocol.EV_READY, 0));
                        break;
                    case OtaProtocol.CMD_DATA:
                        assertEquals(flash.size(), ByteBuffer.wrap(packet).getInt(1));
                        flash.write(packet, 5, packet.length - 5);
                        if (flash.size() - progress.get(progress.size() - 1) >= 4096
                                || flash.size() == image.length) {
                            transfer.onOtaPacket(event(OtaProtocol.EV_PROGRESS, flash.size()));
                        }
                        break;
                    case OtaProtocol.CMD_END:
                        assertEquals(image.length, (int) progress.get(progress.size() - 1));
                        assertArrayEquals(OtaProtocol.encodeEnd(image.length, digest), packet);
                        transfer.onOtaPacket(event(OtaProtocol.EV_DONE, flash.size()));
                        transfer.onOtaDisconnected();
                        break;
                    default:
                        throw new AssertionError("Unexpected command");
                }
            }, (written, total) -> progress.add(written));
            assertEquals(4, progress.size());
            assertArrayEquals(image, flash.toByteArray());
        }
    }

    @Test
    public void cancellingBeforeReadyStillAbortsOnBoard() {
        OtaTransfer transfer = new OtaTransfer();
        byte[] image = image(100);
        List<Byte> sent = new ArrayList<>();
        assertThrows(IOException.class, () -> transfer.send(image, hash(image), 182, (packet, response) -> {
            sent.add(packet[0]);
            transfer.cancel();
        }, (written, total) -> {}));
        assertEquals(Arrays.asList(OtaProtocol.CMD_BEGIN, OtaProtocol.CMD_ABORT), sent);
    }

    @Test
    public void rejectsBoardErrorAndInvalidProgressWithoutCommitting() {
        for (byte[] reply : new byte[][]{event(OtaProtocol.EV_PROGRESS, -1),
                event(OtaProtocol.EV_ERROR, 5), event(OtaProtocol.EV_PROGRESS, 105)}) {
            byte[] image = image(100);
            OtaTransfer transfer = new OtaTransfer();
            List<Byte> sent = new ArrayList<>();
            assertThrows(IOException.class, () -> transfer.send(image, hash(image), 182, (packet, response) -> {
                sent.add(packet[0]);
                if (packet[0] == OtaProtocol.CMD_BEGIN) transfer.onOtaPacket(event(OtaProtocol.EV_READY, 0));
                if (packet[0] == OtaProtocol.CMD_DATA) transfer.onOtaPacket(reply);
            }, (written, total) -> {}));
            assertEquals(Arrays.asList(OtaProtocol.CMD_BEGIN, OtaProtocol.CMD_DATA, OtaProtocol.CMD_ABORT), sent);
        }
    }
}
