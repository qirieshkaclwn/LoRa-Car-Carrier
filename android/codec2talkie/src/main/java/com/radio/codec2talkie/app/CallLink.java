/* LoRa Car voice channel over BLE KISS, GPL-2.0. */
package com.radio.codec2talkie.app;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.security.SecureRandom;
import java.util.Arrays;

/** PTT sends independent bursts. In duplex the lower session token schedules the turns. */
public final class CallLink {
    public enum State {
        IDLE, WAITING, ACTIVE, ACTIVE_LOW, ACTIVE_MEDIUM, PTT_READY, PTT_TALKING, PTT_RECEIVING;

        public boolean isActive() {
            return this == ACTIVE || this == ACTIVE_LOW || this == ACTIVE_MEDIUM
                    || this == PTT_READY || this == PTT_TALKING || this == PTT_RECEIVING;
        }

        public boolean isPtt() {
            return this == PTT_READY || this == PTT_TALKING || this == PTT_RECEIVING;
        }
    }

    public enum VoiceCodec {
        OPUS_HQ(0, 0), OPUS(0, 0), HIGH(0, 0), NORMAL(4, 5), MEDIUM(10, 11), LOW(8, 9);

        final int poll;
        final int reply;

        VoiceCodec(int poll, int reply) {
            this.poll = poll;
            this.reply = reply;
        }
    }

    enum BwMode {
        FIXED_125(BW_125),
        FIXED_250(BW_250),
        FIXED_500(BW_500),
        AUTO(BW_125);

        final int startBandwidthHz;

        BwMode(int startBandwidthHz) {
            this.startBandwidthHz = startBandwidthHz;
        }
    }

    private enum Phase { IDLE, SEEKING, VERIFYING, ACCEPTING, ACTIVE }
    private enum PttPhase { IDLE, TALKING, RECEIVING }

    interface Wire {
        void send(byte[] packet) throws IOException;
        void play(byte[] voice, VoiceCodec codec);
        default void endPttPlayback() {}
        byte[] takeVoice(VoiceCodec codec);
        void stateChanged(State state);
        default void setBandwidth(int bandwidthHz) throws IOException {}
        default void bandwidthChanged(int bandwidthHz) {}
    }

    static final int BW_125 = 125000;
    static final int BW_250 = 250000;
    static final int BW_500 = 500000;
    private static final byte OPEN_FLAG = (byte) 0x80;
    private static final byte PROTO_VERSION = 8;
    private static final byte TEST_VERSION = 0x28;
    private static final int INVITE_SESSION_24 = 0;
    private static final int TEST_SESSION_24 = 0xffffff;
    private static final int TEST_RUN_MS = 30_000;
    private static final int TEST_PROBE = 12, TEST_REPLY = 13;
    private static final int TEST_INTERVAL_MS = 850;
    private static final int TEST_JITTER_MS = 450;
    static final int HEADER = 11; // 3B node/session24 + 3B dirCtr24 + 1B type + 4B id
    private static final int INVITE = 1, ACCEPT = 2, END = 3, POLL = 4, REPLY = 5, CHALLENGE = 6, PROOF = 7;
    private static final int PTT_VOICE = 14, PTT_END = 15, PTT_PING = 16;
    private static final int PTT_VOICE_1300 = 17, PTT_END_1300 = 18;
    private static final int PTT_OPUS = 19, PTT_OPUS_END = 20;
    private static final int BW_REQ = 21, BW_ACK = 22;
    private static final int PTT_OPUS_HQ = 23, PTT_OPUS_HQ_END = 24;
    private static final int ADAPTIVE_VOICE = 1;
    private static final int MEDIUM_VOICE = 2;
    private static final int PTT_MODE_FLAG = 4;
    private static final int BW_AUTO_FLAG = 8;
    private static final int BW_250_FLAG = 16;
    private static final int BW_500_FLAG = 32;
    private static final int PTT_SCAN_FLAG = 64;
    private static final int ADVERTISED_DUPLEX_CODECS = ADAPTIVE_VOICE | MEDIUM_VOICE;
    static final int SLOT_MS = 700;
    static final int PTT_OPUS_HQ_SLOT_MS = 120;
    static final int PTT_OPUS_SLOT_MS = 240;
    static final int PTT_SLOT_MS = 360;
    static final int PTT_SLOT_SF8_MS = 560;
    private static final int PTT_PING_INTERVAL_MS = 2800;
    private static final int PTT_RX_HOLD_MS = 1200;
    static final int AUTO_IDLE_REVERT_MS = 15000;
    static final int PTT_RX_RESET_GAP_MS = 4000;
    // A reply is one LoRa hop back plus one forward. Keep enough margin for
    // BLE scheduling and radio turnaround before treating a slot as lost.
    static final int TIMELY_REPLY_MS = 1150;
    private static final int BAD_TURN_LIMIT = 12;
    static final int UPGRADE_TURNS = 20;
    static final int ACTIVE_TIMEOUT_MS = 12000;
    static final int BW_CONFIRM_MS = 4000;
    static final int BW_COOLDOWN_MS = 15000;
    static final int BW_RETRY_COOLDOWN_MS = 4000;
    static final int BW_SCAN_SETTLE_MS = 120;
    static final int BW_SCAN_LISTEN_MS = 320;
    static final int BW_IDLE_RESCAN_MS = 6500;
    static final int BW_UPGRADE_250_RSSI = -108;
    static final int BW_UPGRADE_250_SNR = -100;
    static final int BW_UPGRADE_500_RSSI = -94;
    static final int BW_UPGRADE_500_SNR = 200;
    static final int BW_DOWNGRADE_250_RSSI = -100;
    static final int BW_DOWNGRADE_250_SNR = -200;
    static final int BW_DOWNGRADE_125_RSSI = -114;
    static final int BW_DOWNGRADE_125_SNR = -450;
    private static final int RECOVERY_MISSES = 4;
    private static final int RECOVERY_JITTER_MS = 120;
    private static final int METRICS_INTERVAL_MS = 5000;
    private static final int DISCOVERY_MS = 2200;
    static final int LINK_TIMEOUT_MS = 6000;
    static final int MAX_VOICE = 240;
    private static final byte[] EMPTY = new byte[0];

