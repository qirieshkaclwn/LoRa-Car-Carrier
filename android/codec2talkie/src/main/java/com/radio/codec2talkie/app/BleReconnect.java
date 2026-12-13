/* Retry policy for one unexpected BLE disconnection, GPL-2.0. */
package com.radio.codec2talkie.app;

final class BleReconnect {
    // Leave time before the board's 60 second idle sleep. Include discovery
    // and CCCD writes in each timeout, even when Android never calls back.
    private static final int BUDGET_MS = 55_000;
    private static final int ATTEMPT_MS = 8_000;
    private static final int[] DELAYS_MS = {0, 1000, 2000, 4000, 8000};

    private final long deadline;
    final boolean rejoinPtt;
    private int attempt;

    BleReconnect(long now, CallLink.State previous) {
        deadline = now + BUDGET_MS;
        // Rejoining a PTT channel only enables reception. Duplex would
        // transmit the microphone automatically, so leave it to the user.
        rejoinPtt = previous.isPtt();
    }

    int nextDelay(long now) {
        int delay = DELAYS_MS[Math.min(attempt, DELAYS_MS.length - 1)];
        if (now + delay >= deadline) return -1;
        attempt++;
        return delay;
    }

    int attempt() {
        return attempt;
    }

    long timeout(long now) {
        return Math.max(0, Math.min(deadline - now, ATTEMPT_MS));
    }
}
