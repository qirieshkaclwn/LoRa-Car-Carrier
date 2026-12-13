/* LoRa Car OTA transfer, GPL-2.0. */
package com.radio.codec2talkie.app;

import com.radio.codec2talkie.connect.BleGattWrapper;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.concurrent.TimeUnit;

/** One transfer. Only the worker writes to GATT, callbacks wake it on board events. */
final class OtaTransfer implements BleGattWrapper.OtaListener {
    interface Writer {
        void write(byte[] packet, boolean withResponse) throws IOException;
    }

    interface Progress {
        void update(int written, int total);
    }

    private final ArrayDeque<OtaProtocol.Event> events = new ArrayDeque<>();
    private boolean cancelled;
    private volatile boolean disconnected;

    synchronized void cancel() {
        cancelled = true;
        notifyAll();
    }

    @Override public synchronized void onOtaPacket(byte[] packet) {
        OtaProtocol.Event event = OtaProtocol.decodeEvent(packet);
        if (event != null) {
            events.addLast(event);
            notifyAll();
        }
    }

    @Override public synchronized void onOtaDisconnected() {
        disconnected = true;
        notifyAll();
    }

    void send(byte[] image, String expectedHash, int maxPayload, Writer writer, Progress progress)
            throws IOException {
        int step = OtaProtocol.chunkPayloadSize(maxPayload);
        if (step == 0) throw new IOException("Слишком маленький MTU Bluetooth для OTA");
        byte[] digest = OtaProtocol.verifyImage(image, expectedHash);
        checkActive();
        try {
            writer.write(OtaProtocol.encodeBegin(image.length, digest), true);
            await(OtaProtocol.EV_READY, 6000);
            progress.update(0, image.length);
            int sent = 0;
            int acked = 0;
            while (acked < image.length) {
                while (sent < image.length && sent - acked < OtaProtocol.FLOW_WINDOW_BYTES) {
                    checkActive();
                    int length = Math.min(step, image.length - sent);
                    writer.write(OtaProtocol.encodeChunk(sent, image, sent, length), false);
                    sent += length;
                }
                long written = await(OtaProtocol.EV_PROGRESS, 6000);
                if (written <= acked || written > sent) {
                    throw new IOException("Плата подтвердила неверное число байтов");
                }
                acked = (int) written;
                progress.update(acked, image.length);
            }
            checkActive();
            writer.write(OtaProtocol.encodeEnd(image.length, digest), true);
            if (await(OtaProtocol.EV_DONE, 12000) != image.length) {
                throw new IOException("Плата не подтвердила запись всего образа");
            }
        } catch (IOException | RuntimeException error) {
            // BEGIN may already be on the board even when READY was lost.
            if (!disconnected) {
                try {
                    writer.write(OtaProtocol.encodeAbort(), true);
                } catch (IOException | RuntimeException ignored) {
                    // A disconnected board also aborts the transfer locally.
                }
            }
            throw error;
        }
    }

    private synchronized void checkActive() throws IOException {
        if (cancelled) throw new IOException("Отменено");
        if (disconnected) throw new IOException("Плата отключилась");
        if (!events.isEmpty() && events.getFirst().code == OtaProtocol.EV_ERROR) {
            throw boardError(events.removeFirst());
        }
    }

    private static IOException boardError(OtaProtocol.Event event) {
        return new IOException("Ошибка OTA платы №" + event.value);
    }

    private synchronized long await(byte expected, int timeoutMs) throws IOException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        while (events.isEmpty()) {
            checkActive();
            long left = deadline - System.nanoTime();
            if (left <= 0) throw new IOException("Таймаут ответа платы");
            try {
                TimeUnit.NANOSECONDS.timedWait(this, left);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IOException("Прервано", interrupted);
            }
        }
        OtaProtocol.Event event = events.removeFirst();
        if (event.code == OtaProtocol.EV_ERROR) throw boardError(event);
        if (event.code != expected) throw new IOException("Неожиданный ответ платы");
        return event.value;
    }
}
