/* LoRa Car voice channel over BLE KISS, GPL-2.0. */
package com.radio.codec2talkie.app;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.security.SecureRandom;
import java.util.Arrays;

/** The peer with the lower session token schedules the radio turns. */
public final class CallLink {
    public enum State {
        IDLE, WAITING, ACTIVE, ACTIVE_LOW;

        public boolean isActive() {
            return this == ACTIVE || this == ACTIVE_LOW;
        }
    }

    private enum Phase { IDLE, SEEKING, VERIFYING, ACCEPTING, ACTIVE }

    interface Wire {
        void send(byte[] packet) throws IOException;
        void play(byte[] voice, boolean low);
        byte[] takeVoice(boolean low);
        void stateChanged(State state);
    }

    private static final int MAGIC = 0x4c524303; // LRC v3
    private static final int HEADER = 17;
    private static final int INVITE = 1, ACCEPT = 2, END = 3, POLL = 4, REPLY = 5, CHALLENGE = 6, PROOF = 7;
    private static final int POLL_LOW = 8, REPLY_LOW = 9;
    private static final int ADAPTIVE_VOICE = 1;
    private static final int SLOT_MS = 520;
    // A reply is one LoRa hop back plus one forward. At SF7 and a 520 ms
    // slot this is commonly 450-550 ms, so do not mistake normal link
    // latency for packet loss and fall back to the 450 bit/s codec.
    private static final int TIMELY_REPLY_MS = 700;
    private static final int BAD_TURN_LIMIT = 12;
    private static final int UPGRADE_TURNS = 8;
    private static final int METRICS_INTERVAL_MS = 5000;
    private static final int DISCOVERY_MS = 2200;
    private static final int LINK_TIMEOUT_MS = 4500;
    static final int MAX_VOICE = 96;
    private static final byte[] EMPTY = new byte[0];

    private final Wire wire;
    private final SecureRandom random = new SecureRandom();
    private Phase phase = Phase.IDLE;
    private long session;
    private byte[] challenge;
    private int sequence;
    private int lastReply;
    private boolean adaptive;
    private boolean low;
    private int badTurns;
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

    CallLink(Wire wire) {
        this.wire = wire;
    }

    State state() {
        switch (phase) {
            case IDLE: return State.IDLE;
            case ACTIVE: return low ? State.ACTIVE_LOW : State.ACTIVE;
            default: return State.WAITING;
        }
    }

    void toggle(long now) {
        if (phase == Phase.IDLE) {
            low = false;
            seek(now, random.nextLong());
        } else {
            leave(now);
        }
    }

    private void seek(long now, long newSession) {
        session = newSession == 0 ? 1 : newSession;
        caller = true;
        sequence = lastReply = 0;
        adaptive = false;
        badTurns = stableTurns = 0;
        metricsSince = 0;
        resetMetrics();
        challenge = null;
        nextSend = now + random.nextInt(350);
        endRetries = 0;
        setPhase(Phase.SEEKING);
    }

    private void leave(long now) {
        endedSession = session;
        endUntil = now + LINK_TIMEOUT_MS;
        if (caller && phase == Phase.ACTIVE) endRetries = 2;
        challenge = null;
        setPhase(Phase.IDLE);
    }

