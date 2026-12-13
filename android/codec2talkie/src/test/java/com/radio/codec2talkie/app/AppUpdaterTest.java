package com.radio.codec2talkie.app;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.fail;

import org.junit.Test;

import java.io.IOException;

public class AppUpdaterTest {
    @Test
    public void parsesValidReleaseManifest() throws Exception {
        String json = "{\n"
                + "  \"versionCode\": 25,\n"
                + "  \"versionName\": \"6.1.0\",\n"
                + "  \"commit\": \"abc1234\",\n"
                + "  \"apkName\": \"LoRa-Car-6.1.0.apk\",\n"
                + "  \"apkUrl\": \"https://github.com/qirieshkaclwn/LoRa-Car-Carrier/releases/download/v6.1.0/LoRa-Car-6.1.0.apk\",\n"
                + "  \"apkSha256\": \"DEADBEEF\"\n"
                + "}";
        AppUpdater.ReleaseInfo info = AppUpdater.parseReleaseJson(json);
        assertEquals(25, info.versionCode);
        assertEquals("6.1.0", info.versionName);
        assertEquals("abc1234", info.commit);
        assertEquals("deadbeef", info.apkSha256);
    }

    @Test
    public void rejectsNonHttpsOrBrokenManifest() {
        try {
            AppUpdater.parseReleaseJson("{\"versionCode\":25,\"versionName\":\"6.1.0\",\"apkUrl\":\"http://evil/a.apk\"}");
            fail("Expected insecure URL to fail");
        } catch (IOException expected) {
            // Expected.
        }
    }
}
