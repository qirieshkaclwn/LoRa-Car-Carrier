package com.radio.codec2talkie.app;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class RadioQualityTest {
    private final RadioQuality quality = new RadioQuality();

    private void sample(int rssi, int snr, long now) {
        quality.sample(new RadioQuality.Signal(rssi, snr, now), now);
    }

    @Test public void trimsExtremeReadingsAndRequiresBothUpgradeThresholds() {
        sample(-60, 1000, 0);
        sample(-95, 220, 100);
        sample(-96, 260, 200);
        assertFalse(quality.canUpgrade(-94, 200, 200));
        sample(-94, 200, 300);
        sample(-94, 100, 400);
        assertFalse(quality.canUpgrade(-94, 200, 400));
        sample(-88, 200, 500);
        sample(-88, 200, 550);
        assertTrue(quality.canUpgrade(-94, 200, 550));
        sample(-125, -850, 600);
        assertFalse(quality.shouldDowngrade(-100, -200, 600));
    }

    @Test public void staleReportsAndSamplesAreExcluded() {
        quality.sample(new RadioQuality.Signal(-72, 500, 0), 999);
        sample(-72, 500, 1000);
        sample(-72, 500, 2000);
        assertFalse(quality.canUpgrade(-94, 200, 2000));
        sample(-72, 500, 3000);
        assertTrue(quality.canUpgrade(-94, 200, 3000));
        assertFalse(quality.canUpgrade(-94, 200, 11001));
    }

    @Test public void oneLossBlocksUpgradeUntilItLeavesTheWindow() {
        for (int i = 0; i < 3; i++) sample(-72, 500, 1000);
        quality.receivedAfter(1, 1000);
        for (int i = 0; i < 8; i++) quality.receivedAfter(0, 1000);
        assertFalse(quality.canUpgrade(-94, 200, 1000));
        assertFalse(quality.shouldDowngrade(-100, -200, 1000));
        quality.receivedAfter(0, 1000);
        assertTrue(quality.canUpgrade(-94, 200, 1000));
    }

    @Test public void resetsLossAfterSilenceOrChangeOfPeer() {
        quality.receivedAfter(Integer.MAX_VALUE, 1000);
        assertTrue(quality.shouldDowngrade(-114, -450, 1000));
        assertFalse(quality.shouldDowngrade(-114, -450, 11001));
        quality.turn(false, 12000);
        quality.turn(false, 13000);
        assertTrue(quality.shouldDowngrade(-114, -450, 13000));
        quality.reset();
        assertFalse(quality.shouldDowngrade(-114, -450, 13000));
    }
}
