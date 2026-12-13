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
        final CallLink link;
        final ArrayDeque<byte[]> outbox = new ArrayDeque<>();
        final List<byte[]> played = new ArrayList<>();
        final List<CallLink.VoiceCodec> playedCodecs = new ArrayList<>();
        byte[] voice = new byte[0];
        int currentBw = 125000;

        Peer() {
            this(true);
        }

        Peer(boolean encrypted) {
            link = new CallLink(this, encrypted);
        }

        Peer(boolean encrypted, boolean pttMode, boolean pttHighRate) {
            this(encrypted, pttMode, pttHighRate, CallLink.BwMode.FIXED_125);
        }

        Peer(boolean encrypted, boolean pttMode, boolean pttHighRate, CallLink.BwMode bwMode) {
            link = new CallLink(this, encrypted, pttMode, pttHighRate, bwMode);
            currentBw = bwMode.startBandwidthHz;
        }

        @Override public void send(byte[] packet) {
            outbox.add(packet.clone());
        }

        @Override public void play(byte[] voice, CallLink.VoiceCodec codec) {
            played.add(voice.clone());
            playedCodecs.add(codec);
        }

        @Override public byte[] takeVoice(CallLink.VoiceCodec codec) {
            return voice;
        }

        @Override public void stateChanged(CallLink.State state) {}

        @Override public void setBandwidth(int bandwidthHz) {
            currentBw = bandwidthHz;
        }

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
    public void runsPacketTestWithoutPlayingAudioAndStopsAutomatically() throws Exception {
        Peer first = new Peer(false);
        Peer second = new Peer(false);
        first.link.togglePacketTest(100);
        second.link.togglePacketTest(100);
        exchange(first, second, 100, 36_000);
        assertEquals(CallLink.State.IDLE, first.link.state());
        assertEquals(CallLink.State.IDLE, second.link.state());
        assertTrue(first.link.packetTest().received > 20);
        assertTrue(second.link.packetTest().received > 20);
        assertEquals(0, first.link.packetTest().missing());
        assertEquals(0, second.link.packetTest().duplicates);
        assertTrue(first.played.isEmpty());
        assertTrue(second.played.isEmpty());
    }

    @Test
    public void sendsTestProbesEvenWhenTheOtherPhoneNeverJoins() throws Exception {
        Peer phone = new Peer(false);
        phone.link.togglePacketTest(100);
        for (long now = 100; now <= 31_000; now += 25) phone.link.tick(now);
        assertEquals(CallLink.State.IDLE, phone.link.state());
        assertTrue(phone.link.packetTest().sent > 20);
        assertEquals(0, phone.link.packetTest().received);
    }

    @Test
    public void packetTestSchedulesTrafficOnOnlyOneSideAfterDiscovery() throws Exception {
        Peer first = new Peer(false);
        Peer second = new Peer(false);
        first.link.togglePacketTest(100);
        second.link.togglePacketTest(100);
        long now = exchange(first, second, 100, 3500);
        assertEquals(CallLink.State.ACTIVE_MEDIUM, first.link.state());
        assertEquals(CallLink.State.ACTIVE_MEDIUM, second.link.state());
        first.outbox.clear();
        second.outbox.clear();

        first.link.tick(now + 1200);
        second.link.tick(now + 1200);
        assertEquals(1, first.outbox.size() + second.outbox.size());
        Peer sender = first.outbox.isEmpty() ? second : first;
        Peer responder = sender == first ? second : first;
        sender.deliverTo(responder, now + 1350);
        assertEquals(1, responder.outbox.size());
        assertEquals(13, responder.outbox.peekFirst()[6]);
    }

    @Test
    public void openPeersConnectAndMixedModesStayWaiting() throws Exception {
        Peer open = new Peer(false);
        Peer encrypted = new Peer(true);
        open.link.toggle(0);
        encrypted.link.toggle(0);
        long now = exchange(open, encrypted, 0, 6500);
        assertEquals(CallLink.State.WAITING, open.link.state());
        assertEquals(CallLink.State.WAITING, encrypted.link.state());
        Peer otherOpen = new Peer(false);
        otherOpen.link.toggle(now);
        exchange(open, otherOpen, now, 6500);
        assertEquals(CallLink.State.ACTIVE, open.link.state());
        assertEquals(CallLink.State.ACTIVE, otherOpen.link.state());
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
        second.link.tick(now + CallLink.ACTIVE_TIMEOUT_MS);
        assertEquals(CallLink.State.WAITING, second.link.state());
    }

    @Test
    public void waitsForAnInFlightReplyBeforeSendingTheNextPoll() throws Exception {
        Peer phone = new Peer();
        phone.link.toggle(0);
        phone.link.tick(350);
        long token = ByteBuffer.wrap(phone.outbox.removeFirst()).getLong(12);
        phone.link.receive(reply(token, 1, 2, new byte[0]), 500);
        phone.outbox.removeFirst();
        long nextSlot = 500 + CallLink.SLOT_MS;
        phone.link.tick(nextSlot);
        assertTrue(phone.outbox.isEmpty());
        phone.link.receive(reply(token, 1, 5, new byte[]{1, 2, 3, 4}), nextSlot + 50);
        phone.link.tick(nextSlot + 50);
        assertEquals(1, phone.played.size());
        assertEquals(4, phone.outbox.removeFirst()[6]);
    }

    @Test
    public void keepsFullQualityAtNormalLoRaRoundTrip() throws Exception {
        Peer phone = new Peer();
        phone.link.toggle(0);
        phone.link.tick(350);
        long token = ByteBuffer.wrap(phone.outbox.removeFirst()).getLong(12);
        phone.link.receive(reply(token, 1, 2, new byte[0]), 500);

        for (int id = 1; id <= 10; id++) {
            long pollAt = 500 + (id - 1) * CallLink.SLOT_MS;
            assertEquals(4, phone.outbox.removeFirst()[6]);
            phone.link.receive(reply(token, id, 5, new byte[0]), pollAt + 600);
            phone.link.tick(pollAt + CallLink.SLOT_MS);
        }

        assertEquals(CallLink.State.ACTIVE, phone.link.state());
    }

    @Test
    public void acceptsLateVoiceOnceAndIgnoresStaleReplies() throws Exception {
        Peer phone = new Peer();
        phone.link.toggle(0);
        phone.link.tick(350);
        long token = ByteBuffer.wrap(phone.outbox.removeFirst()).getLong(12);
        phone.link.receive(reply(token, 0, 2, new byte[0]), 500); // ACCEPT
        long retryAt = 500 + CallLink.TIMELY_REPLY_MS;
        phone.link.tick(retryAt);
        byte[] voice = {1, 2, 3, 4};
        phone.link.receive(reply(token, 1, 5, voice), retryAt + 10);
        phone.link.receive(reply(token, 1, 5, voice), retryAt + 20);
        phone.link.receive(reply(token, 3, 5, voice), retryAt + 30);
        assertEquals(1, phone.played.size());
        assertArrayEquals(voice, phone.played.get(0));
    }

    @Test
    public void lowersThrough700cAnd450ThenSendsAShortRecoveryPollWhenRepliesStop() throws Exception {
        Peer phone = new Peer();
        phone.voice = new byte[]{1, 2, 3, 4};
        phone.link.toggle(0);
        phone.link.tick(350);
        long token = ByteBuffer.wrap(phone.outbox.removeFirst()).getLong(12);
        phone.link.receive(reply(token, 3, 2, new byte[0]), 500);
        assertEquals(CallLink.State.ACTIVE, phone.link.state());
        for (int id = 1; id <= 8; id++) {
            byte[] poll = phone.outbox.removeFirst();
            int expectedType = id <= 2 ? 4 : (id <= 4 ? 10 : 8);
            assertEquals(expectedType, poll[6]);
            assertEquals(15, poll.length);
            phone.link.tick(500 + id * (long) CallLink.TIMELY_REPLY_MS);
        }
        byte[] recovery = phone.outbox.removeFirst();
        assertEquals(8, recovery[6]);
        assertEquals(11, recovery.length);
        assertEquals(CallLink.State.ACTIVE_LOW, phone.link.state());
    }

    @Test
    public void lowersQualityAfterMissedTurnsAndRecoversAfterStableTurns() throws Exception {
        Peer phone = new Peer();
        phone.voice = new byte[]{1, 2, 3, 4};
        phone.link.toggle(0);
        phone.link.tick(350);
        long token = ByteBuffer.wrap(phone.outbox.removeFirst()).getLong(12);
        phone.link.receive(reply(token, 1, 2, new byte[0]), 500);
        phone.link.metrics(500);

        // Drop to the 450 bit/s fallback before the link times out.
        for (int id = 1; id <= 2; id++) {
            assertEquals(4, phone.outbox.removeFirst()[6]);
            phone.link.tick(500 + id * (long) CallLink.TIMELY_REPLY_MS);
        }
        assertEquals(CallLink.State.ACTIVE_LOW, phone.link.state());

        // Restore normal quality after a sustained run of timely replies.
        long pollAt = 500 + 2 * (long) CallLink.TIMELY_REPLY_MS;
        for (int id = 3; id < 3 + CallLink.UPGRADE_TURNS; id++) {
            assertEquals(8, phone.outbox.removeFirst()[6]);
            phone.link.receive(reply(token, id, 9, new byte[]{1, 2, 3}), pollAt + 350);
            phone.link.tick(pollAt + CallLink.SLOT_MS);
            pollAt += CallLink.SLOT_MS;
        }
        assertEquals(4, phone.outbox.removeFirst()[6]);
        assertEquals(CallLink.State.ACTIVE, phone.link.state());
        CallLink.Metrics metrics = phone.link.metrics(15_000);
        assertEquals(350, metrics.roundTripMs);
        assertTrue(metrics.missedPercent >= 0);
        assertTrue(metrics.receiveBps > 0);
        assertTrue(metrics.sendBps > metrics.receiveBps);
    }

    @Test
    public void pttPeersExchange3200ByTurnsAndRejectDuplexMismatch() throws Exception {
        Peer pttA = new Peer(true, true, true);
        Peer duplex = new Peer(true, false, true);
        pttA.link.toggle(0);
        duplex.link.toggle(0);
        long now = exchange(pttA, duplex, 0, 5000);
        assertEquals(CallLink.State.WAITING, pttA.link.state());
        assertEquals(CallLink.State.WAITING, duplex.link.state());

        Peer pttB = new Peer(true, true, true);
        pttB.link.toggle(now);
        now = exchange(pttA, pttB, now, 6000);
        assertEquals(CallLink.State.PTT_READY, pttA.link.state());
        assertEquals(CallLink.State.PTT_READY, pttB.link.state());

        pttA.voice = new byte[144];
        pttA.voice[0] = 77;
        pttA.link.setPttTalking(true, now);
        assertEquals(CallLink.State.PTT_TALKING, pttA.link.state());
        now = exchange(pttA, pttB, now, 800);
        assertEquals(CallLink.State.PTT_RECEIVING, pttB.link.state());
        assertTrue(!pttB.played.isEmpty());
        assertEquals(77, pttB.played.get(0)[0]);

        pttA.link.setPttTalking(false, now);
        now = exchange(pttA, pttB, now, 300);
        assertEquals(CallLink.State.PTT_READY, pttA.link.state());
        assertEquals(CallLink.State.PTT_READY, pttB.link.state());

        pttB.voice = new byte[]{55, 66};
        pttB.link.setPttTalking(true, now);
        now = exchange(pttA, pttB, now, 600);
        assertEquals(CallLink.State.PTT_RECEIVING, pttA.link.state());
        assertEquals(55, pttA.played.get(0)[0]);
        pttB.link.setPttTalking(false, now);
        exchange(pttA, pttB, now, 300);
        assertEquals(CallLink.State.PTT_READY, pttA.link.state());
    }

    @Test
    public void autoBwUpgradesTo250OpusOnStrongSignalAndDowngradesOnWeakSignal() throws Exception {
        Peer a = new Peer(true, true, true, CallLink.BwMode.AUTO);
        Peer b = new Peer(true, true, true, CallLink.BwMode.AUTO);
        a.link.toggle(0);
        b.link.toggle(0);
        long now = exchange(a, b, 0, 5000);
        assertEquals(CallLink.State.PTT_READY, a.link.state());
        assertEquals(125000, a.link.bandwidthHz());
        assertEquals(125000, b.link.bandwidthHz());

        a.link.noteSignal(-72, 90);
        b.link.noteSignal(-75, 85);
        now = exchange(a, b, now, 1000);
        assertEquals(250000, a.link.bandwidthHz());
        assertEquals(250000, b.link.bandwidthHz());
        assertEquals(250000, a.currentBw);
        assertEquals(250000, b.currentBw);
        assertEquals(CallLink.VoiceCodec.OPUS, a.link.activeCodec());

        a.voice = new byte[]{35, 1, 2, 3};
        a.link.setPttTalking(true, now);
        now = exchange(a, b, now, 400);
        assertEquals(CallLink.VoiceCodec.OPUS, b.playedCodecs.get(0));
        a.link.setPttTalking(false, now);
        now = exchange(a, b, now, 400);

        a.link.noteSignal(-116, -500);
        now = exchange(a, b, now, 1000);
        assertEquals(125000, a.link.bandwidthHz());
        assertEquals(125000, b.link.bandwidthHz());
        assertEquals(CallLink.VoiceCodec.HIGH, a.link.activeCodec());
    }

    @Test
    public void autoBwStepsUpTo500OpusHqAndStepsDownThrough250To125() throws Exception {
        Peer a = new Peer(true, true, true, CallLink.BwMode.AUTO);
        Peer b = new Peer(true, true, true, CallLink.BwMode.AUTO);
        a.link.toggle(0);
        b.link.toggle(0);
        long now = exchange(a, b, 0, 5000);
        assertEquals(125000, a.link.bandwidthHz());

        a.link.noteSignal(-70, 90);
        b.link.noteSignal(-70, 90);
        now = exchange(a, b, now, 2200);
        assertEquals(250000, a.link.bandwidthHz());
        assertEquals(250000, b.link.bandwidthHz());

        a.link.noteSignal(-70, 800);
        b.link.noteSignal(-70, 800);
        now = exchange(a, b, now, 600);
        assertEquals(500000, a.link.bandwidthHz());
        assertEquals(500000, b.link.bandwidthHz());
        assertEquals(500000, a.currentBw);
        assertEquals(CallLink.VoiceCodec.OPUS_HQ, a.link.activeCodec());

        a.voice = new byte[]{42, 1, 2, 3};
        a.link.setPttTalking(true, now);
        now = exchange(a, b, now, 250);
        assertEquals(CallLink.VoiceCodec.OPUS_HQ, b.playedCodecs.get(0));
        a.link.setPttTalking(false, now);
        now = exchange(a, b, now, 300);

        a.link.noteSignal(-102, -250);
        now = exchange(a, b, now, 600);
        assertEquals(250000, a.link.bandwidthHz());
        assertEquals(250000, b.link.bandwidthHz());
        assertEquals(CallLink.VoiceCodec.OPUS, a.link.activeCodec());

        now = exchange(a, b, now, 1000);
        a.link.noteSignal(-116, -500);
        now = exchange(a, b, now, 600);
        assertEquals(125000, a.link.bandwidthHz());
        assertEquals(125000, b.link.bandwidthHz());
        assertEquals(CallLink.VoiceCodec.HIGH, a.link.activeCodec());
    }

    @Test
    public void fixed500RejectsFixed250Peers() throws Exception {
        Peer p500 = new Peer(true, true, true, CallLink.BwMode.FIXED_500);
        Peer p250 = new Peer(true, true, true, CallLink.BwMode.FIXED_250);
        p500.link.toggle(0);
        p250.link.toggle(0);
        exchange(p500, p250, 0, 5000);
        assertEquals(CallLink.State.WAITING, p500.link.state());
        assertEquals(CallLink.State.WAITING, p250.link.state());
    }

    @Test
    public void autoBwResponderRevertsTo125AfterConfirmTimeoutWhenAckLost() throws Exception {
        Peer a = new Peer(true, true, true, CallLink.BwMode.AUTO);
        Peer b = new Peer(true, true, true, CallLink.BwMode.AUTO);
        a.link.toggle(0);
        b.link.toggle(0);
        long now = exchange(a, b, 0, 5000);
        assertEquals(CallLink.State.PTT_READY, a.link.state());

        a.link.noteSignal(-70, 90);
        b.link.noteSignal(-70, 90);
        a.link.tick(now);
        // Deliver BW_REQ from caller (or whichever is caller)
        Peer caller = !a.outbox.isEmpty() ? a : b;
        Peer responder = caller == a ? b : a;
        if (caller.outbox.isEmpty()) {
            caller.link.noteSignal(-70, 90);
            caller.link.tick(now + 25);
        }
        caller.deliverTo(responder, now + 50);
        assertEquals(250000, responder.link.bandwidthHz());
        assertEquals(125000, caller.link.bandwidthHz());
        // Drop BW_ACK in responder.outbox instead of delivering
        responder.outbox.clear();

        responder.link.tick(now + 50 + CallLink.BW_CONFIRM_MS);
        assertEquals(125000, responder.link.bandwidthHz());
    }

    @Test
    public void fixed250RejectsFixed125Peers() throws Exception {
        Peer p250 = new Peer(true, true, true, CallLink.BwMode.FIXED_250);
        Peer p125 = new Peer(true, true, true, CallLink.BwMode.FIXED_125);
        p250.link.toggle(0);
        p125.link.toggle(0);
        exchange(p250, p125, 0, 5000);
        assertEquals(CallLink.State.WAITING, p250.link.state());
        assertEquals(CallLink.State.WAITING, p125.link.state());
    }

    @Test
    public void compactEncryptedStreamPeersExchangeVoice() throws Exception {
        byte[] key = new byte[32];
        java.util.Arrays.fill(key, (byte) 0x5a);
        EncryptedCallPackets txA = new EncryptedCallPackets(key);
        EncryptedCallPackets rxA = new EncryptedCallPackets(key);
        EncryptedCallPackets txB = new EncryptedCallPackets(key);
        EncryptedCallPackets rxB = new EncryptedCallPackets(key);
        Peer a = new Peer(true, true, true, CallLink.BwMode.AUTO);
        Peer b = new Peer(true, true, true, CallLink.BwMode.AUTO);
        a.voice = new byte[]{12, 34, 56};
        a.link.toggle(0);
        b.link.toggle(0);
        long now = 0;
        for (; now < 5000; now += 25) {
            a.link.tick(now);
            b.link.tick(now);
            while (!a.outbox.isEmpty()) {
                byte[] wire = txA.seal(a.outbox.removeFirst());
                byte[] plain = rxB.open(wire);
                if (plain != null) b.link.receive(plain, now);
            }
            while (!b.outbox.isEmpty()) {
                byte[] wire = txB.seal(b.outbox.removeFirst());
                byte[] plain = rxA.open(wire);
                if (plain != null) a.link.receive(plain, now);
            }
        }
        assertEquals(CallLink.State.PTT_READY, a.link.state());
        assertEquals(CallLink.State.PTT_READY, b.link.state());
        a.link.setPttTalking(true, now);
        for (long end = now + 500; now < end; now += 25) {
            a.link.tick(now);
            b.link.tick(now);
            while (!a.outbox.isEmpty()) b.link.receive(rxB.open(txA.seal(a.outbox.removeFirst())), now);
            while (!b.outbox.isEmpty()) a.link.receive(rxA.open(txB.seal(b.outbox.removeFirst())), now);
        }
        assertEquals(CallLink.State.PTT_RECEIVING, b.link.state());
        assertArrayEquals(a.voice, b.played.get(0));
    }

    private static byte[] reply(long token, int id, int type, byte[] payload) {
        byte[] body = type == 2 && payload.length == 0
                ? ByteBuffer.allocate(9).put((byte) 7).putLong(token).array()
                : payload;
        int tag24 = CallLink.sessionTag24(token);
        return ByteBuffer.allocate(CallLink.HEADER + body.length)
                .put((byte) (tag24 >>> 16)).put((byte) (tag24 >>> 8)).put((byte) tag24)
                .put((byte) 0).put((byte) (id >>> 8)).put((byte) id)
                .put((byte) type).putInt(id).put(body).array();
    }
}
