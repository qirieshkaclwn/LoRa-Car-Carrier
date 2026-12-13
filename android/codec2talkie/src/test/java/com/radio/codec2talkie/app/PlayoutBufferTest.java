package com.radio.codec2talkie.app;

import static com.radio.codec2talkie.app.CallLink.VoiceCodec.*;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class PlayoutBufferTest {
    private final PlayoutBuffer buffer = new PlayoutBuffer();

    private void startsAt(long expected) {
        assertFalse(buffer.ready(expected - 1));
        assertTrue(buffer.ready(expected));
    }

    @Test public void stableOpusLowersTheNextBurstDelayWithoutInterruptingPlayback() {
        for (int i = 0; i < 9; i++) buffer.packet(i * 240, OPUS, 240, true);
        startsAt(140);
        buffer.end(2050);
        buffer.drained();
        assertFalse(buffer.ready(3000));
        buffer.packet(3000, OPUS, 240, true);
        startsAt(3080);
    }

    @Test public void latePacketsIncreaseMarginAndAChangeOfCodecResetsIt() {
        buffer.packet(0, OPUS_HQ, 120, true);
        buffer.packet(350, OPUS_HQ, 120, true);
        startsAt(140);
        buffer.end(390);
        buffer.drained();
        buffer.packet(1000, OPUS_HQ, 120, true);
        startsAt(1270);
        buffer.end(1400);
        buffer.drained();
        buffer.packet(2000, OPUS, 240, true);
        startsAt(2140);
    }

    @Test public void firstPacketCoversTheNextSlotWithoutExceedingTheOldDelay() {
        buffer.packet(0, HIGH, 180, true);
        startsAt(320);
        buffer.reset();
        buffer.packet(0, NORMAL, 280, true);
        startsAt(380);
        buffer.reset();
        buffer.packet(0, OPUS, 180, true);
        startsAt(200);
    }

    @Test public void shortPhrasePlaysAsSoonAsEndArrives() {
        buffer.packet(20, OPUS, 60, true);
        buffer.end(20);
        startsAt(20);
        assertTrue(buffer.ended());
        buffer.drained();
        buffer.packet(60, OPUS, 0, true);
        assertFalse(buffer.ready(500));
    }

    @Test public void missingEndAndLongSilenceDoNotInflateTheNextDelay() {
        buffer.packet(0, OPUS_HQ, 120, true);
        buffer.drained();
        buffer.packet(5000, OPUS_HQ, 120, true);
        startsAt(5140);
        assertFalse(buffer.ended());
    }

    @Test public void duplexKeepsOriginalTiming() {
        buffer.packet(200, NORMAL, 680, false);
        buffer.packet(800, MEDIUM, 720, false);
        startsAt(900);
    }
}
