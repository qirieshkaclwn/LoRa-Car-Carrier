/* Receive-side audio timing for LoRa Car, GPL-2.0. */
package com.radio.codec2talkie.app;

/** Adjust the next burst's start time without pausing audio already in flight. */
final class PlayoutBuffer {
    private static final int INITIAL_MARGIN_MS = 140;
    private static final int MIN_MARGIN_MS = 80;
    private static final int DUPLEX_PRIME_MS = 700;
    private long startAt = -1;
    private long lastPacketAt = -1;
    private int marginMs = INITIAL_MARGIN_MS;
    private CallLink.VoiceCodec previousCodec;
    private boolean ended;

    void packet(long now, CallLink.VoiceCodec codec, int decodedMs, boolean ptt) {
        if (decodedMs <= 0) return;
        if (!ptt) {
            if (startAt < 0) startAt = now + DUPLEX_PRIME_MS;
            return;
        }

        int slot = CallLink.pttSlotMs(codec);
        int ceiling = codec == CallLink.VoiceCodec.OPUS ? 460 : 380;
        if (codec != previousCodec) {
            marginMs = INITIAL_MARGIN_MS;
        } else if (lastPacketAt >= 0) {
            long late = now - lastPacketAt - slot;
            // Leave headroom for late packets. Ignore long gaps after a lost END.
            if (late <= Math.max(slot, ceiling)) {
                int target = (int) Math.max(MIN_MARGIN_MS, late + 40);
                marginMs = Math.min(ceiling, Math.max(target, marginMs - 10));
            }
        }
        previousCodec = codec;
        lastPacketAt = now;
        ended = false;
        // Codec2 starts with half a slot. A short first packet needs enough
        // lead time to reach the second one, even with zero network jitter.
        if (startAt < 0) {
            int missing = Math.max(0, slot - decodedMs);
            startAt = now + Math.min(ceiling, missing + marginMs);
        }
    }

    boolean ready(long now) {
        return startAt >= 0 && now >= startAt;
    }

    void end(long now) {
        lastPacketAt = -1;
        ended = true;
        // A complete short utterance needs no protection against a late packet.
        if (startAt > now) startAt = now;
    }

    boolean ended() {
        return ended;
    }

    void drained() {
        startAt = -1;
        ended = false;
    }

    void reset() {
        drained();
        lastPacketAt = -1;
        previousCodec = null;
        marginMs = INITIAL_MARGIN_MS;
    }
}
