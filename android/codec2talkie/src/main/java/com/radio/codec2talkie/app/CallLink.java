/* LoRa Car call protocol over BLE KISS, GPL-2.0. */
package com.radio.codec2talkie.app;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.security.SecureRandom;
import java.util.Arrays;

/** The caller allocates every on-air turn. The callee only sends in response to a packet. */
public final class CallLink {
    public enum State { IDLE, DIALING, VERIFYING, INCOMING, ACCEPTING, ACTIVE, ENDED, UNANSWERED, LOST }

    interface Wire {
        void send(byte[] packet) throws IOException;
        void play(byte[] voice);
        byte[] takeVoice();
        void stateChanged(State state);
    }

    private static final int MAGIC = 0x4c524302; // LRC v2
    private static final int HEADER = 17;
    private static final int INVITE = 1, ACCEPT = 2, END = 3, POLL = 4, REPLY = 5, CHALLENGE = 6, PROOF = 7;
    private static final int SLOT_MS = 520;
    private static final int INVITE_MS = 1100;
    private static final int RING_MS = 30_000;
    private static final int LINK_TIMEOUT_MS = 4500;
    static final int MAX_VOICE = 52;
    private static final byte[] EMPTY = new byte[0];

    private final Wire wire;
    private State state = State.IDLE;
    private final SecureRandom random = new SecureRandom();
    private long session;
    private byte[] challenge;
    private boolean answerOnProof;
    private int sequence;
    private boolean caller;
    private long nextSend;
    private long deadline;
    private long endedSession;
    private int endRetries;

    CallLink(Wire wire) {
        this.wire = wire;
    }

    State state() {
        return state;
    }

    void primary(long now, long newSession) throws IOException {
        switch (state) {
            case IDLE:
            case ENDED:
            case UNANSWERED:
            case LOST:
                session = newSession == 0 ? 1 : newSession;
                endedSession = 0;
                endRetries = 0;
                caller = true;
                sequence = 0;
                deadline = now + RING_MS;
                nextSend = now;
                setState(State.DIALING);
                tick(now);
                break;
            case INCOMING:
                accept(now);
                break;
            case DIALING:
            case VERIFYING:
            case ACCEPTING:
            case ACTIVE:
                end();
                break;
        }
    }

    void end() throws IOException {
        switch (state) {
            case DIALING:
            case VERIFYING:
            case INCOMING:
            case ACCEPTING:
            case ACTIVE:
                endedSession = session;
                // The active callee waits for the caller's next poll before sending END.
                if (state == State.ACTIVE) {
                    if (caller) endRetries = 2;
                } else {
                    send(END, sequence, EMPTY);
                }
                setState(State.ENDED);
                break;
            default:
                break;
        }
    }

    void tick(long now) throws IOException {
        switch (state) {
            case DIALING:
                if (now >= deadline) {
                    endedSession = session;
                    setState(State.UNANSWERED);
                } else if (now >= nextSend) {
                    send(INVITE, 0, EMPTY);
                    nextSend = now + INVITE_MS + random.nextInt(300);
                }
                break;
            case VERIFYING:
                if (now >= deadline) setState(State.IDLE);
                break;
            case INCOMING:
            case ACCEPTING:
                if (now >= deadline) {
                    endedSession = session;
                    setState(State.UNANSWERED);
                }
                break;
            case ACTIVE:
                if (now >= deadline) {
                    endedSession = session;
                    setState(State.LOST);
                } else if (caller && now >= nextSend) {
                    sequence++;
                    send(POLL, sequence, wire.takeVoice());
                    nextSend = now + SLOT_MS;
                }
                break;
            case ENDED:
                if (endRetries > 0 && now >= nextSend) {
                    send(END, sequence, EMPTY);
                    endRetries--;
                    nextSend = now + SLOT_MS;
                }
                break;
            default:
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
        if (token == 0 || type < INVITE || type > PROOF) return;
        int size = bytes.length - HEADER;
        if (type == CHALLENGE || type == PROOF) {
            if (size != 16) return;
        } else if (type != POLL && type != REPLY && size != 0) {
            return;
        }

        if (type == INVITE) {
            if (token == endedSession) {
                if (session == token) send(END, 0, EMPTY);
                return;
            }
            if (state == State.DIALING && token != session && token < session) {
                verifyCaller(token, now, true);
            } else if (state == State.VERIFYING && token == session) {
                send(CHALLENGE, 0, challenge);
            } else if (state == State.ACCEPTING && token == session) {
                send(ACCEPT, 0, EMPTY);
            } else if (state == State.IDLE || state == State.ENDED
                    || state == State.LOST || state == State.UNANSWERED) {
                verifyCaller(token, now, false);
            }
            return;
        }
        if (token != session) return;

        if (type == CHALLENGE && caller && state == State.DIALING) {
            send(PROOF, 0, Arrays.copyOfRange(bytes, HEADER, bytes.length));
            return;
        }
        if (type == PROOF && !caller && state == State.VERIFYING
                && Arrays.equals(challenge, Arrays.copyOfRange(bytes, HEADER, bytes.length))) {
            challenge = null;
            if (answerOnProof) {
                accept(now);
            } else {
                deadline = now + RING_MS;
                setState(State.INCOMING);
            }
            return;
        }

        if (type == END && (state == State.DIALING || state == State.VERIFYING
                || state == State.INCOMING || state == State.ACCEPTING || state == State.ACTIVE)) {
            endedSession = session;
            setState(State.ENDED);
            return;
        }
        if (type == ACCEPT && caller && state == State.DIALING) {
            deadline = now + LINK_TIMEOUT_MS;
            nextSend = now;
            setState(State.ACTIVE);
            tick(now);
            return;
        }
        if (type == POLL && !caller) {
            if (endedSession == session) {
                send(END, id, EMPTY);
                return;
            }
            if (state != State.ACCEPTING && state != State.ACTIVE) return;
            if (id - sequence <= 0) return;
            sequence = id;
            deadline = now + LINK_TIMEOUT_MS;
            setState(State.ACTIVE);
            send(REPLY, id, wire.takeVoice());
            play(bytes);
            return;
        }
        if (type == REPLY && caller && state == State.ACTIVE && id == sequence) {
            deadline = now + LINK_TIMEOUT_MS;
            if (lastPlayedReply != id) {
                lastPlayedReply = id;
                play(bytes);
            }
        }
    }

    private int lastPlayedReply = -1;

    private void verifyCaller(long token, long now, boolean answer) throws IOException {
        session = token;
        caller = false;
        sequence = 0;
        answerOnProof = answer;
        challenge = new byte[16];
        random.nextBytes(challenge);
        deadline = now + LINK_TIMEOUT_MS;
        setState(State.VERIFYING);
        send(CHALLENGE, 0, challenge);
    }

    private void accept(long now) throws IOException {
        deadline = now + LINK_TIMEOUT_MS;
        setState(State.ACCEPTING);
        send(ACCEPT, 0, EMPTY);
    }

    private void play(byte[] bytes) {
        if (bytes.length > HEADER) wire.play(Arrays.copyOfRange(bytes, HEADER, bytes.length));
    }

    private void send(int type, int id, byte[] voice) throws IOException {
        byte[] bytes = ByteBuffer.allocate(HEADER + voice.length).putInt(MAGIC)
                .putLong(session).putInt(id).put((byte)type).put(voice).array();
        wire.send(bytes);
    }

    private void setState(State newState) {
        if (state != newState) {
            state = newState;
            if (newState != State.ACTIVE) lastPlayedReply = -1;
            wire.stateChanged(newState);
        }
    }
}
