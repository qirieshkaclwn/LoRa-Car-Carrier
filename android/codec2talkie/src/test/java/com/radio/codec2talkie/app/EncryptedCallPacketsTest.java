package com.radio.codec2talkie.app;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.fail;

import org.junit.Test;

import java.util.Arrays;

public class EncryptedCallPacketsTest {
    @Test
    public void matchesPcV8PingAndRejectsV7() throws Exception {
        byte[] key = new byte[32];
        for (int i = 0; i < key.length; i++) key[i] = (byte) i;
        EncryptedCallPackets packets = new EncryptedCallPackets(key);
        byte[] ping = {0x12, 0x34, 0x56, 0, 0, 1, 16, 8, 0, 0, 4};
        org.junit.Assert.assertEquals("12345600000195aaac33f4fd35e518", AppUpdater.toHex(packets.seal(ping)));
        byte[] legacy = {0x12, 0x34, 0x56, 0, 0, 1, (byte) 0x82, 0x14, (byte) 0xb3,
                (byte) 0xc2, (byte) 0x8c, 0x46, 0x19, (byte) 0xd8, 0x3d};
        assertNull(packets.open(legacy));
    }

    @Test
    public void roundTripAndReplayProtection() throws Exception {
        byte[] key = new byte[32];
        Arrays.fill(key, (byte) 0x42);
        EncryptedCallPackets sender = new EncryptedCallPackets(key);
        EncryptedCallPackets receiver = new EncryptedCallPackets(key);
        byte[] message = new byte[]{1, 2, 3, 4, 5, 6, 7, 8};

        byte[] packet = sender.seal(message);

        org.junit.Assert.assertEquals(message.length + 4, packet.length);
        assertArrayEquals(message, receiver.open(packet));
        assertNull(receiver.open(packet));
    }

    @Test
    public void rejectsTamperedAndWrongKeyPackets() throws Exception {
        byte[] key = new byte[32];
        Arrays.fill(key, (byte) 0x24);
        EncryptedCallPackets sender = new EncryptedCallPackets(key);
        byte[] packet = sender.seal(new byte[]{9, 8, 7});

        byte[] tampered = packet.clone();
        tampered[tampered.length - 1] ^= 1;
        assertNull(new EncryptedCallPackets(key).open(tampered));

        byte[] otherKey = new byte[32];
        Arrays.fill(otherKey, (byte) 0x25);
        assertNull(new EncryptedCallPackets(otherKey).open(packet));
    }

    @Test
    public void rejectsOversizedPlaintext() throws Exception {
        EncryptedCallPackets sender = new EncryptedCallPackets(new byte[32]);
        try {
            sender.seal(new byte[252]);
            fail("Expected oversized packet to be rejected");
        } catch (IllegalArgumentException expected) {
            // Expected: 255-byte radio limit minus 4-byte tag.
        }
    }
}
