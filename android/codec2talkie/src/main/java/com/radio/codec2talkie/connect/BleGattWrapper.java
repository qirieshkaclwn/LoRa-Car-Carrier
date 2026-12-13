/* BLE KISS transport derived from Codec2 Talkie, GPL-2.0. */
package com.radio.codec2talkie.connect;

import android.annotation.SuppressLint;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothProfile;
import android.content.Context;
import android.os.Handler;
import android.os.SystemClock;

import com.radio.codec2talkie.app.OtaProtocol;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.UUID;

@SuppressLint("MissingPermission")
public class BleGattWrapper extends BluetoothGattCallback {
    public static final UUID BT_KISS_SERVICE_UUID = UUID.fromString("00000001-ba2a-46c9-ae49-01b0961f68bb");
    private static final UUID TX = UUID.fromString("00000002-ba2a-46c9-ae49-01b0961f68bb");
    private static final UUID RX = UUID.fromString("00000003-ba2a-46c9-ae49-01b0961f68bb");
    private static final UUID CCCD = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");
    private static final int WRITE_TIMEOUT_MS = 3000;
    private int attPayload = 20;
    private int otaPayload = 20;

    public interface OtaListener {
        void onOtaPacket(byte[] packet);
        void onOtaDisconnected();
    }

    private final Context context;
    private Handler callback;
    private final ByteBuffer incoming = ByteBuffer.allocate(2048);
    private final ByteBuffer outgoing = ByteBuffer.allocate(2048);
    private BluetoothGatt gatt;
    private BluetoothDevice lostDevice;
    private BluetoothGattCharacteristic tx;
    private BluetoothGattCharacteristic otaTx;
    private OtaListener otaListener;
    private int otaWriteStatus;
    private boolean ready;
    private boolean sending;
    private long writeStartedAt;
    private boolean otaReboot;

    public BleGattWrapper(Context context, Handler callback) {
        this.context = context;
        this.callback = callback;
    }

    public synchronized void connect(BluetoothDevice device) {
        try {
            gatt = device.connectGatt(context, false, this, BluetoothDevice.TRANSPORT_LE);
        } catch (IllegalStateException | SecurityException unavailable) {
            // Bluetooth may have been disabled while waiting for the next attempt.
            gatt = null;
        }
        if (gatt == null) fail(BleConnectActivity.BT_GATT_CONNECT_FAILURE);
    }

    public synchronized BluetoothDevice lostDevice() {
        return lostDevice;
    }

    public synchronized boolean isReady() {
        return ready;
    }

    public void close() {
        OtaListener listener;
        synchronized (this) {
            ready = false;
            sending = false;
            incoming.clear();
            outgoing.clear();
            BluetoothGatt old = gatt;
            gatt = null;
            tx = null;
            otaTx = null;
            callback = null;
            listener = otaListener;
            otaListener = null;
            notifyAll();
            if (old != null) {
                try {
                    old.disconnect();
                } catch (SecurityException ignored) {}
                try {
                    old.close();
                } catch (SecurityException ignored) {}
            }
        }
        if (listener != null) listener.onOtaDisconnected();
    }

    public synchronized boolean isOtaSupported() {
        return ready && otaTx != null && !otaReboot;
    }

    public synchronized int getOtaMaxPayload() {
        return otaPayload;
    }

    public synchronized boolean beginOta(OtaListener listener) {
        if (!isOtaSupported() || otaListener != null) return false;
        otaListener = listener;
        return true;
    }

    public synchronized void endOta(OtaListener listener, boolean rebooting) {
        if (otaListener == listener) {
            otaReboot = rebooting;
            otaListener = null;
        }
    }

    public synchronized void writeOtaPacket(byte[] packet, boolean withResponse) throws IOException {
        if (packet.length > otaPayload) throw new IOException("Пакет OTA превышает MTU Bluetooth");
        waitForWrite();
        if (otaTx == null || otaListener == null) throw new IOException("BLE OTA недоступно");
        otaTx.setWriteType((withResponse
                || (otaTx.getProperties() & BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) == 0)
                ? BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                : BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE);
        otaTx.setValue(packet);
        otaWriteStatus = BluetoothGatt.GATT_FAILURE;
        sending = gatt.writeCharacteristic(otaTx);
        if (!sending) throw new IOException("Bluetooth отклонил пакет OTA");
        waitForWrite();
        if (otaWriteStatus != BluetoothGatt.GATT_SUCCESS) {
            throw new IOException("Ошибка записи GATT №" + otaWriteStatus);
        }
    }

