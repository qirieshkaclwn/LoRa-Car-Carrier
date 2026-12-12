package com.radio.codec2talkie.app;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;

public class CallLinkTest {
    private static final class Peer implements CallLink.Wire {
        final CallLink link = new CallLink(this);
        final ArrayDeque<byte[]> outbox = new ArrayDeque<>();
        final List<byte[]> played = new ArrayList<>();
        byte[] voice = new byte[0];

        @Override public void send(byte[] packet) {
            outbox.add(packet.clone());
        }

        @Override public void play(byte[] voice, boolean low) {
            played.add(voice.clone());
        }

        @Override public byte[] takeVoice(boolean low) {
            return voice;
        }

        @Override public void stateChanged(CallLink.State state) {}

        void deliverTo(Peer peer, long now) throws IOException {
            while (!outbox.isEmpty()) peer.link.receive(outbox.removeFirst(), now);
        }
    }

    private static long exchange(Peer first, Peer second, long now, int duration) throws IOException {
        long end = now + duration;
        for (; now < end; now += 25) {
            first.link.tick(now);
            second.link.tick(now);
            first.deliverTo(second, now);
            second.deliverTo(first, now);
        }
        return now;
    }

    @Test
    public void idlePeerIgnoresDiscoveryAndBothJoinedPeersExchangeVoice() throws Exception {
        Peer first = new Peer();
        Peer second = new Peer();
        first.link.toggle(0);
        long now = exchange(first, second, 0, 32_000);
        assertEquals(CallLink.State.WAITING, first.link.state());
        assertEquals(CallLink.State.IDLE, second.link.state());
        assertTrue(second.played.isEmpty());

        first.voice = new byte[]{11, 12, 13, 14};
        second.voice = new byte[]{21, 22, 23, 24};
        second.link.toggle(now);
        exchange(first, second, now, 6000);
        assertEquals(CallLink.State.ACTIVE, first.link.state());
        assertEquals(CallLink.State.ACTIVE, second.link.state());
        assertArrayEquals(second.voice, first.played.get(0));
        assertArrayEquals(first.voice, second.played.get(0));
    }

    @Test
    public void peerStaysInChannelAfterDepartureAndReconnects() throws Exception {
        Peer first = new Peer();
        Peer second = new Peer();
        first.link.toggle(0);
        second.link.toggle(0);
        long now = exchange(first, second, 0, 6000);
        assertEquals(CallLink.State.ACTIVE, first.link.state());
        assertEquals(CallLink.State.ACTIVE, second.link.state());

        first.link.toggle(now);
        now = exchange(first, second, now, 1500);
        assertEquals(CallLink.State.IDLE, first.link.state());
        assertEquals(CallLink.State.WAITING, second.link.state());

        first.link.toggle(now);
        now = exchange(first, second, now, 6000);
        assertEquals(CallLink.State.ACTIVE, first.link.state());
        assertEquals(CallLink.State.ACTIVE, second.link.state());

        // Lose the peer without delivering its departure packet.
        first.link.toggle(now);
        second.link.tick(now + 5000);
        assertEquals(CallLink.State.WAITING, second.link.state());
    }

    @Test
    public void keepsFullQualityAtNormalLoRaRoundTrip() throws Exception {
        Peer phone = new Peer();
        phone.link.toggle(0);
        phone.link.tick(350);
        long token = ByteBuffer.wrap(phone.outbox.removeFirst()).getLong(4);
        phone.link.receive(reply(token, 1, 2, new byte[0]), 500);

        for (int id = 1; id <= 10; id++) {
            long pollAt = 500 + (id - 1) * 520L;
            assertEquals(4, phone.outbox.removeFirst()[16]);
            phone.link.receive(reply(token, id, 5, new byte[0]), pollAt + 475);
            phone.link.tick(pollAt + 520);
        }

        assertEquals(CallLink.State.ACTIVE, phone.link.state());
    }

    @Test
    public void acceptsLateVoiceOnceAndIgnoresStaleReplies() throws Exception {
        Peer phone = new Peer();
        phone.link.toggle(0);
        phone.link.tick(350);
        long token = ByteBuffer.wrap(phone.outbox.removeFirst()).getLong(4);
        phone.link.receive(reply(token, 0, 2, new byte[0]), 500); // ACCEPT
        phone.link.tick(1020); // Poll 2 has already gone out when reply 1 arrives.
        byte[] voice = {1, 2, 3, 4};
        phone.link.receive(reply(token, 1, 5, voice), 1030);
        phone.link.receive(reply(token, 1, 5, voice), 1040);
        phone.link.receive(reply(token, 3, 5, voice), 1050);
        assertEquals(1, phone.played.size());
        assertArrayEquals(voice, phone.played.get(0));
    }

    @Test
    public void lowersQualityAfterMissedTurnsAndRecoversAfterStableTurns() throws Exception {
        Peer phone = new Peer();
        phone.voice = new byte[]{1, 2, 3, 4};
        phone.link.toggle(0);
        phone.link.tick(350);
        long token = ByteBuffer.wrap(phone.outbox.removeFirst()).getLong(4);
        phone.link.receive(reply(token, 1, 2, new byte[0]), 500);
        phone.link.metrics(500);

        // Six consecutive unanswered turns are enough to enter the 450 bit/s fallback.
        for (int id = 1; id <= 6; id++) {
            assertEquals(4, phone.outbox.removeFirst()[16]);
            phone.link.tick(500 + id * 520L);
        }
        assertEquals(CallLink.State.ACTIVE_LOW, phone.link.state());

        // Eight timely turns are enough to return to 700C.
        long pollAt = 500 + 6 * 520L;
        for (int id = 7; id <= 14; id++) {
            assertEquals(8, phone.outbox.removeFirst()[16]);
            phone.link.receive(reply(token, id, 9, new byte[]{1, 2, 3}), pollAt + 350);
            phone.link.tick(pollAt + 520);
            pollAt += 520;
        }
        assertEquals(4, phone.outbox.removeFirst()[16]);
        assertEquals(CallLink.State.ACTIVE, phone.link.state());
        CallLink.Metrics metrics = phone.link.metrics(15_000);
        assertEquals(350, metrics.roundTripMs);
        assertTrue(metrics.missedPercent >= 0);
        assertTrue(metrics.receiveBps > 0);
        assertTrue(metrics.sendBps > metrics.receiveBps);
    }

    private static byte[] reply(long token, int id, int type, byte[] payload) {
        return ByteBuffer.allocate(17 + payload.length).putInt(0x4c524302)
                .putLong(token).putInt(id).put((byte) type).put(payload).array();
    }
}
