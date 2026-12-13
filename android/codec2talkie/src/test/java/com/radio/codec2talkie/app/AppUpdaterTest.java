package com.radio.codec2talkie.app;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;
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
    public void otaRequiresChecksumAndHttpsEvenWhenLegacyReleaseHasFirmwareUrl() throws Exception {
        String manifest = "{\"versionCode\":25,\"versionName\":\"6.1.0\","
                + "\"apkUrl\":\"https://example.org/app.apk\","
                + "\"firmwareUrl\":\"https://example.org/full.bin\"}";
        AppUpdater.ReleaseInfo legacy = AppUpdater.parseReleaseJson(manifest);
        assertThrows(IOException.class, () -> AppUpdater.downloadAndVerifyFirmware(null, legacy));
        assertThrows(IOException.class, () -> AppUpdater.parseReleaseJson(manifest.replace(
                "https://example.org/full.bin", "http://example.org/full.bin")));
        String hash = "AB".repeat(32);
        AppUpdater.ReleaseInfo release = AppUpdater.parseReleaseJson(manifest.replace(
                "full.bin\"", "firmware.bin\",\"firmwareSha256\":\"" + hash + "\""));
        assertEquals("https://example.org/firmware.bin", release.firmwareUrl);
        assertEquals("ab".repeat(32), release.firmwareSha256);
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
