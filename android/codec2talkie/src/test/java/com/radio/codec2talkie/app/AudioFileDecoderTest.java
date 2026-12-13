package com.radio.codec2talkie.app;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

public class AudioFileDecoderTest {
    @Test
    public void resamplesMusicWithoutFoldingAboveBandTonesIntoSpeech() {
        for (int rate : new int[]{44100, 48000}) {
            short[] voice = AudioFileDecoder.resample(tone(rate, 1000), rate, 8000);
            short[] aboveBand = AudioFileDecoder.resample(tone(rate, 9000), rate, 8000);
            assertEquals(8000, voice.length);
            assertTrue(power(voice) > 50_000_000);
            assertTrue(power(aboveBand) < power(voice) / 1000);
        }
    }

    @Test
    public void decodesPcmWavFilesTo8kMono() throws Exception {
        File wav = File.createTempFile("loracar-tts-", ".wav");
        try {
            int rate = 16000;
            short[] source = tone(rate, 1000);
            ByteBuffer data = ByteBuffer.allocate(44 + source.length * 2).order(ByteOrder.LITTLE_ENDIAN);
            data.put(new byte[]{'R', 'I', 'F', 'F'}).putInt(36 + source.length * 2)
                    .put(new byte[]{'W', 'A', 'V', 'E', 'f', 'm', 't', ' '}).putInt(16)
                    .putShort((short) 1).putShort((short) 1).putInt(rate).putInt(rate * 2)
                    .putShort((short) 2).putShort((short) 16)
                    .put(new byte[]{'d', 'a', 't', 'a'}).putInt(source.length * 2);
            for (short sample : source) data.putShort(sample);
            try (FileOutputStream out = new FileOutputStream(wav)) {
                out.write(data.array());
            }
            short[] decoded = AudioFileDecoder.decodePcmWav(wav);
            assertNotNull(decoded);
            assertEquals(8000, decoded.length);
            assertTrue(power(decoded) > 50_000_000);
        } finally {
            wav.delete();
        }
    }

    private static short[] tone(int rate, int frequency) {
        short[] samples = new short[rate];
        for (int i = 0; i < samples.length; i++) {
            samples[i] = (short) (12000 * Math.sin(2 * Math.PI * frequency * i / rate));
        }
        return samples;
    }

    private static double power(short[] samples) {
        long sum = 0;
        for (int i = 64; i < samples.length - 64; i++) sum += (long) samples[i] * samples[i];
        return (double) sum / (samples.length - 128);
    }
}