    private final Wire wire;
    private final byte protoVersion;
    private final byte testVersion;
    private final boolean pttMode;
    private final boolean pttHighRate;
    private final BwMode bwMode;
    private int bandwidthHz;
    private boolean peerAutoBw;
    private final RadioQuality quality = new RadioQuality();
    private long bwCooldownUntil;
    private int bwPendingTarget;
    private int bwPendingRetries;
    private long bwRequestRetryAt;
    private long bwConfirmDeadline;
    private int bwConfirmRevertTo = BW_125;
    private int bwConfirmPingsLeft;
    private int bwScanStage;
    private boolean bwScanProbeSent;
    private long bwScanNextAt;
    private long bwIdleScanAt;
    private int session24;
    private int endedSession24;
    private int txCounter;
    private final byte[] testPayload = new byte[60];
    private PacketTest packetTest;
    private boolean testing;
    private long testStartedAt;
    private long testPeer;
    private long testSentAt;
    private int testAcknowledged;
    private int testLastAnswered;
    private long nextTestReport;
    private final SecureRandom random = new SecureRandom();
    private Phase phase = Phase.IDLE;
    private PttPhase pttPhase = PttPhase.IDLE;
    private VoiceCodec pttTxCodec = VoiceCodec.HIGH;
    private VoiceCodec pttLastRxCodec = VoiceCodec.HIGH;
    private boolean pttRequested;
    private int pttRxSeq;
    private int pttLastRxNodeId;
    private long pttLastRxAt;
    private int lastPeerNodeId;
    private long lastPeerHeardAt;
    private long pttRxHoldUntil;
    private long nextPttPingAt;
    private int pttEndRetries;
    private long pttEndRetryAt;
    private long session;
    private byte[] challenge;
    private int sequence;
    private int lastReply;
    private boolean adaptive;
    private boolean supportsMedium;
    private VoiceCodec codec = VoiceCodec.NORMAL;
    private int badTurns;
    private int missedInARow;
    private int stableTurns;
    private long lastPollAt;
    private boolean timelyReply;
    private long metricsSince;
    private int sentVoiceBytes;
    private int receivedVoiceBytes;
    private int measuredTurns;
    private int missedTurns;
    private int replyCount;
    private long roundTripSum;
    private boolean caller;
    private long nextSend;
    private long deadline;
    private long endedSession;
    private long endUntil;
    private int endRetries;

    CallLink(Wire wire, boolean encrypted) {
        this(wire, encrypted, false, true, BwMode.FIXED_125);
    }

    CallLink(Wire wire, boolean encrypted, boolean pttMode, boolean pttHighRate) {
        this(wire, encrypted, pttMode, pttHighRate, BwMode.FIXED_125);
    }

    CallLink(Wire wire, boolean encrypted, boolean pttMode, boolean pttHighRate, BwMode bwMode) {
        this.wire = wire;
        this.pttMode = pttMode;
        this.pttHighRate = pttHighRate;
        this.bwMode = bwMode;
        this.bandwidthHz = bwMode.startBandwidthHz;
        // Keep cleartext and encrypted sessions in separate wire formats.
        protoVersion = encrypted ? PROTO_VERSION : (byte) (PROTO_VERSION | OPEN_FLAG);
        testVersion = encrypted ? TEST_VERSION : (byte) (TEST_VERSION | OPEN_FLAG);
        random.nextBytes(testPayload);
    }

    boolean isPttMode() {
        return pttMode;
    }

    int bandwidthHz() {
        return bandwidthHz;
    }

    VoiceCodec activeCodec() {
        if (!pttMode) return codec;
        return pttPhase == PttPhase.RECEIVING ? pttLastRxCodec : pttTxCodec;
    }

    State state() {
        switch (phase) {
            case IDLE: return State.IDLE;
            case ACTIVE:
                if (pttMode && !testing) {
                    switch (pttPhase) {
                        case TALKING: return State.PTT_TALKING;
                        case RECEIVING: return State.PTT_RECEIVING;
                        default: return State.PTT_READY;
                    }
                }
                switch (codec) {
                    case MEDIUM: return State.ACTIVE_MEDIUM;
                    case LOW: return State.ACTIVE_LOW;
                    default: return State.ACTIVE;
                }
            default: return State.WAITING;
        }
    }

    void toggle(long now) {
        if (phase == Phase.IDLE) {
            packetTest = null;
            if (pttMode) {
                enterPtt(now, random.nextLong());
            } else {
                codec = VoiceCodec.NORMAL;
                seek(now, random.nextLong());
            }
        } else {
            leave(now);
        }
    }

    void setPttTalking(boolean talking, long now) throws IOException {
        if (!pttMode || phase != Phase.ACTIVE) return;
        pttRequested = talking;
        if (talking) {
            if (pttPhase == PttPhase.IDLE) {
                startPttTalk(now);
                tick(now);
            }
        } else if (pttPhase == PttPhase.TALKING) {
            ++sequence;
            sendVoice(pttEndType(pttTxCodec), sequence, pttTxCodec);
            if (bwConfirmDeadline != 0) bwConfirmDeadline = now + BW_CONFIRM_MS;
            if (lastPeerHeardAt != 0) lastPeerHeardAt = now;
            bwIdleScanAt = now + BW_IDLE_RESCAN_MS;
            pttEndRetries = 1;
            pttEndRetryAt = now + 120;
            nextPttPingAt = now + PTT_PING_INTERVAL_MS;
            setPttPhase(PttPhase.IDLE);
        }
    }

    boolean isPacketTest() {
        return packetTest != null;
    }

    boolean isTesting() {
        return testing;
    }

    void togglePacketTest(long now) {
        if (testing) {
            endPacketTest();
        } else if (phase == Phase.IDLE) {
            packetTest = new PacketTest();
            testing = true;
            testStartedAt = now;
            testPeer = 0;
            testSentAt = 0;
            testAcknowledged = testLastAnswered = 0;
            nextTestReport = 0;
            codec = VoiceCodec.MEDIUM;
            seek(now, random.nextLong());
        }
    }

