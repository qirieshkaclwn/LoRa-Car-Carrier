/* Wireless BLE OTA firmware flasher for ESP32-C3, GPL-2.0. */
package com.radio.codec2talkie.app;

import android.content.Context;

import com.radio.codec2talkie.connect.BleGattWrapper;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/** Loads a verified ESP32-C3 application and streams it over BLE GATT. */
public final class OtaFlasher {
    public interface Listener {
        void onProgress(int writtenBytes, int totalBytes);
        void onSuccess();
        void onError(String message);
    }

    private final Context context;
    private final BleGattWrapper gatt;
    private final Listener listener;
    private final OtaTransfer transfer = new OtaTransfer();

    public OtaFlasher(Context context, BleGattWrapper gatt, Listener listener) {
        this.context = context.getApplicationContext();
        this.gatt = gatt;
        this.listener = listener;
    }

    public void cancel() {
        transfer.cancel();
    }

    public void start() {
        new Thread(this::runFlash, "loracar-ble-ota").start();
    }

    private void runFlash() {
        try {
            if (!gatt.beginOta(transfer)) throw new IOException("Обновление платы недоступно");
            boolean rebooting = false;
            try {
                loadAndFlash();
                rebooting = true;
            } finally {
                gatt.endOta(transfer, rebooting);
            }
        } catch (Exception error) {
            listener.onError(error.getMessage() == null ? "Ошибка OTA" : error.getMessage());
            return;
        }
        listener.onSuccess();
    }

    private void loadAndFlash() throws IOException {
        byte[] image;
        String expected;
        InputStream bundled;
        try {
            bundled = context.getAssets().open("firmware.bin");
        } catch (FileNotFoundException absent) {
            bundled = null;
        }
        if (bundled != null) {
            try (InputStream in = bundled;
                 InputStream hash = context.getAssets().open("firmware.sha256")) {
                image = readAll(in, OtaProtocol.MAX_FIRMWARE_BYTES);
                expected = new String(readAll(hash, 256), StandardCharsets.US_ASCII).trim();
            }
        } else {
            AppUpdater.ReleaseInfo release = AppUpdater.fetchLatest();
            File file = AppUpdater.downloadAndVerifyFirmware(context, release);
            try (InputStream in = new FileInputStream(file)) {
                image = readAll(in, OtaProtocol.MAX_FIRMWARE_BYTES);
            }
            expected = release.firmwareSha256;
        }
        transfer.send(image, expected, gatt.getOtaMaxPayload(), gatt::writeOtaPacket, listener::onProgress);
    }

    private static byte[] readAll(InputStream in, int limit) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[16384];
        int n;
        while ((n = in.read(buf)) >= 0) {
            if (out.size() + n > limit) throw new IOException("Файл прошивки слишком большой");
            out.write(buf, 0, n);
        }
        if (out.size() == 0) throw new IOException("Пустой файл прошивки");
        return out.toByteArray();
    }
}
