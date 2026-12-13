package com.radio.codec2talkie.app;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

public class PacketTestTest {
    @Test
    public void distinguishesLossDuplicatesAndReordering() {
        PacketTest test = new PacketTest();
        test.receive(1);
        test.receive(3);
        test.receive(6);
        assertEquals(3, test.missing());
        test.receive(3);
        test.receive(2);
        test.receive(5);
        assertEquals(5, test.received);
        assertEquals(1, test.duplicates);
        assertEquals(2, test.outOfOrder);
        assertEquals(1, test.missing());
        PacketTest joinedLate = new PacketTest();
        joinedLate.startAt(4);
        joinedLate.receive(4);
        joinedLate.receive(3);
        assertEquals(0, joinedLate.missing());
        assertEquals(0, joinedLate.duplicates);
        assertEquals(1, joinedLate.received);
    }
}