    private void endPacketTest() {
        testing = false;
        nextTestReport = 0;
        setPhase(Phase.IDLE);
    }

    boolean reportPacketTest(long now) {
        if (packetTest == null || now < nextTestReport) return false;
        nextTestReport = testing ? now + 1000 : Long.MAX_VALUE;
        return true;
    }

    PacketTest packetTest() {
        return packetTest;
    }

    int packetTestSecondsLeft(long now) {
        return (int) ((Math.max(0, testStartedAt + TEST_RUN_MS - now) + 999) / 1000);
    }

    private void resetSession(long newSession) {
        session = newSession == 0 ? 1 : newSession;
        session24 = sessionTag24(session);
        txCounter = 0;
        sequence = lastReply = 0;
        pttPhase = PttPhase.IDLE;
        pttRequested = false;
        pttRxSeq = 0;
        pttLastRxNodeId = 0;
        pttLastRxAt = 0;
        lastPeerNodeId = 0;
        lastPeerHeardAt = 0;
        pttRxHoldUntil = 0;
        pttEndRetries = 0;
        adaptive = false;
        supportsMedium = false;
        peerAutoBw = false;
        quality.reset();
        bwPendingTarget = 0;
        bwPendingRetries = 0;
        bwConfirmDeadline = 0;
        bwConfirmPingsLeft = 0;
        bwScanStage = 0;
        bwScanProbeSent = false;
        bwIdleScanAt = 0;
        bwCooldownUntil = 0;
        nextPttPingAt = 0;
        badTurns = missedInARow = stableTurns = 0;
        metricsSince = 0;
        resetMetrics();
        challenge = null;
        endRetries = 0;
    }

    private void enterPtt(long now, long newSession) {
        resetSession(newSession);
        caller = false;
        if (bwMode == BwMode.AUTO) {
            try {
                startBwScan(now);
            } catch (IOException ignored) {
                bwScanStage = 0;
                nextPttPingAt = now;
                bwIdleScanAt = now + BW_IDLE_RESCAN_MS;
            }
        } else {
            safeApplyBandwidth(bwMode.startBandwidthHz);
            nextPttPingAt = now + random.nextInt(300);
        }
        pttTxCodec = pttLastRxCodec = desiredPttTxCodec();
        setPhase(Phase.ACTIVE);
    }

    private void seek(long now, long newSession) {
        resetSession(newSession);
        caller = true;
        safeApplyBandwidth(bwMode.startBandwidthHz);
        nextSend = now + random.nextInt(350);
        setPhase(Phase.SEEKING);
    }

    private void leave(long now) {
        endedSession = session;
        endedSession24 = session24;
        endUntil = now + LINK_TIMEOUT_MS;
        endRetries = (!pttMode && caller && phase == Phase.ACTIVE) ? 2 : 0;
        pttPhase = PttPhase.IDLE;
        pttRequested = false;
        pttEndRetries = 0;
        bwPendingTarget = 0;
        bwPendingRetries = 0;
        bwConfirmDeadline = 0;
        bwConfirmPingsLeft = 0;
        bwScanStage = 0;
        bwScanProbeSent = false;
        safeApplyBandwidth(bwMode.startBandwidthHz);
        challenge = null;
        setPhase(Phase.IDLE);
    }

    void tick(long now) throws IOException {
        if (isPacketTest()) {
            if (testing && now >= testStartedAt + TEST_RUN_MS) {
                endPacketTest();
            } else if (testing && now >= nextSend) {
                if (testPeer == 0) {
                    sendTestProbe(now, TEST_INTERVAL_MS + random.nextInt(TEST_JITTER_MS));
                } else if (session < testPeer && (testAcknowledged == sequence
                        || now - testSentAt >= TIMELY_REPLY_MS)) {
                    sendTestProbe(now, SLOT_MS);
                }
            }
            return;
        }
        switch (phase) {
            case SEEKING:
                if (now >= nextSend) {
                    sendWithSession(INVITE_SESSION_24, random.nextInt(), INVITE,
                            advertisedFlags(), handshakePayload(session));
                    nextSend = now + DISCOVERY_MS + random.nextInt(650);
                }
                break;
            case VERIFYING:
            case ACCEPTING:
            case ACTIVE:
                if (phase == Phase.ACTIVE && pttMode) {
                    tickAutoBw(now);
                    tickPtt(now);
                } else if (now >= deadline) {
                    if (phase == Phase.ACTIVE && adaptive) codec = lowerCodec();
                    seek(now, random.nextLong());
                } else if (phase == Phase.ACTIVE) {
                    tickAutoBw(now);
                    if (caller && bwPendingTarget == 0 && now >= nextSend
                            && (lastReply == sequence || now - lastPollAt >= TIMELY_REPLY_MS)) {
                        if (sequence != 0) {
                            measuredTurns++;
                            if (!timelyReply) missedTurns++;
                            quality.turn(timelyReply, now);
                            if (adaptive) updateQuality();
                        }
                        timelyReply = false;
                        lastPollAt = now;
                        ++sequence;
                        if (codec == VoiceCodec.LOW && missedInARow >= RECOVERY_MISSES) {
                            send(codec.poll, sequence, EMPTY);
                            nextSend = now + TIMELY_REPLY_MS + random.nextInt(RECOVERY_JITTER_MS);
                        } else {
                            sendVoice(codec.poll, sequence, codec);
                            nextSend = now + SLOT_MS;
                        }
                    }
                }
                break;
            case IDLE:
                if (endRetries > 0 && now >= nextSend && now < endUntil) {
                    send(END, sequence, EMPTY);
                    endRetries--;
                    nextSend = now + SLOT_MS;
                }
                break;
        }
    }

