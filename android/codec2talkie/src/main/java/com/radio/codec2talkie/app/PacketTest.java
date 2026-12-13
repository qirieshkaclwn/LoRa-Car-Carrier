package com.radio.codec2talkie.app;

import java.util.BitSet;

/** Counts gaps in the observed sequence and removes them if packets arrive late. */
final class PacketTest {
    static final int MAX_SEQUENCE = 4096;
    private final BitSet seen = new BitSet();
    private int firstId = 1;
    private int highest;
    private int gapsInSession;
    int sent;
    int received;
    int duplicates;
    int outOfOrder;

    void startAt(int firstId) {
        this.firstId = firstId;
        highest = firstId - 1;
    }

    void receive(int id) {
        if (id < firstId || id > MAX_SEQUENCE) return;
        if (seen.get(id)) {
            duplicates++;
            return;
        }
        seen.set(id);
        received++;
        if (id < highest) {
            outOfOrder++;
            gapsInSession--;
        } else {
            gapsInSession += id - highest - 1;
            highest = id;
        }
    }

    int missing() {
        return gapsInSession;
    }
}