    private void waitForWrite() throws IOException {
        long deadline = SystemClock.elapsedRealtime() + WRITE_TIMEOUT_MS;
        while (sending && ready) {
            long left = deadline - SystemClock.elapsedRealtime();
            if (left <= 0) {
                // A late callback must not acknowledge a later write.
                fail(BleConnectActivity.BT_GATT_CONNECT_FAILURE);
                throw new IOException("Таймаут записи GATT");
            }
            try {
                wait(left);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IOException("Запись прервана", interrupted);
            }
        }
        if (!ready || gatt == null) throw new IOException("Плата отключилась");
    }

    public synchronized int read(byte[] data) throws IOException {
        if (sending && otaListener == null && SystemClock.elapsedRealtime() - writeStartedAt >= WRITE_TIMEOUT_MS) {
            fail(BleConnectActivity.BT_GATT_CONNECT_FAILURE);
        }
        if (!ready) throw new IOException("BLE disconnected");
        incoming.flip();
        int count = Math.min(data.length, incoming.remaining());
        incoming.get(data, 0, count);
        incoming.compact();
        return count;
    }

    public synchronized int write(byte[] data) throws IOException {
        if (!ready) throw new IOException("BLE disconnected");
        if (data.length > outgoing.remaining()) {
            fail(BleConnectActivity.BT_GATT_CONNECT_FAILURE);
            throw new IOException("BLE TX queue full");
        }
        outgoing.put(data);
        if (!sending && !writeNext()) {
            fail(BleConnectActivity.BT_GATT_CONNECT_FAILURE);
            throw new IOException("BLE write rejected");
        }
        return data.length;
    }

    private boolean writeNext() {
        outgoing.flip();
        int count = Math.min(outgoing.remaining(), attPayload);
        if (count == 0) {
            outgoing.compact();
            return true;
        }
        byte[] chunk = new byte[count];
        outgoing.get(chunk);
        outgoing.compact();
        tx.setWriteType((tx.getProperties() & BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0
                ? BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                : BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT);
        tx.setValue(chunk);
        writeStartedAt = SystemClock.elapsedRealtime();
        sending = gatt != null && gatt.writeCharacteristic(tx);
        return sending;
    }

    private void fail(int reason) {
        Handler target = callback;
        if (ready && otaListener == null && !otaReboot) lostDevice = gatt.getDevice();
        close();
        if (target != null) target.obtainMessage(reason, this).sendToTarget();
    }

    @Override
    public synchronized void onConnectionStateChange(BluetoothGatt link, int status, int state) {
        if (gatt != link) return;
        if (status == BluetoothGatt.GATT_SUCCESS && state == BluetoothProfile.STATE_CONNECTED) {
            link.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH);
            if (!link.requestMtu(512)) discover(link);
        } else if (state == BluetoothProfile.STATE_DISCONNECTED || status != BluetoothGatt.GATT_SUCCESS) {
            fail(BleConnectActivity.BT_GATT_CONNECT_FAILURE);
        }
    }

    @Override
    public synchronized void onMtuChanged(BluetoothGatt link, int mtu, int status) {
        if (gatt != link || tx != null) return;
        if (status == BluetoothGatt.GATT_SUCCESS) {
            attPayload = Math.max(20, Math.min(182, mtu - 3));
            otaPayload = Math.max(20, Math.min(504, mtu - 3));
        }
        discover(link);
    }

    private void discover(BluetoothGatt link) {
        if (!link.discoverServices()) fail(BleConnectActivity.BT_SERVICES_DISCOVER_FAILURE);
    }