    private void tickPtt(long now) throws IOException {
        if (pttPhase == PttPhase.RECEIVING && now >= pttRxHoldUntil) {
            setPttPhase(PttPhase.IDLE);
            if (pttRequested) startPttTalk(now);
        }
        if (pttPhase == PttPhase.TALKING) {
            if (now >= nextSend) {
                if ((protoVersion & OPEN_FLAG) != 0 && now >= nextPttPingAt) {
                    sendPttPing(false);
                    nextPttPingAt = now + PTT_PING_INTERVAL_MS;
                }
                ++sequence;
                sendVoice(pttVoiceType(pttTxCodec), sequence, pttTxCodec);
                nextSend = now + pttSlotMs(pttTxCodec);
            }
        } else if (pttPhase == PttPhase.IDLE) {
            if (pttEndRetries > 0 && now >= pttEndRetryAt) {
                send(pttEndType(pttTxCodec), sequence, EMPTY);
                if (lastPeerHeardAt != 0) lastPeerHeardAt = now;
                bwIdleScanAt = now + BW_IDLE_RESCAN_MS;
                pttEndRetries--;
            } else if (bwPendingTarget == 0 && now >= nextPttPingAt) {
                sendPttPing(false);
                if (bwConfirmPingsLeft > 0) {
                    bwConfirmPingsLeft--;
                    nextPttPingAt = now + 950;
                } else {
                    nextPttPingAt = now + PTT_PING_INTERVAL_MS + random.nextInt(400);
                }
            }
        }
    }

    private void sendPttPing(boolean scan) throws IOException {
        int flags = advertisedFlags() | (scan ? PTT_SCAN_FLAG : 0);
        send(PTT_PING, ((protoVersion & 0xff) << 24) | flags, EMPTY);
    }

    private void startPttTalk(long now) throws IOException {
        pttEndRetries = 0;
        bwPendingTarget = 0;
        if (bwScanStage != 0) {
            bwScanStage = 0;
            bwScanProbeSent = false;
            safeApplyBandwidth(BW_125);
        }
        pttTxCodec = desiredPttTxCodec();
        // Cleartext voice has no authenticated version context. Announce it
        // during microphone pre-roll, without waiting for a response.
        if ((protoVersion & OPEN_FLAG) != 0) {
            sendPttPing(false);
            nextPttPingAt = now + PTT_PING_INTERVAL_MS;
        }
        int preRoll = pttTxCodec == VoiceCodec.OPUS_HQ ? 120
                : (pttTxCodec == VoiceCodec.OPUS ? 240
                : (pttTxCodec == VoiceCodec.HIGH ? 180 : 280));
        nextSend = now + preRoll;
        setPttPhase(PttPhase.TALKING);
    }

    private VoiceCodec desiredPttTxCodec() {
        if (bandwidthHz == BW_500) {
            return pttHighRate ? VoiceCodec.OPUS_HQ : VoiceCodec.OPUS;
        }
        if (bandwidthHz == BW_250) {
            return pttHighRate ? VoiceCodec.OPUS : VoiceCodec.HIGH;
        }
        return pttHighRate ? VoiceCodec.HIGH : VoiceCodec.NORMAL;
    }

    private int advertisedFlags() {
        int flags = pttMode ? PTT_MODE_FLAG : ADVERTISED_DUPLEX_CODECS;
        if (bwMode == BwMode.AUTO) flags |= BW_AUTO_FLAG;
        if (bwMode == BwMode.FIXED_250) flags |= BW_250_FLAG;
        if (bwMode == BwMode.FIXED_500) flags |= BW_500_FLAG;
        return flags;
    }

    static int pttSlotMs(VoiceCodec codec) {
        switch (codec) {
            case OPUS_HQ: return PTT_OPUS_HQ_SLOT_MS;
            case OPUS: return PTT_OPUS_SLOT_MS;
            case HIGH: return PTT_SLOT_MS;
            default: return PTT_SLOT_SF8_MS;
        }
    }

    private static int pttVoiceType(VoiceCodec c) {
        switch (c) {
            case OPUS_HQ: return PTT_OPUS_HQ;
            case OPUS: return PTT_OPUS;
            case HIGH: return PTT_VOICE;
            default: return PTT_VOICE_1300;
        }
    }

    private static int pttEndType(VoiceCodec c) {
        switch (c) {
            case OPUS_HQ: return PTT_OPUS_HQ_END;
            case OPUS: return PTT_OPUS_END;
            case HIGH: return PTT_END;
            default: return PTT_END_1300;
        }
    }

    private void sendTestProbe(long now, int interval) throws IOException {
        sendWithSession(TEST_SESSION_24, random.nextInt(), TEST_PROBE, ++sequence,
                testProbePayload(session, testPayload));
        packetTest.sent++;
        testSentAt = now;
        nextSend = now + interval;
    }

    void receive(byte[] bytes, long now) throws IOException {
        receive(bytes, now, false);
    }

    void receive(byte[] bytes, long now, boolean diagnosticReplay) throws IOException {
        receive(bytes, now, diagnosticReplay, null);
    }

