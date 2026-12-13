package com.radio.codec2talkie.tools;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.Arrays;

public class DspTest {
    @Test
    public void clampsBandpassFilterOvershootWithoutInt16Wraparound() {
        Dsp dsp = new Dsp(16000, 120, 3200);
        short[] samples = new short[640];
        Arrays.fill(samples, 0, 160, Short.MAX_VALUE);
        Arrays.fill(samples, 160, 320, Short.MIN_VALUE);
        Arrays.fill(samples, 320, 480, Short.MAX_VALUE);
        Arrays.fill(samples, 480, 640, Short.MIN_VALUE);

        dsp.audioFilterBandpass(samples, samples.length);

        assertTrue(samples[1] > 0);
        assertTrue(samples[161] < 0);
    }

    @Test
    public void decimates16kTo8kWithoutAboveBandAliasing() {
        Dsp dsp = new Dsp(16000, 120, 3200);
        short[] passIn = tone(16000, 1000, 3200);
        short[] stopIn = tone(16000, 6000, 3200);
        short[] passOut = new short[1600];
        short[] stopOut = new short[1600];

        dsp.downSamplePcm(passIn, passOut, 16000, 8000);
        new Dsp(16000, 120, 3200).downSamplePcm(stopIn, stopOut, 16000, 8000);

        assertEquals(1600, passOut.length);
        assertTrue(power(passOut) > 40_000_000);
        assertTrue(power(stopOut) < power(passOut) / 200);
    }

    @Test
    public void levelsQuietSpeechWithoutBoostingSilence() {
        Dsp dsp = new Dsp(16000, 120, 3200);
        short[] silence = new short[160];
        Arrays.fill(silence, (short) 20);
        dsp.levelSpeech(silence);
        assertTrue(Math.abs(silence[0]) <= 30);

        short[] quiet = tone(8000, 500, 160);
        for (int i = 0; i < quiet.length; i++) quiet[i] /= 20;
        for (int step = 0; step < 10; step++) {
            short[] block = quiet.clone();
            dsp.levelSpeech(block);
            if (step == 9) assertTrue(power(block) > power(quiet) * 4);
        }
    }

    private static short[] tone(int rate, int hz, int len) {
        short[] out = new short[len];
        for (int i = 0; i < len; i++) {
            out[i] = (short) (12000 * Math.sin(2 * Math.PI * hz * i / rate));
        }
        return out;
    }

    private static double power(short[] samples) {
        long sum = 0;
        for (int i = 32; i < samples.length - 32; i++) sum += (long) samples[i] * samples[i];
        return (double) sum / Math.max(1, samples.length - 64);
    }
}
