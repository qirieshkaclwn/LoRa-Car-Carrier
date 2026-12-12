package com.radio.codec2talkie.app;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;

import org.junit.Test;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

public class CallLinkTest {
    private static final class Peer implements CallLink.Wire {
        final ArrayDeque<byte[]> outbox = new ArrayDeque<>();
        final List<CallLink.State> states = new ArrayList<>();
        final List<byte[]> played = new ArrayList<>();
        byte[] voice = new byte[0];

        @Override public void send(byte[] packet) {
            outbox.add(packet.clone());
        }

        @Override public void play(byte[] voice) {
            played.add(voice.clone());
        }

        @Override public byte[] takeVoice() {
            return voice;
        }

        @Override public void stateChanged(CallLink.State state) {
            states.add(state);
        }
    }

    @Test
    public void verifiesIncomingCallerAndExchangesVoiceBothWays() throws Exception {
        Peer callerWire = new Peer();
        Peer calleeWire = new Peer();
        CallLink caller = new CallLink(callerWire);
        CallLink callee = new CallLink(calleeWire);
        long now = 10_000;

        caller.primary(now, 0x123456789abcdefL);
        callee.receive(callerWire.outbox.removeFirst(), ++now);
        caller.receive(calleeWire.outbox.removeFirst(), ++now);
        callee.receive(callerWire.outbox.removeFirst(), ++now);
        assertEquals(CallLink.State.INCOMING, callee.state());

        callee.primary(++now, 0);
        caller.receive(calleeWire.outbox.removeFirst(), ++now);
        assertEquals(CallLink.State.ACTIVE, caller.state());
        assertEquals(CallLink.State.ACCEPTING, callee.state());

        callerWire.outbox.clear();
        callerWire.voice = new byte[]{11, 12};
        caller.tick(now + 520);
        byte[] poll = callerWire.outbox.removeFirst();
        calleeWire.voice = new byte[]{21, 22};
        callee.receive(poll, ++now);
        assertEquals(CallLink.State.ACTIVE, callee.state());
        assertArrayEquals(new byte[]{11, 12}, calleeWire.played.get(0));

        byte[] reply = calleeWire.outbox.removeFirst();
        caller.receive(reply, ++now);
        assertArrayEquals(new byte[]{21, 22}, callerWire.played.get(0));
    }

    @Test
    public void callerEndPacketCompletesTheCall() throws Exception {
        Peer callerWire = new Peer();
        Peer calleeWire = new Peer();
        CallLink caller = new CallLink(callerWire);
        CallLink callee = new CallLink(calleeWire);
        long now = 20_000;

        caller.primary(now, 777);
        callee.receive(callerWire.outbox.removeFirst(), ++now);
        caller.receive(calleeWire.outbox.removeFirst(), ++now);
        callee.receive(callerWire.outbox.removeFirst(), ++now);
        callee.primary(++now, 0);
        caller.receive(calleeWire.outbox.removeFirst(), ++now);
        assertEquals(CallLink.State.ACTIVE, caller.state());
        callerWire.outbox.clear();

        caller.end();
        assertEquals(CallLink.State.ENDED, caller.state());
        caller.tick(now + 520);
        callee.receive(callerWire.outbox.removeFirst(), now + 521);

        assertEquals(CallLink.State.ENDED, callee.state());
    }
}