    void receive(byte[] bytes, long now, boolean diagnosticReplay, RadioQuality.Signal signal) throws IOException {
        if (bytes.length < HEADER || bytes.length > HEADER + MAX_VOICE) return;
        int pktSession24 = readUInt24(bytes, 0);
        int type = bytes[6] & 0xff;
        ByteBuffer packet = ByteBuffer.wrap(bytes);
        int id = packet.getInt(7);
        int size = bytes.length - HEADER;
        if (isPacketTest()) {
            if (testing && (type == TEST_PROBE || type == TEST_REPLY)
                    && pktSession24 == TEST_SESSION_24
                    && size == 9 + testPayload.length
                    && bytes[HEADER] == testVersion) {
                long token = packet.getLong(HEADER + 1);
                if (token != 0 && token != session && (testPeer == 0 || testPeer == token)
                        && id > 0 && id <= PacketTest.MAX_SEQUENCE) {
                    if (testPeer == 0) {
                        testPeer = token;
                        packetTest.startAt(id);
                        setPhase(Phase.ACTIVE);
                        if (session < testPeer) nextSend = now + SLOT_MS;
                    }
                    packetTest.receive(id);
                    if (!diagnosticReplay && type == TEST_PROBE && session > testPeer
                            && id > testLastAnswered) {
                        testLastAnswered = id;
                        byte[] reply = testPayload.clone();
                        ByteBuffer.wrap(reply).putInt(id);
                        sendWithSession(TEST_SESSION_24, random.nextInt(), TEST_REPLY,
                                ++sequence, testProbePayload(session, reply));
                        packetTest.sent++;
                    } else if (type == TEST_REPLY && session < testPeer) {
                        int acknowledged = packet.getInt(HEADER + 9);
                        if (acknowledged == sequence) testAcknowledged = acknowledged;
                    }
                }
            }
            return;
        }
        if (diagnosticReplay) return;
        if (type < INVITE || type > PTT_OPUS_HQ_END || type == TEST_PROBE || type == TEST_REPLY) return;
        boolean pttPacket = (type >= PTT_VOICE && type <= PTT_OPUS_END)
                || type == PTT_OPUS_HQ || type == PTT_OPUS_HQ_END;
        boolean bwPacket = type == BW_REQ || type == BW_ACK;
        VoiceCodec packetCodec = VoiceCodec.NORMAL;
        if (type == VoiceCodec.LOW.poll || type == VoiceCodec.LOW.reply) packetCodec = VoiceCodec.LOW;
        if (type == VoiceCodec.MEDIUM.poll || type == VoiceCodec.MEDIUM.reply) packetCodec = VoiceCodec.MEDIUM;
        if (type == PTT_VOICE || type == PTT_END) packetCodec = VoiceCodec.HIGH;
        if (type == PTT_OPUS || type == PTT_OPUS_END) packetCodec = VoiceCodec.OPUS;
        if (type == PTT_OPUS_HQ || type == PTT_OPUS_HQ_END) packetCodec = VoiceCodec.OPUS_HQ;
        if (type == packetCodec.poll && !pttPacket && !bwPacket) type = POLL;
        if (type == packetCodec.reply && !pttPacket && !bwPacket) type = REPLY;
        if (type == INVITE || type == ACCEPT) {
            if (size != 9 || bytes[HEADER] != protoVersion) return;
        } else if (type == CHALLENGE || type == PROOF) {
            if (size != 25 || bytes[HEADER] != protoVersion) return;
        } else if (type == PTT_PING || type == END || bwPacket) {
            if (size != 0) return;
        } else if (type != POLL && type != REPLY && !pttPacket) {
            return;
        }

        if (phase == Phase.IDLE) {
            // The responding peer can signal departure on the next scheduled turn.
            if (!pttMode && !caller && type == POLL && pktSession24 == endedSession24 && now < endUntil) {
                sendWithSession(endedSession24, (++txCounter) & 0x7fffff, END, id, EMPTY);
            }
            return;
        }
        if (pttMode) {
            if (pktSession24 == INVITE_SESSION_24 || pktSession24 == TEST_SESSION_24
                    || pktSession24 == session24) {
                return;
            }
            if (bwPacket) {
                receiveBwControl(pktSession24, type, id, now);
            } else if (pttPacket) {
                receivePtt(pktSession24, type, id, bytes, size, packetCodec, now, signal);
            }
            return;
        }
        if (type == INVITE) {
            if (pktSession24 != INVITE_SESSION_24) return;
            long token = packet.getLong(HEADER + 1);
            if (token == 0) return;
            if (phase == Phase.SEEKING && token < session) {
                if (!peerFlagsCompatible(id)) return;
                session = token;
                session24 = sessionTag24(token);
                txCounter = 0;
                caller = false;
                readCodecCapabilities(id);
                challenge = new byte[16];
                random.nextBytes(challenge);
                deadline = now + LINK_TIMEOUT_MS;
                setPhase(Phase.VERIFYING);
            }
            if (token == session && phase == Phase.VERIFYING) {
                send(CHALLENGE, 0, challengePayload(session, challenge));
            } else if (token == session && phase == Phase.ACCEPTING) {
                send(ACCEPT, advertisedFlags(), handshakePayload(session));
            }
            return;
        }
        if (pktSession24 != session24) return;
        if (bwConfirmDeadline != 0 && bwPendingTarget == 0 && bandwidthHz > BW_125 && type != BW_REQ) {
            bwConfirmDeadline = 0;
        }
        if (pttPacket || (packetCodec == VoiceCodec.LOW && !adaptive)
                || (packetCodec == VoiceCodec.MEDIUM && !supportsMedium)) return;

        if (type == END) {
            seek(now, random.nextLong());
        } else if (type == CHALLENGE && phase == Phase.SEEKING) {
            if (packet.getLong(HEADER + 1) != session) return;
            send(PROOF, 0, Arrays.copyOfRange(bytes, HEADER, bytes.length));
        } else if (type == PROOF && phase == Phase.VERIFYING) {
            if (packet.getLong(HEADER + 1) != session
                    || !Arrays.equals(challenge, Arrays.copyOfRange(bytes, HEADER + 9, bytes.length))) {
                return;
            }
            challenge = null;
            deadline = now + LINK_TIMEOUT_MS;
            setPhase(Phase.ACCEPTING);
            send(ACCEPT, advertisedFlags(), handshakePayload(session));
        } else if (type == ACCEPT && phase == Phase.SEEKING) {
            if (packet.getLong(HEADER + 1) != session || !peerFlagsCompatible(id)) return;
            readCodecCapabilities(id);
            if (!adaptive || (codec == VoiceCodec.MEDIUM && !supportsMedium)) {
                selectCodec(VoiceCodec.NORMAL);
            }
            deadline = now + ACTIVE_TIMEOUT_MS;
            nextSend = now;
            setPhase(Phase.ACTIVE);
            tick(now);
        } else if (bwPacket && (phase == Phase.ACCEPTING || phase == Phase.ACTIVE)) {
            receiveBwControl(pktSession24, type, id, now);
        } else if (type == POLL && !caller && (phase == Phase.ACCEPTING || phase == Phase.ACTIVE)
                && id > sequence) {
            measuredTurns += id - sequence;
            missedTurns += id - sequence - 1;
            quality.sample(signal, now);
            quality.receivedAfter(sequence == 0 ? 0 : id - sequence - 1, now);
            sequence = id;
            deadline = now + ACTIVE_TIMEOUT_MS;
            selectCodec(packetCodec);
            setPhase(Phase.ACTIVE);
            if (packetCodec == VoiceCodec.LOW && size == 0) {
                send(codec.reply, id, EMPTY);
            } else {
                sendVoice(codec.reply, id, codec);
            }
            play(bytes, packetCodec);
        } else if (type == REPLY && caller && phase == Phase.ACTIVE
                && id > lastReply && id <= sequence && sequence - id <= 1) {
            quality.sample(signal, now);
            lastReply = id;
            if (id == sequence) {
                long roundTrip = now - lastPollAt;
                timelyReply = roundTrip <= TIMELY_REPLY_MS;
                roundTripSum += roundTrip;
                replyCount++;
            }
            deadline = now + ACTIVE_TIMEOUT_MS;
            play(bytes, packetCodec);
        }
    }

