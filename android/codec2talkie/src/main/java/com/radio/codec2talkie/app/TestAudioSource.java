/* Local audio used by the LoRa Car link test mode. */
package com.radio.codec2talkie.app;

/** Holds decoded 8 kHz mono PCM selected by the user for the next test channel. */
public final class TestAudioSource {
    private static volatile short[] pcm;
    private static volatile String name;

    private TestAudioSource() {}

    public static boolean hasAudio() {
        short[] current = pcm;
        return current != null && current.length > 0;
    }

    public static String name() {
        String value = name;
        return value == null ? "" : value;
    }

    public static short[] copyPcm() {
        short[] current = pcm;
        return current == null ? null : current.clone();
    }

    public static void set(short[] samples, String displayName) {
        pcm = samples == null ? null : samples.clone();
        name = pcm == null ? null : displayName;
    }

    public static void clear() {
        pcm = null;
        name = null;
    }
}
