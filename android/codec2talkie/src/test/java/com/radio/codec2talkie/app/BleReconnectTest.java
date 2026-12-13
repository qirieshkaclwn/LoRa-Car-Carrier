package com.radio.codec2talkie.app;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class BleReconnectTest {
    @Test public void startsImmediatelyThenBacksOffEvenOnInstantFailures() {
        BleReconnect retry = new BleReconnect(5000, CallLink.State.IDLE);
        long now = 5000;
        int attempt = 0;
        for (int expected : new int[]{0, 1000, 2000, 4000, 8000, 8000, 8000, 8000, 8000}) {
            assertEquals(expected, retry.nextDelay(now));
            assertEquals(++attempt, retry.attempt());
            now += expected;
        }
        assertEquals(-1, retry.nextDelay(now));
        assertEquals(attempt, retry.attempt());
    }

    @Test public void stalledGattDiscoveryCannotExtendTheDeadline() {
        BleReconnect retry = new BleReconnect(1000, CallLink.State.PTT_READY);
        long now = 1000;
        for (int i = 0; i < 5; i++) {
            int delay = retry.nextDelay(now);
            assertTrue(delay >= 0);
            now += delay;
            assertTrue(retry.timeout(now) <= 8000);
            now += retry.timeout(now);
        }
        assertEquals(56000, now);
        assertEquals(-1, retry.nextDelay(now));
        assertEquals(0, retry.timeout(now + 5000));
    }

    @Test public void aLateHandlerGetsOnlyTheRemainingTime() {
        BleReconnect retry = new BleReconnect(10, CallLink.State.IDLE);
        assertEquals(0, retry.nextDelay(10));
        assertEquals(200, retry.timeout(54810));
        assertEquals(-1, retry.nextDelay(54810));
    }

    @Test public void onlyPttReturnsToListening() {
        for (CallLink.State state : CallLink.State.values()) {
            BleReconnect retry = new BleReconnect(1, state);
            switch (state) {
                case PTT_READY:
                case PTT_RECEIVING:
                case PTT_TALKING:
                    assertTrue(retry.rejoinPtt);
                    break;
                default:
                    assertFalse(retry.rejoinPtt);
            }
        }
    }
}