    private void notePttPeer(int pktSession24, long now) {
        if (pktSession24 != lastPeerNodeId) {
            peerAutoBw = false;
            quality.reset();
        }
        lastPeerNodeId = pktSession24;
        lastPeerHeardAt = now;
        bwIdleScanAt = now + BW_IDLE_RESCAN_MS;
    }

    private void receivePtt(int pktSession24, int type, int id, byte[] bytes, int size,
                            VoiceCodec packetCodec, long now, RadioQuality.Signal signal) throws IOException {
        boolean ping = type == PTT_PING;
        if (ping) {
            if ((id >>> 24) != (protoVersion & 0xff) || !peerFlagsCompatible(id)) return;
            if ((id & PTT_SCAN_FLAG) != 0) {
                // Two peers scanning at once should both finish on the base band.
                if (bwScanStage != 0) return;
                if (pttPhase != PttPhase.RECEIVING && bwPendingTarget == 0) {
                    nextPttPingAt = Math.min(nextPttPingAt, now + 25);
                }
                // Answer the probe on this band before negotiating a change.
                bwCooldownUntil = Math.max(bwCooldownUntil, now + BW_SCAN_LISTEN_MS);
                quality.reset();
            }
        } else {
            if ((protoVersion & OPEN_FLAG) != 0 && (pktSession24 != lastPeerNodeId
                    || now - lastPeerHeardAt >= AUTO_IDLE_REVERT_MS)) return;
            if (id <= 0) return;
            if (pktSession24 != pttLastRxNodeId || now - pttLastRxAt >= PTT_RX_RESET_GAP_MS) {
                pttRxSeq = 0;
            }
            if (id <= pttRxSeq) return;
        }

        if (bwScanStage != 0) {
            bwScanStage = 0;
            bwScanProbeSent = false;
            bwCooldownUntil = now + 3000;
            nextPttPingAt = now + (ping ? 80 : 400);
        }
        notePttPeer(pktSession24, now);
        quality.sample(signal, now);
        if (bwPendingTarget == 0 && bandwidthHz > BW_125) bwConfirmDeadline = 0;
        if (ping) {
            readCodecCapabilities(id);
            return;
        }

        // A peer transmitting on this band did not hear our request. Retrying
        // or forcing a pending downgrade would cut off the rest of the burst.
        if (bwPendingTarget != 0) {
            bwPendingTarget = 0;
            bwConfirmDeadline = 0;
        }
        boolean end = type == PTT_END || type == PTT_END_1300
                || type == PTT_OPUS_END || type == PTT_OPUS_HQ_END;
        if (!end) quality.receivedAfter(pttRxSeq == 0 ? 0 : id - pttRxSeq - 1, now);
        if (!end && pttRxSeq != 0) {
            measuredTurns += id - pttRxSeq;
            missedTurns += id - pttRxSeq - 1;
        }
        pttRxSeq = id;
        pttLastRxNodeId = pktSession24;
        pttLastRxAt = now;
        if (end) {
            if (size > 0) play(bytes, packetCodec);
            wire.endPttPlayback();
            setPttPhase(PttPhase.IDLE);
            if (pttRequested) startPttTalk(now);
        } else {
            pttRxHoldUntil = now + PTT_RX_HOLD_MS;
            pttLastRxCodec = packetCodec;
            setPttPhase(PttPhase.RECEIVING);
            play(bytes, packetCodec);
        }
    }