    @Override
    public synchronized void onServicesDiscovered(BluetoothGatt link, int status) {
        if (gatt != link) return;
        if (status != BluetoothGatt.GATT_SUCCESS) {
            fail(BleConnectActivity.BT_SERVICES_DISCOVER_FAILURE);
            return;
        }
        BluetoothGattService service = link.getService(BT_KISS_SERVICE_UUID);
        if (service == null) {
            fail(BleConnectActivity.BT_UNSUPPORTED_CHARACTERISTICS);
            return;
        }
        BluetoothGattCharacteristic rx = service.getCharacteristic(RX);
        tx = service.getCharacteristic(TX);
        otaTx = service.getCharacteristic(OtaProtocol.OTA_CHARACTERISTIC_UUID);
        BluetoothGattDescriptor descriptor = rx == null ? null : rx.getDescriptor(CCCD);
        int writable = BluetoothGattCharacteristic.PROPERTY_WRITE
                | BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE;
        if (tx == null || (tx.getProperties() & writable) == 0
                || descriptor == null || !link.setCharacteristicNotification(rx, true)) {
            fail(BleConnectActivity.BT_UNSUPPORTED_CHARACTERISTICS);
            return;
        }
        descriptor.setValue(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);
        if (!link.writeDescriptor(descriptor)) fail(BleConnectActivity.BT_SERVICES_DISCOVER_FAILURE);
    }

    @Override
    public synchronized void onDescriptorWrite(BluetoothGatt link, BluetoothGattDescriptor descriptor, int status) {
        if (gatt != link || !CCCD.equals(descriptor.getUuid())) return;
        UUID charUuid = descriptor.getCharacteristic().getUuid();
        if (RX.equals(charUuid)) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                fail(BleConnectActivity.BT_SERVICES_DISCOVER_FAILURE);
                return;
            }
            if (otaTx != null) {
                BluetoothGattDescriptor otaDesc = otaTx.getDescriptor(CCCD);
                if (otaDesc != null && link.setCharacteristicNotification(otaTx, true)) {
                    otaDesc.setValue(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);
                    if (link.writeDescriptor(otaDesc)) return;
                }
                otaTx = null;
            }
        } else if (!OtaProtocol.OTA_CHARACTERISTIC_UUID.equals(charUuid)) {
            return;
        } else if (status != BluetoothGatt.GATT_SUCCESS) {
            otaTx = null;
        }
        ready = true;
        if (callback != null) {
            callback.obtainMessage(BleConnectActivity.BT_SERVICES_DISCOVERED, this).sendToTarget();
            callback = null;
        }
    }

    @Override
    public synchronized void onCharacteristicWrite(BluetoothGatt link, BluetoothGattCharacteristic characteristic, int status) {
        if (gatt != link) return;
        if (OtaProtocol.OTA_CHARACTERISTIC_UUID.equals(characteristic.getUuid())) {
            otaWriteStatus = status;
            sending = false;
            notifyAll();
            if (!writeNext()) fail(BleConnectActivity.BT_GATT_CONNECT_FAILURE);
            return;
        }
        if (!TX.equals(characteristic.getUuid())) return;
        sending = false;
        notifyAll();
        if (status != BluetoothGatt.GATT_SUCCESS || !writeNext()) {
            fail(BleConnectActivity.BT_GATT_CONNECT_FAILURE);
        }
    }

    @Override
    public void onCharacteristicChanged(BluetoothGatt link, BluetoothGattCharacteristic characteristic) {
        receive(link, characteristic, characteristic.getValue());
    }

    @Override
    public void onCharacteristicChanged(BluetoothGatt link, BluetoothGattCharacteristic characteristic, byte[] value) {
        receive(link, characteristic, value);
    }

    private void receive(BluetoothGatt link, BluetoothGattCharacteristic characteristic, byte[] value) {
        if (value == null) return;
        OtaListener listener = null;
        synchronized (this) {
            if (gatt != link) return;
            if (OtaProtocol.OTA_CHARACTERISTIC_UUID.equals(characteristic.getUuid())) {
                listener = otaListener;
            } else if (RX.equals(characteristic.getUuid())) {
                if (incoming.remaining() < value.length) incoming.clear();
                if (incoming.remaining() >= value.length) incoming.put(value);
                return;
            }
        }
        if (listener != null) listener.onOtaPacket(value.clone());
    }
}