    void tick(long now) throws IOException {
        switch (phase) {
            case SEEKING:
                if (now >= nextSend) {
                    send(INVITE, ADAPTIVE_VOICE, EMPTY);
                    nextSend = now + DISCOVERY_MS + random.nextInt(650);
                }
                break;
            case VERIFYING:
            case ACCEPTING:
            case ACTIVE:
                if (now >= deadline) {
                    if (phase == Phase.ACTIVE && adaptive) low = true;
                    seek(now, random.nextLong());
                } else if (phase == Phase.ACTIVE && caller && now >= nextSend) {
                    if (sequence != 0) {
                        measuredTurns++;
                        if (!timelyReply) missedTurns++;
                        if (adaptive) updateQuality();
                    }
                    timelyReply = false;
                    lastPollAt = now;
                    sendVoice(low ? POLL_LOW : POLL, ++sequence);
                    nextSend = now + SLOT_MS;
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

    void receive(byte[] bytes, long now) throws IOException {
        if (bytes.length < HEADER || bytes.length > HEADER + MAX_VOICE) return;
        ByteBuffer packet = ByteBuffer.wrap(bytes);
        if (packet.getInt() != MAGIC) return;
        long token = packet.getLong();
        int id = packet.getInt();
        int type = packet.get() & 0xff;
        if (token == 0 || type < INVITE || type > REPLY_LOW) return;
        boolean lowPacket = type == POLL_LOW || type == REPLY_LOW;
        if (type == POLL_LOW) type = POLL;
        if (type == REPLY_LOW) type = REPLY;
        int size = bytes.length - HEADER;
        if (type == CHALLENGE || type == PROOF) {
            if (size != 16) return;
        } else if (type != POLL && type != REPLY && size != 0) {
            return;
        }

        if (phase == Phase.IDLE) {
            // The responding peer can signal departure on the next scheduled turn.
            if (!caller && type == POLL && token == endedSession && now < endUntil) {
                send(END, id, EMPTY);
            }
            return;
        }
        if (type == INVITE) {
            if (phase == Phase.SEEKING && token < session) {
                session = token;
                caller = false;
                adaptive = (id & ADAPTIVE_VOICE) != 0;
                challenge = new byte[16];
                random.nextBytes(challenge);
                deadline = now + LINK_TIMEOUT_MS;
                setPhase(Phase.VERIFYING);
            }
            if (token == session && phase == Phase.VERIFYING) {
                send(CHALLENGE, 0, challenge);
            } else if (token == session && phase == Phase.ACCEPTING) {
                send(ACCEPT, ADAPTIVE_VOICE, EMPTY);
            }
            return;
        }
        if (token != session || (lowPacket && !adaptive)) return;

        if (type == END) {
            seek(now, random.nextLong());
        } else if (type == CHALLENGE && phase == Phase.SEEKING) {
            send(PROOF, 0, Arrays.copyOfRange(bytes, HEADER, bytes.length));
        } else if (type == PROOF && phase == Phase.VERIFYING
                && Arrays.equals(challenge, Arrays.copyOfRange(bytes, HEADER, bytes.length))) {
            challenge = null;
            deadline = now + LINK_TIMEOUT_MS;
            setPhase(Phase.ACCEPTING);
            send(ACCEPT, ADAPTIVE_VOICE, EMPTY);
        } else if (type == ACCEPT && phase == Phase.SEEKING) {
            adaptive = (id & ADAPTIVE_VOICE) != 0;
            if (!adaptive) selectQuality(false);
            deadline = now + LINK_TIMEOUT_MS;
            nextSend = now;
            setPhase(Phase.ACTIVE);
            tick(now);
        } else if (type == POLL && !caller && (phase == Phase.ACCEPTING || phase == Phase.ACTIVE)
                && id > sequence) {
            measuredTurns += id - sequence;
            missedTurns += id - sequence - 1;
            sequence = id;
            deadline = now + LINK_TIMEOUT_MS;
            selectQuality(lowPacket);
            setPhase(Phase.ACTIVE);
            sendVoice(low ? REPLY_LOW : REPLY, id);
            play(bytes, low);
        } else if (type == REPLY && caller && phase == Phase.ACTIVE
                && id > lastReply && id <= sequence && sequence - id <= 1) {
            lastReply = id;
            if (id == sequence) {
                long roundTrip = now - lastPollAt;
                timelyReply = roundTrip <= TIMELY_REPLY_MS;
                roundTripSum += roundTrip;
                replyCount++;
            }
            deadline = now + LINK_TIMEOUT_MS;
            play(bytes, lowPacket);
        }
    }

    private void updateQuality() {
        badTurns = timelyReply ? Math.max(0, badTurns - 1) : Math.min(BAD_TURN_LIMIT, badTurns + 2);
        stableTurns = timelyReply ? Math.min(UPGRADE_TURNS, stableTurns + 1) : 0;
        if (!low && badTurns >= BAD_TURN_LIMIT) selectQuality(true);
        if (low && stableTurns >= UPGRADE_TURNS) selectQuality(false);
    }

    private void selectQuality(boolean newLow) {
        if (newLow != low) {
            State previous = state();
            low = newLow;
            badTurns = stableTurns = 0;
            notifyState(previous);
        }
    }

    private void play(byte[] bytes, boolean packetLow) {
        receivedVoiceBytes += bytes.length - HEADER;
        if (bytes.length > HEADER) wire.play(Arrays.copyOfRange(bytes, HEADER, bytes.length), packetLow);
    }

    private void sendVoice(int type, int id) throws IOException {
        byte[] voice = wire.takeVoice(low);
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

    private void send(int type, int id, byte[] voice) throws IOException {
        byte[] bytes = ByteBuffer.allocate(HEADER + voice.length).putInt(MAGIC)
                .putLong(session).putInt(id).put((byte)type).put(voice).array();
        wire.send(bytes);
    }

    private void setPhase(Phase newPhase) {
        State previous = state();
        phase = newPhase;
        notifyState(previous);
    }

    private void notifyState(State previous) {
        State current = state();
        if (previous != current) wire.stateChanged(current);
    }
}