    private void tickAutoBw(long now) throws IOException {
        if (bwMode != BwMode.AUTO) return;
        // A half-duplex peer cannot answer our confirmation during a voice burst.
        if (pttMode && pttPhase == PttPhase.TALKING) return;
        if (bwConfirmDeadline != 0 && now >= bwConfirmDeadline) {
            bwConfirmDeadline = 0;
            bwPendingTarget = 0;
            bwCooldownUntil = now + (bwConfirmRevertTo < bandwidthHz ? BW_RETRY_COOLDOWN_MS : BW_COOLDOWN_MS);
            quality.reset();
            // Stay on the fallback band long enough for the other peer to rescan.
            if (pttMode) bwIdleScanAt = now + BW_IDLE_RESCAN_MS;
            applyBandwidth(bwConfirmRevertTo);
            return;
        }
        if (bwPendingTarget != 0) {
            if (now >= bwRequestRetryAt) {
                if (bwPendingRetries > 0) {
                    send(BW_REQ, bwPendingTarget, EMPTY);
                    bwPendingRetries--;
                    bwRequestRetryAt = now + (bwPendingTarget > bandwidthHz ? 500 : 400);
                } else if (bwPendingTarget > bandwidthHz) {
                    bwPendingTarget = 0;
                    bwCooldownUntil = now + BW_RETRY_COOLDOWN_MS;
                }
            }
            return;
        }
        if (pttMode && bwScanStage > 0) {
            if (pttPhase != PttPhase.IDLE || pttRequested) {
                finishBwScanTo125(now);
                return;
            }
            if (now >= bwScanNextAt) {
                if (!bwScanProbeSent) {
                    sendPttPing(true);
                    bwScanProbeSent = true;
                    bwScanNextAt = now + BW_SCAN_LISTEN_MS;
                } else if (bwScanStage == 2) {
                    bwScanStage = 1;
                    bwScanProbeSent = false;
                    bwScanNextAt = now + BW_SCAN_SETTLE_MS;
                    applyBandwidth(BW_250);
                } else {
                    finishBwScanTo125(now);
                }
            }
            return;
        }
        if (pttMode && (pttPhase != PttPhase.IDLE || pttRequested || pttEndRetries > 0)) return;
        if (pttMode && bwConfirmDeadline == 0 && lastPeerNodeId != 0
                && now - lastPeerHeardAt >= AUTO_IDLE_REVERT_MS) {
            lastPeerHeardAt = 0;
            lastPeerNodeId = 0;
            peerAutoBw = false;
            quality.reset();
            bwCooldownUntil = now + BW_COOLDOWN_MS;
            bwIdleScanAt = now + BW_IDLE_RESCAN_MS + random.nextInt(1500);
            applyBandwidth(BW_125);
            return;
        }
        if (pttMode && bwConfirmDeadline == 0 && bwIdleScanAt != 0 && now >= bwIdleScanAt) {
            startBwScan(now);
            return;
        }
        if (!peerAutoBw) return;
        boolean upgradeInitiator = pttMode
                ? (lastPeerNodeId != 0 && session24 < lastPeerNodeId)
                : caller;
        if (bandwidthHz == BW_500 && quality.shouldDowngrade(BW_DOWNGRADE_250_RSSI, BW_DOWNGRADE_250_SNR, now)) {
            startBwRequest(BW_250, false, now);
        } else if (bandwidthHz == BW_250 && quality.shouldDowngrade(BW_DOWNGRADE_125_RSSI, BW_DOWNGRADE_125_SNR, now)) {
            startBwRequest(BW_125, false, now);
        } else if (bandwidthHz == BW_125 && upgradeInitiator && now >= bwCooldownUntil
                && quality.canUpgrade(BW_UPGRADE_250_RSSI, BW_UPGRADE_250_SNR, now)) {
            startBwRequest(BW_250, true, now);
        } else if (bandwidthHz == BW_250 && upgradeInitiator && now >= bwCooldownUntil
                && quality.canUpgrade(BW_UPGRADE_500_RSSI, BW_UPGRADE_500_SNR, now)) {
            startBwRequest(BW_500, true, now);
        }
    }

    private void startBwScan(long now) throws IOException {
        quality.reset();
        bwScanStage = 2;
        bwScanProbeSent = false;
        bwScanNextAt = now + BW_SCAN_SETTLE_MS;
        nextPttPingAt = Long.MAX_VALUE;
        applyBandwidth(BW_500);
    }

    private void finishBwScanTo125(long now) throws IOException {
        bwScanStage = 0;
        bwScanProbeSent = false;
        peerAutoBw = false;
        quality.reset();
        nextPttPingAt = now + 100;
        bwIdleScanAt = now + BW_IDLE_RESCAN_MS + random.nextInt(1500);
        applyBandwidth(BW_125);
    }

    private void startBwRequest(int targetBw, boolean upgrade, long now) throws IOException {
        bwPendingTarget = targetBw;
        bwPendingRetries = 2;
        if (!upgrade) {
            bwConfirmRevertTo = targetBw;
            bwConfirmDeadline = now + 1500;
        }
        send(BW_REQ, targetBw, EMPTY);
        bwRequestRetryAt = now + (upgrade ? 500 : 400);
    }

    private void receiveBwControl(int pktSession24, int type, int targetBw, long now) throws IOException {
        if (bwMode != BwMode.AUTO || !peerAutoBw || bwScanStage != 0) return;
        if (targetBw != BW_125 && targetBw != BW_250 && targetBw != BW_500) return;
        if (type == BW_ACK && targetBw != bwPendingTarget) return;
        if (pttMode) {
            if (pktSession24 != lastPeerNodeId || pttPhase == PttPhase.TALKING) return;
            notePttPeer(pktSession24, now);
        }
        if (phase == Phase.ACCEPTING) setPhase(Phase.ACTIVE);
        if (!pttMode) deadline = now + ACTIVE_TIMEOUT_MS;
        if (type == BW_REQ) {
            if (targetBw > bandwidthHz) {
                if (pttMode && (pttPhase != PttPhase.IDLE || pttRequested)) return;
                if (targetBw == BW_500
                        ? quality.refuseUpgrade(BW_DOWNGRADE_250_RSSI, BW_DOWNGRADE_250_SNR, now)
                        : quality.refuseUpgrade(BW_DOWNGRADE_125_RSSI, BW_DOWNGRADE_125_SNR, now)) return;
            }
            send(BW_ACK, targetBw, EMPTY);
            bwPendingTarget = 0;
            if (targetBw != bandwidthHz) {
                int previousBw = bandwidthHz;
                applyBandwidth(targetBw);
                if (targetBw > previousBw) {
                    bwConfirmRevertTo = previousBw;
                    bwConfirmDeadline = now + BW_CONFIRM_MS;
                } else {
                    bwConfirmDeadline = 0;
                    bwCooldownUntil = now + BW_COOLDOWN_MS;
                }
            }
        } else if (type == BW_ACK && targetBw == bwPendingTarget) {
            boolean upgrade = targetBw > bandwidthHz;
            bwPendingTarget = 0;
            bwConfirmDeadline = 0;
            applyBandwidth(targetBw);
            if (upgrade) {
                bwCooldownUntil = now + 2000;
                if (pttMode) {
                    bwConfirmPingsLeft = 1;
                    nextPttPingAt = now + 250;
                } else if (caller) {
                    nextSend = Math.min(nextSend, now + 150);
                }
            } else {
                bwCooldownUntil = now + BW_COOLDOWN_MS;
            }
        }
    }

    private void applyBandwidth(int nextBandwidthHz) throws IOException {
        if (bandwidthHz == nextBandwidthHz) return;
        wire.setBandwidth(nextBandwidthHz);
        bandwidthHz = nextBandwidthHz;
        quality.reset();
        if (pttMode) pttTxCodec = desiredPttTxCodec();
        wire.bandwidthChanged(nextBandwidthHz);
    }

