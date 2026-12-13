/* Short-term measurements for automatic bandwidth selection, GPL-2.0. */
package com.radio.codec2talkie.app;

import java.util.Arrays;

/** One peer, one bandwidth. Independent of the periodic UI statistics. */
final class RadioQuality {
    private static final int MAX_AGE_MS = 10_000;
    private static final int REPORT_MAX_AGE_MS = 500;
    private static final int SIGNAL_WINDOW = 5;
    private static final int TURN_WINDOW = 10;

    static final class Signal {
        final int rssi;
        final int snr;
        final long at;

        Signal(int rssi, int snr, long at) {
            this.rssi = rssi;
            this.snr = snr;
            this.at = at;
        }
    }

    private final Signal[] samples = new Signal[SIGNAL_WINDOW];
    private int nextSample;
    private final long[] turns = new long[TURN_WINDOW];
    private int nextTurn;
    private int count;
    private int lost;

    void reset() {
        Arrays.fill(samples, null);
        nextSample = nextTurn = count = lost = 0;
    }

    void sample(Signal signal, long now) {
        if (signal == null || signal.rssi >= 0 || now - signal.at > REPORT_MAX_AGE_MS) return;
        samples[nextSample] = signal;
        nextSample = (nextSample + 1) % SIGNAL_WINDOW;
    }

    void turn(boolean received, long now) {
        turns[nextTurn] = now;
        nextTurn = (nextTurn + 1) % TURN_WINDOW;
        count = Math.min(TURN_WINDOW, count + 1);
        lost = ((lost << 1) | (received ? 0 : 1)) & ((1 << TURN_WINDOW) - 1);
    }

    void receivedAfter(int missing, long now) {
        // Sequence numbers are supplied by the peer. Bound the work even on a huge jump.
        for (int i = 0; i < Math.min(missing, TURN_WINDOW - 1); i++) turn(false, now);
        turn(true, now);
    }

    private int recentTurns(long now) {
        int n = 0;
        while (n < count && now - turns[(nextTurn + TURN_WINDOW - n - 1) % TURN_WINDOW] <= MAX_AGE_MS) n++;
        return n;
    }

    private int losses(int n) {
        return Integer.bitCount(lost & ((1 << n) - 1));
    }

    boolean canUpgrade(int rssi, int snr, long now) {
        return losses(recentTurns(now)) == 0 && signalMeets(rssi, snr, now, true);
    }

    boolean refuseUpgrade(int weakRssi, int weakSnr, long now) {
        // The other direction may be worse than the initiator's. Lack of local
        // readings alone must not prevent a v8 peer from negotiating a band.
        return losses(recentTurns(now)) > 0 || signalMeets(weakRssi, weakSnr, now, false);
    }

    boolean shouldDowngrade(int rssi, int snr, long now) {
        int n = recentTurns(now);
        // Two losses in at most ten slots, or two consecutive missed duplex replies.
        return (n >= 5 && losses(n) >= 2) || (n >= 2 && (lost & 3) == 3)
                || signalMeets(rssi, snr, now, false);
    }

    private boolean signalMeets(int rssi, int snr, long now, boolean upgrade) {
        int n = 0, sumRssi = 0, sumSnr = 0;
        int minRssi = Integer.MAX_VALUE, maxRssi = Integer.MIN_VALUE;
        int minSnr = Integer.MAX_VALUE, maxSnr = Integer.MIN_VALUE;
        for (Signal sample : samples) {
            if (sample == null || now - sample.at > MAX_AGE_MS) continue;
            n++;
            sumRssi += sample.rssi;
            sumSnr += sample.snr;
            minRssi = Math.min(minRssi, sample.rssi);
            maxRssi = Math.max(maxRssi, sample.rssi);
            minSnr = Math.min(minSnr, sample.snr);
            maxSnr = Math.max(maxSnr, sample.snr);
        }
        if (n < 3) return false;
        // Trim one high and one low reading on each axis. With three samples this is the median.
        sumRssi -= minRssi + maxRssi;
        sumSnr -= minSnr + maxSnr;
        return upgrade ? sumRssi >= (n - 2) * rssi && sumSnr >= (n - 2) * snr
                : sumRssi <= (n - 2) * rssi || sumSnr <= (n - 2) * snr;
    }
}
