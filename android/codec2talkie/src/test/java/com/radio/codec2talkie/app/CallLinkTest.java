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
        final ArrayDeque<Integer> outboxBw = new ArrayDeque<>();
        final List<byte[]> played = new ArrayList<>();
        final List<CallLink.VoiceCodec> playedCodecs = new ArrayList<>();
        byte[] voice = new byte[0];
        byte[] peerPing;
        int rssi;
        int snr;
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
            outboxBw.add(currentBw);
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
            while (!outbox.isEmpty()) {
                byte[] pkt = outbox.removeFirst();
                int txBw = outboxBw.isEmpty() ? currentBw : outboxBw.removeFirst();
                if (txBw != peer.currentBw) continue;
                if (pkt[6] == 16) peer.peerPing = pkt.clone();
                peer.link.receive(pkt, now, false, new RadioQuality.Signal(peer.rssi, peer.snr, now));
            }
        }

        void ping(int rssi, int snr, long now) throws IOException {
            peerPing[5]++;
            link.receive(peerPing, now, false, new RadioQuality.Signal(rssi, snr, now));
        }

        void steadySignal(int rssi, int snr, long now) throws IOException {
            for (int i = 0; i < 5; i++) ping(rssi, snr, now);
        }

        void dropOutgoing() {
            outbox.clear();
            outboxBw.clear();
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
    public void pttPeersJoinReadyImmediatelyExchangeVoiceAndRejectDuplexMismatch() throws Exception {
        Peer pttA = new Peer(true, true, true);
        Peer duplex = new Peer(true, false, true);
        pttA.link.toggle(0);
        duplex.link.toggle(0);
        assertEquals(CallLink.State.PTT_READY, pttA.link.state());
        assertEquals(CallLink.State.WAITING, duplex.link.state());

        long now = exchange(pttA, duplex, 0, 3500);
        assertEquals(CallLink.State.PTT_READY, pttA.link.state());
        assertEquals(CallLink.State.WAITING, duplex.link.state());

        Peer pttB = new Peer(true, true, true);
        pttB.link.toggle(now);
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
        assertEquals(CallLink.State.WAITING, duplex.link.state());
        assertTrue(duplex.played.isEmpty());
    }

    @Test
    public void openPttRequiresAVersionedBeaconFromTheVoiceSender() throws Exception {
        Peer listener = new Peer(false, true, true);
        listener.link.toggle(0);
        byte[] voice = reply(42, 1, 14, new byte[8]);
        listener.link.receive(voice, 10);
        listener.link.receive(reply(42, 0x87000004, 16, new byte[0]), 20);
        listener.link.receive(voice, 30);
        listener.link.receive(reply(42, 0x08000004, 16, new byte[0]), 40);
        listener.link.receive(voice, 50);
        listener.link.receive(reply(43, 0x88000004, 16, new byte[0]), 60);
        listener.link.receive(voice, 70);
        assertTrue(listener.played.isEmpty());
        assertEquals(CallLink.State.PTT_READY, listener.link.state());

        Peer talker = new Peer(false, true, true);
        talker.link.toggle(80);
        talker.voice = new byte[8];
        talker.link.setPttTalking(true, 80);
        talker.link.tick(270);
        talker.deliverTo(listener, 280);
        assertEquals(CallLink.State.PTT_RECEIVING, listener.link.state());
        assertArrayEquals(talker.voice, listener.played.get(0));
    }

    @Test
    public void openPttRecoversWhenFirstBeaconIsLost() throws Exception {
        Peer talker = new Peer(false, true, true);
        Peer listener = new Peer(false, true, true);
        talker.link.toggle(0);
        talker.voice = new byte[8];
        talker.link.setPttTalking(true, 50);
        talker.dropOutgoing();
        listener.link.toggle(100);
        long now = exchange(talker, listener, 100, 1000);
        assertTrue(listener.played.isEmpty());
        exchange(talker, listener, now, 3000);
        assertEquals(CallLink.State.PTT_RECEIVING, listener.link.state());
        assertArrayEquals(talker.voice, listener.played.get(0));
    }

    @Test
    public void unrelatedBandwidthCommandsCannotInterruptAnAutoScan() throws Exception {
        Peer listener = new Peer(true, true, true, CallLink.BwMode.AUTO);
        listener.link.toggle(0);
        listener.link.receive(reply(42, CallLink.BW_125, 22, new byte[0]), 10);
        listener.link.receive(reply(42, CallLink.BW_250, 21, new byte[0]), 20);
        listener.link.tick(125);
        assertEquals(CallLink.BW_500, listener.currentBw);
        assertEquals(1, listener.outbox.size());
        assertEquals(16, listener.outbox.getFirst()[6]);
        listener.link.tick(450);
        assertEquals(CallLink.BW_250, listener.currentBw);
    }

    @Test
    public void repeatedEndDoesNotRestartQueuedReply() throws Exception {
        Peer peer = new Peer(true, true, true);
        peer.link.toggle(0);
        peer.link.receive(reply(42, 1, 14, new byte[8]), 100);
        peer.link.setPttTalking(true, 150);
        peer.link.receive(reply(42, 2, 15, new byte[0]), 200);
        assertEquals(CallLink.State.PTT_TALKING, peer.link.state());
        peer.link.receive(reply(42, 2, 15, new byte[0]), 320);
        peer.link.tick(380);
        assertEquals(1, peer.outbox.size());
        assertEquals(14, peer.outbox.getFirst()[6]);
    }

    @Test
    public void pttStaysReadyDuringExtendedSilenceAndAcceptsRestartedPeer() throws Exception {
        Peer a = new Peer(true, true, true);
        Peer b = new Peer(true, true, true);
        a.link.toggle(0);
        b.link.toggle(0);
        b.voice = new byte[]{12, 34};
        b.link.setPttTalking(true, 50);
        long now = exchange(a, b, 50, 700);
        b.link.setPttTalking(false, now);
        now = exchange(a, b, now, 300);
        assertTrue(!a.played.isEmpty());

        // Long silence well past ACTIVE_TIMEOUT_MS never tears down the PTT channel.
        b.link.toggle(now);
        assertEquals(CallLink.State.IDLE, b.link.state());
        for (int t = 0; t < CallLink.ACTIVE_TIMEOUT_MS * 3; t += 250) {
            now += 250;
            a.link.tick(now);
        }
        assertEquals(CallLink.State.PTT_READY, a.link.state());

        // A restarted peer rejoins at sequence 1 and resumes talking immediately.
        Peer restartedB = new Peer(true, true, true);
        restartedB.link.toggle(now);
        restartedB.voice = new byte[]{88, 99};
        restartedB.link.setPttTalking(true, now);
        now = exchange(a, restartedB, now, 700);
        assertEquals(CallLink.State.PTT_RECEIVING, a.link.state());
        assertEquals(88, a.played.get(a.played.size() - 1)[0]);
    }

    @Test
    public void autoBwRequiresThreeCompatibleSamplesAndResetsOnBandChange() throws Exception {
        Peer a = new Peer(true, true, true, CallLink.BwMode.AUTO);
        Peer b = new Peer(true, true, true, CallLink.BwMode.AUTO);
        a.link.toggle(0);
        b.link.toggle(0);
        long now = exchange(a, b, 0, 1200);
        for (Peer peer : new Peer[]{a, b}) {
            byte[] incompatible = peer.peerPing.clone();
            incompatible[7] ^= 1;
            for (int i = 0; i < 4; i++) {
                peer.link.receive(incompatible, now, false, new RadioQuality.Signal(-70, 800, now));
            }
            peer.ping(-70, 800, now);
            peer.ping(-70, 800, now);
        }
        now = exchange(a, b, now, 500);
        assertEquals(CallLink.BW_125, a.currentBw);
        a.ping(-70, 800, now);
        b.ping(-70, 800, now);
        now = exchange(a, b, now, 3000);
        assertEquals(CallLink.BW_250, a.currentBw);
        a.ping(-125, -900, now);
        b.ping(-125, -900, now);
        exchange(a, b, now, 500);
        assertEquals(CallLink.BW_250, b.currentBw);
    }

    @Test
    public void autoBwUsesRealPeriodicBeaconsWhenIdle() throws Exception {
        Peer a = new Peer(true, true, true, CallLink.BwMode.AUTO);
        Peer b = new Peer(true, true, true, CallLink.BwMode.AUTO);
        a.rssi = b.rssi = -72;
        a.snr = b.snr = 750;
        a.link.toggle(0);
        b.link.toggle(0);
        long now = exchange(a, b, 0, 5000);
        assertEquals(CallLink.BW_125, a.currentBw);
        now = exchange(a, b, now, 3500);
        assertEquals(CallLink.BW_250, a.currentBw);
        exchange(a, b, now, 10_000);
        assertEquals(CallLink.BW_500, a.currentBw);
        assertEquals(CallLink.BW_500, b.currentBw);
    }

    @Test
    public void autoBwDoesNotUpgradeAnAsymmetricLink() throws Exception {
        Peer a = new Peer(true, true, true, CallLink.BwMode.AUTO);
        Peer b = new Peer(true, true, true, CallLink.BwMode.AUTO);
        a.rssi = -70;
        a.snr = 700;
        b.rssi = -116;
        b.snr = -500;
        a.link.toggle(0);
        b.link.toggle(0);
        long now = exchange(a, b, 0, 16_000);
        assertEquals(CallLink.BW_125, a.currentBw);
        assertEquals(CallLink.BW_125, b.currentBw);
        b.rssi = a.rssi;
        b.snr = a.snr;
        exchange(a, b, now, 25_000);
        assertEquals(CallLink.BW_500, a.currentBw);
        assertEquals(CallLink.BW_500, b.currentBw);
    }

    @Test
    public void duplexAutoBwUsesValidatedPollsAndReplies() throws Exception {
        Peer a = new Peer(true, false, true, CallLink.BwMode.AUTO);
        Peer b = new Peer(true, false, true, CallLink.BwMode.AUTO);
        a.rssi = b.rssi = -72;
        a.snr = b.snr = 750;
        a.link.toggle(0);
        b.link.toggle(0);
        long now = exchange(a, b, 0, 12_000);
        assertEquals(CallLink.BW_500, a.currentBw);
        assertEquals(CallLink.BW_500, b.currentBw);
        a.rssi = -119;
        exchange(a, b, now, 9000);
        assertEquals(CallLink.BW_125, a.currentBw);
        assertEquals(CallLink.BW_125, b.currentBw);
        assertEquals(CallLink.State.ACTIVE, a.link.state());
    }

    @Test
    public void voiceOnCurrentBandCancelsAnUnansweredDowngrade() throws Exception {
        Peer a = new Peer(true, true, true, CallLink.BwMode.AUTO);
        Peer b = new Peer(true, true, true, CallLink.BwMode.AUTO);
        a.link.toggle(0);
        b.link.toggle(0);
        long now = exchange(a, b, 0, 1200);
        a.steadySignal(-75, 100, now);
        b.steadySignal(-75, 100, now);
        now = exchange(a, b, now, 2300);
        a.steadySignal(-119, -500, now);
        a.link.tick(now);
        a.dropOutgoing();
        b.voice = new byte[]{1, 42};
        b.link.setPttTalking(true, now);
        now = exchange(a, b, now, 2500);
        assertEquals(CallLink.State.PTT_RECEIVING, a.link.state());
        assertEquals(CallLink.BW_250, a.currentBw);
        b.link.setPttTalking(false, now);
        exchange(a, b, now, 2000);
        assertEquals(CallLink.BW_125, a.currentBw);
        assertEquals(CallLink.BW_125, b.currentBw);
    }

    @Test
    public void lostPttPacketsLowerBandwidthOnlyAfterTheBurst() throws Exception {
        Peer a = new Peer(true, true, true, CallLink.BwMode.AUTO);
        Peer b = new Peer(true, true, true, CallLink.BwMode.AUTO);
        a.link.toggle(0);
        b.link.toggle(0);
        long now = exchange(a, b, 0, 1200);
        a.steadySignal(-75, 100, now);
        b.steadySignal(-75, 100, now);
        now = exchange(a, b, now, 2300);
        a.voice = new byte[]{1, 42};
        a.link.setPttTalking(true, now);
        for (int i = 1; i <= 7; i++) {
            now += CallLink.PTT_OPUS_SLOT_MS;
            a.link.tick(now);
            if (i == 2 || i == 5) a.dropOutgoing();
            a.deliverTo(b, now);
            b.link.tick(now);
            b.deliverTo(a, now);
            assertEquals(CallLink.BW_250, b.currentBw);
        }
        assertEquals(CallLink.State.PTT_RECEIVING, b.link.state());
        a.link.setPttTalking(false, now);
        exchange(a, b, now, 1500);
        assertEquals(CallLink.BW_125, a.currentBw);
        assertEquals(CallLink.BW_125, b.currentBw);
    }

    @Test
    public void autoBwUpgradesTo250OpusOnStrongSignalAndDowngradesOnWeakSignal() throws Exception {
        Peer a = new Peer(true, true, true, CallLink.BwMode.AUTO);
        Peer b = new Peer(true, true, true, CallLink.BwMode.AUTO);
        a.link.toggle(0);
        b.link.toggle(0);
        long now = exchange(a, b, 0, 1200);
        assertEquals(CallLink.State.PTT_READY, a.link.state());
        assertEquals(125000, a.link.bandwidthHz());
        assertEquals(125000, b.link.bandwidthHz());

        a.steadySignal(-72, 90, now);
        b.steadySignal(-75, 85, now);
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

        a.steadySignal(-116, -500, now);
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
        long now = exchange(a, b, 0, 1200);
        assertEquals(125000, a.link.bandwidthHz());

        a.steadySignal(-70, 90, now);
        b.steadySignal(-70, 90, now);
        now = exchange(a, b, now, 2500);
        assertEquals(250000, a.link.bandwidthHz());
        assertEquals(250000, b.link.bandwidthHz());

        a.steadySignal(-70, 800, now);
        b.steadySignal(-70, 800, now);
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

        a.steadySignal(-102, -250, now);
        now = exchange(a, b, now, 600);
        assertEquals(250000, a.link.bandwidthHz());
        assertEquals(250000, b.link.bandwidthHz());
        assertEquals(CallLink.VoiceCodec.OPUS, a.link.activeCodec());

        now = exchange(a, b, now, 1000);
        a.steadySignal(-116, -500, now);
        now = exchange(a, b, now, 600);
        assertEquals(125000, a.link.bandwidthHz());
        assertEquals(125000, b.link.bandwidthHz());
        assertEquals(CallLink.VoiceCodec.HIGH, a.link.activeCodec());
    }

    @Test
    public void autoBwRevertsTo125AfterExtendedIdleSilenceWhileStayingReady() throws Exception {
        Peer a = new Peer(true, true, true, CallLink.BwMode.AUTO);
        Peer b = new Peer(true, true, true, CallLink.BwMode.AUTO);
        a.link.toggle(0);
        b.link.toggle(0);
        long now = exchange(a, b, 0, 1200);
        a.steadySignal(-70, 90, now);
        b.steadySignal(-70, 90, now);
        now = exchange(a, b, now, 1000);
        assertEquals(250000, a.link.bandwidthHz());

        // Peer disappears without sending END; after AUTO_IDLE_REVERT_MS, listener returns to 125 kHz
        // ready to hear new/restarted peers while remaining in PTT_READY.
        b.link.toggle(now);
        a.link.tick(now + CallLink.AUTO_IDLE_REVERT_MS + 100);
        assertEquals(125000, a.link.bandwidthHz());
        assertEquals(125000, a.currentBw);
        assertEquals(CallLink.State.PTT_READY, a.link.state());
    }

    @Test
    public void longPttSpeechDoesNotDropTalkerBackTo125LeavingPeerOn500() throws Exception {
        Peer a = new Peer(true, true, true, CallLink.BwMode.AUTO);
        Peer b = new Peer(true, true, true, CallLink.BwMode.AUTO);
        a.link.toggle(0);
        b.link.toggle(0);
        long now = exchange(a, b, 0, 1200);
        a.steadySignal(-70, 90, now);
        b.steadySignal(-70, 90, now);
        now = exchange(a, b, now, 2500);
        a.steadySignal(-70, 800, now);
        b.steadySignal(-70, 800, now);
        now = exchange(a, b, now, 600);
        assertEquals(500000, a.link.bandwidthHz());
        assertEquals(500000, b.link.bandwidthHz());

        a.voice = new byte[]{42, 1, 2, 3};
        a.link.setPttTalking(true, now);
        now = exchange(a, b, now, CallLink.AUTO_IDLE_REVERT_MS + 5000);
        a.link.setPttTalking(false, now);
        now = exchange(a, b, now, 500);

        assertEquals(500000, a.link.bandwidthHz());
        assertEquals(500000, b.link.bandwidthHz());
    }

    @Test
    public void talkingImmediatelyAfterAnUpgradeDoesNotRevertMidPhrase() throws Exception {
        Peer a = new Peer(true, true, true, CallLink.BwMode.AUTO);
        Peer b = new Peer(true, true, true, CallLink.BwMode.AUTO);
        a.link.toggle(0);
        b.link.toggle(0);
        long now = exchange(a, b, 0, 1200);
        a.steadySignal(-70, 90, now);
        b.steadySignal(-70, 90, now);
        a.link.tick(now);
        b.link.tick(now);
        Peer initiator = !a.outbox.isEmpty() ? a : b;
        Peer responder = initiator == a ? b : a;
        initiator.deliverTo(responder, now + 25);
        responder.deliverTo(initiator, now + 50);
        responder.voice = new byte[]{2, 1, 2};
        responder.link.setPttTalking(true, now + 75);
        initiator.link.tick(now + 300);
        initiator.dropOutgoing(); // lose the first confirmation while the other radio starts TX
        now = exchange(a, b, now + 325, CallLink.BW_CONFIRM_MS + 2000);
        assertEquals(CallLink.State.PTT_RECEIVING, initiator.link.state());
        assertEquals(CallLink.BW_250, responder.currentBw);
        responder.link.setPttTalking(false, now);
        exchange(a, b, now, CallLink.BW_CONFIRM_MS + 500);
        assertEquals(CallLink.BW_250, initiator.currentBw);
        assertEquals(CallLink.BW_250, responder.currentBw);
    }

    @Test
    public void peerOn500StepsDownTo250IfSilentAndReunitesWithPeerOn250() throws Exception {
        Peer a = new Peer(true, true, true, CallLink.BwMode.AUTO);
        Peer b = new Peer(true, true, true, CallLink.BwMode.AUTO);
        a.link.toggle(0);
        b.link.toggle(0);
        long now = exchange(a, b, 0, 1200);
        a.steadySignal(-70, 90, now);
        b.steadySignal(-70, 90, now);
        now = exchange(a, b, now, 2500);
        a.steadySignal(-70, 800, now);
        b.steadySignal(-70, 800, now);
        now = exchange(a, b, now, 600);
        assertEquals(500000, a.link.bandwidthHz());
        assertEquals(500000, b.link.bandwidthHz());

        // Peer a downgrades to 250 without b hearing BW_REQ; b rescans after BW_IDLE_RESCAN_MS and reunites on 250.
        a.steadySignal(-102, -250, now);
        for (long end = now + 1600; now < end; now += 25) {
            a.link.tick(now);
            b.link.tick(now);
            a.dropOutgoing();
            b.deliverTo(a, now);
        }
        assertEquals(CallLink.BW_250, a.currentBw);
        assertEquals(CallLink.BW_500, b.currentBw);
        now = exchange(a, b, now, CallLink.BW_IDLE_RESCAN_MS + 1000);
        assertEquals(250000, a.link.bandwidthHz());
        assertEquals(250000, b.link.bandwidthHz());
    }

    @Test
    public void lonelyPeerOn125FindsPeerTalkingOn500() throws Exception {
        Peer a = new Peer(true, true, true, CallLink.BwMode.AUTO);
        Peer b = new Peer(true, true, true, CallLink.BwMode.AUTO);
        a.link.toggle(0);
        b.link.toggle(0);
        long now = exchange(a, b, 0, 1200);
        a.steadySignal(-70, 90, now);
        b.steadySignal(-70, 90, now);
        now = exchange(a, b, now, 2500);
        a.steadySignal(-70, 800, now);
        b.steadySignal(-70, 800, now);
        now = exchange(a, b, now, 600);
        assertEquals(500000, b.link.bandwidthHz());

        // Simulate a restarting alone on 125 while b keeps talking on 500;
        // once a's periodic rescan runs, a catches b's voice on 500.
        a.link.toggle(now);
        now += 1500;
        a.link.toggle(now);
        now = exchange(a, a, now, 1000); // a finishes initial scan alone onto 125
        assertEquals(125000, a.link.bandwidthHz());

        b.voice = new byte[]{88, 9, 10};
        b.link.setPttTalking(true, now);
        now = exchange(a, b, now, CallLink.BW_IDLE_RESCAN_MS + 2000);
        assertEquals(500000, a.link.bandwidthHz());
        assertArrayEquals(b.voice, a.played.get(0));
    }

    @Test
    public void fixed500RejectsFixed250Peers() throws Exception {
        Peer p500 = new Peer(true, true, true, CallLink.BwMode.FIXED_500);
        Peer p250 = new Peer(true, true, true, CallLink.BwMode.FIXED_250);
        p500.link.toggle(0);
        p250.link.toggle(0);
        p500.voice = new byte[]{1, 2, 3};
        p500.link.setPttTalking(true, 100);
        exchange(p500, p250, 100, 1500);
        assertEquals(CallLink.State.PTT_READY, p250.link.state());
        assertEquals(500000, p500.link.bandwidthHz());
        assertEquals(250000, p250.link.bandwidthHz());
        assertTrue(p250.played.isEmpty());
    }

    @Test
    public void autoBwResponderRevertsTo125AfterConfirmTimeoutWhenAckLost() throws Exception {
        Peer a = new Peer(true, true, true, CallLink.BwMode.AUTO);
        Peer b = new Peer(true, true, true, CallLink.BwMode.AUTO);
        a.link.toggle(0);
        b.link.toggle(0);
        long now = exchange(a, b, 0, 1200);
        assertEquals(CallLink.State.PTT_READY, a.link.state());

        a.outbox.clear();
        a.outboxBw.clear();
        b.outbox.clear();
        b.outboxBw.clear();
        a.steadySignal(-70, 90, now);
        b.steadySignal(-70, 90, now);
        a.link.tick(now);
        b.link.tick(now);
        Peer initiator = !a.outbox.isEmpty() ? a : b;
        Peer responder = initiator == a ? b : a;
        initiator.deliverTo(responder, now + 50);
        assertEquals(250000, responder.link.bandwidthHz());
        assertEquals(125000, initiator.link.bandwidthHz());
        responder.outbox.clear();
        responder.outboxBw.clear();

        responder.link.tick(now + 50 + CallLink.BW_CONFIRM_MS);
        assertEquals(125000, responder.link.bandwidthHz());
    }

    @Test
    public void fixed250RejectsFixed125Peers() throws Exception {
        Peer p250 = new Peer(true, true, true, CallLink.BwMode.FIXED_250);
        Peer p125 = new Peer(true, true, true, CallLink.BwMode.FIXED_125);
        p250.link.toggle(0);
        p125.link.toggle(0);
        p250.voice = new byte[]{4, 5, 6};
        p250.link.setPttTalking(true, 100);
        exchange(p250, p125, 100, 1500);
        assertEquals(250000, p250.link.bandwidthHz());
        assertEquals(125000, p125.link.bandwidthHz());
        assertTrue(p125.played.isEmpty());
    }

    @Test
    public void reconnectingAutoPeerFindsIdlePeerOn250() throws Exception {
        Peer a = new Peer(true, true, true, CallLink.BwMode.AUTO);
        Peer b = new Peer(true, true, true, CallLink.BwMode.AUTO);
        a.link.toggle(0);
        b.link.toggle(0);
        long now = exchange(a, b, 0, 1200);
        a.steadySignal(-70, 90, now);
        b.steadySignal(-70, 90, now);
        now = exchange(a, b, now, 1000);
        assertEquals(250000, b.link.bandwidthHz());

        // Peer a leaves and later reconnects while b is still on 250 kHz.
        a.link.toggle(now);
        now += 200;
        a.link.toggle(now);
        now = exchange(a, b, now, 800);
        assertEquals(250000, a.link.bandwidthHz());
        assertEquals(250000, b.link.bandwidthHz());
        assertEquals(CallLink.VoiceCodec.OPUS, a.link.activeCodec());
    }

    @Test
    public void reconnectingAutoPeerFindsTalkingPeerOn500() throws Exception {
        Peer a = new Peer(true, true, true, CallLink.BwMode.AUTO);
        Peer b = new Peer(true, true, true, CallLink.BwMode.AUTO);
        a.link.toggle(0);
        b.link.toggle(0);
        long now = exchange(a, b, 0, 1200);
        a.steadySignal(-70, 90, now);
        b.steadySignal(-70, 90, now);
        now = exchange(a, b, now, 2500);
        a.steadySignal(-70, 800, now);
        b.steadySignal(-70, 800, now);
        now = exchange(a, b, now, 600);
        assertEquals(500000, b.link.bandwidthHz());

        // Peer a disconnects and reconnects while b is actively talking on 500 kHz.
        a.link.toggle(now);
        b.voice = new byte[]{77, 1, 2};
        b.link.setPttTalking(true, now);
        now += 150;
        a.link.toggle(now);
        now = exchange(a, b, now, 600);
        assertEquals(500000, a.link.bandwidthHz());
        assertEquals(500000, b.link.bandwidthHz());
        assertArrayEquals(b.voice, a.played.get(0));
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
        assertEquals(CallLink.State.PTT_READY, a.link.state());
        assertEquals(CallLink.State.PTT_READY, b.link.state());
        long now = 0;
        for (long settle = now + 1000; now < settle; now += 25) {
            a.link.tick(now);
            b.link.tick(now);
            while (!a.outbox.isEmpty()) b.link.receive(rxB.open(txA.seal(a.outbox.removeFirst())), now);
            while (!b.outbox.isEmpty()) a.link.receive(rxA.open(txB.seal(b.outbox.removeFirst())), now);
        }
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
                ? ByteBuffer.allocate(9).put((byte) 8).putLong(token).array()
                : payload;
        int tag24 = CallLink.sessionTag24(token);
        return ByteBuffer.allocate(CallLink.HEADER + body.length)
                .put((byte) (tag24 >>> 16)).put((byte) (tag24 >>> 8)).put((byte) tag24)
                .put((byte) 0).put((byte) (id >>> 8)).put((byte) id)
                .put((byte) type).putInt(id).put(body).array();
    }
}