    private void safeApplyBandwidth(int nextBandwidthHz) {
        try {
            applyBandwidth(nextBandwidthHz);
        } catch (IOException ignored) {
        }
    }

    private void updateQuality() {
        badTurns = timelyReply ? Math.max(0, badTurns - 1) : Math.min(BAD_TURN_LIMIT, badTurns + 2);
        stableTurns = timelyReply ? Math.min(UPGRADE_TURNS, stableTurns + 1) : 0;
        missedInARow = timelyReply ? 0 : Math.min(RECOVERY_MISSES, missedInARow + 1);
        if (missedInARow >= 2 || badTurns >= BAD_TURN_LIMIT) selectCodec(lowerCodec());
        if (stableTurns >= UPGRADE_TURNS) {
            selectCodec(codec == VoiceCodec.LOW && supportsMedium ? VoiceCodec.MEDIUM : VoiceCodec.NORMAL);
        }
    }

    private VoiceCodec lowerCodec() {
        return codec == VoiceCodec.NORMAL && supportsMedium ? VoiceCodec.MEDIUM : VoiceCodec.LOW;
    }

    private boolean peerFlagsCompatible(int flags) {
        return ((flags & PTT_MODE_FLAG) != 0) == pttMode
                && ((flags & BW_250_FLAG) != 0) == (bwMode == BwMode.FIXED_250)
                && ((flags & BW_500_FLAG) != 0) == (bwMode == BwMode.FIXED_500);
    }

    private void readCodecCapabilities(int flags) {
        adaptive = (flags & ADAPTIVE_VOICE) != 0;
        supportsMedium = adaptive && (flags & MEDIUM_VOICE) != 0;
        peerAutoBw = bwMode == BwMode.AUTO && (flags & BW_AUTO_FLAG) != 0;
    }

    private void selectCodec(VoiceCodec nextCodec) {
        if (nextCodec != codec) {
            State previous = state();
            codec = nextCodec;
            badTurns = missedInARow = stableTurns = 0;
            notifyState(previous);
        }
    }

    private void play(byte[] bytes, VoiceCodec packetCodec) {
        receivedVoiceBytes += bytes.length - HEADER;
        if (bytes.length > HEADER) wire.play(Arrays.copyOfRange(bytes, HEADER, bytes.length), packetCodec);
    }

    private void sendVoice(int type, int id, VoiceCodec voiceCodec) throws IOException {
        byte[] voice = wire.takeVoice(voiceCodec);
        send(type, id, voice);
        sentVoiceBytes += voice.length;
    }

    static final class Metrics {
        final int receiveBps;
        final int sendBps;
        final int missedPercent;
        final int roundTripMs;

        Metrics(int receiveBps, int sendBps, int missedPercent, int roundTripMs) {
            this.receiveBps = receiveBps;
            this.sendBps = sendBps;
            this.missedPercent = missedPercent;
            this.roundTripMs = roundTripMs;
        }
    }

    Metrics metrics(long now) {
        if (phase != Phase.ACTIVE) return null;
        if (metricsSince == 0) metricsSince = now;
        long elapsed = now - metricsSince;
        if (elapsed < METRICS_INTERVAL_MS) return null;
        Metrics result = new Metrics((int)(receivedVoiceBytes * 8000L / elapsed),
                (int)(sentVoiceBytes * 8000L / elapsed),
                measuredTurns == 0 ? -1 : (int)Math.round(missedTurns * 100.0 / measuredTurns),
                replyCount == 0 ? -1 : (int)(roundTripSum / replyCount));
        metricsSince = now;
        resetMetrics();
        return result;
    }

    private void resetMetrics() {
        sentVoiceBytes = receivedVoiceBytes = measuredTurns = missedTurns = replyCount = 0;
        roundTripSum = 0;
    }

    static int sessionTag24(long token) {
        int tag = (int) (token ^ (token >>> 24) ^ (token >>> 48)) & 0xffffff;
        return (tag == INVITE_SESSION_24 || tag == TEST_SESSION_24) ? 1 : tag;
    }

    private static int readUInt24(byte[] bytes, int offset) {
        return ((bytes[offset] & 0xff) << 16)
                | ((bytes[offset + 1] & 0xff) << 8)
                | (bytes[offset + 2] & 0xff);
    }

    private byte[] handshakePayload(long token) {
        return ByteBuffer.allocate(9).put(protoVersion).putLong(token).array();
    }

    private byte[] challengePayload(long token, byte[] nonce16) {
        return ByteBuffer.allocate(25).put(protoVersion).putLong(token).put(nonce16).array();
    }

    private byte[] testProbePayload(long token, byte[] payload) {
        return ByteBuffer.allocate(9 + payload.length).put(testVersion).putLong(token).put(payload).array();
    }

    private void send(int type, int id, byte[] voice) throws IOException {
        int dirCtr = (caller ? 0x800000 : 0) | ((++txCounter) & 0x7fffff);
        sendWithSession(session24, dirCtr, type, id, voice);
    }

    private void sendWithSession(int pktSession24, int dirCtr24, int type, int id, byte[] voice)
            throws IOException {
        ByteBuffer buf = ByteBuffer.allocate(HEADER + voice.length);
        buf.put((byte) (pktSession24 >>> 16)).put((byte) (pktSession24 >>> 8)).put((byte) pktSession24);
        buf.put((byte) (dirCtr24 >>> 16)).put((byte) (dirCtr24 >>> 8)).put((byte) dirCtr24);
        buf.put((byte) type).putInt(id).put(voice);
        wire.send(buf.array());
    }

    private void setPhase(Phase newPhase) {
        State previous = state();
        phase = newPhase;
        notifyState(previous);
    }

    private void setPttPhase(PttPhase nextPttPhase) {
        State previous = state();
        pttPhase = nextPttPhase;
        notifyState(previous);
    }

    private void notifyState(State previous) {
        State current = state();
        if (previous != current) wire.stateChanged(current);
    }
}
