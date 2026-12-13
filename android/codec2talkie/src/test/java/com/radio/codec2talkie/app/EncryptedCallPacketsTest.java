package com.radio.codec2talkie.app;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.fail;

import org.junit.Test;

import java.util.Arrays;

public class EncryptedCallPacketsTest {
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
