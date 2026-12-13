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

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.UUID;

@SuppressLint("MissingPermission")
public class BleGattWrapper extends BluetoothGattCallback {
    public static final UUID BT_KISS_SERVICE_UUID = UUID.fromString("00000001-ba2a-46c9-ae49-01b0961f68bb");
    private static final UUID TX = UUID.fromString("00000002-ba2a-46c9-ae49-01b0961f68bb");
    private static final UUID RX = UUID.fromString("00000003-ba2a-46c9-ae49-01b0961f68bb");
    private static final UUID CCCD = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");
    private int attPayload = 20;

    private final Context context;
    private Handler callback;
    private final ByteBuffer incoming = ByteBuffer.allocate(2048);
    private final ByteBuffer outgoing = ByteBuffer.allocate(2048);
    private BluetoothGatt gatt;
    private BluetoothGattCharacteristic tx;
    private boolean ready;
    private boolean sending;

    public BleGattWrapper(Context context, Handler callback) {
        this.context = context;
        this.callback = callback;
    }

    public synchronized void connect(BluetoothDevice device) {
        gatt = device.connectGatt(context, false, this, BluetoothDevice.TRANSPORT_LE);
        if (gatt == null) fail(BleConnectActivity.BT_GATT_CONNECT_FAILURE);
    }

    public synchronized void close() {
        ready = false;
        sending = false;
        incoming.clear();
        outgoing.clear();
        BluetoothGatt old = gatt;
        gatt = null;
        callback = null;
        if (old != null) {
            old.disconnect();
            old.close();
        }
    }

    public synchronized int read(byte[] data) throws IOException {
        if (!ready) throw new IOException("BLE disconnected");
        incoming.flip();
        int count = Math.min(data.length, incoming.remaining());
        incoming.get(data, 0, count);
        incoming.compact();
        return count;
    }

    public synchronized int write(byte[] data) throws IOException {
        if (!ready) throw new IOException("BLE disconnected");
        if (data.length > outgoing.remaining()) throw new IOException("BLE TX queue full");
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
        sending = gatt != null && gatt.writeCharacteristic(tx);
        return sending;
    }

    private void fail(int reason) {
        Handler target = callback;
        close();
        if (target != null) target.sendEmptyMessage(reason);
    }

    @Override
    public synchronized void onConnectionStateChange(BluetoothGatt link, int status, int state) {
        if (gatt != link) return;
        if (status == BluetoothGatt.GATT_SUCCESS && state == BluetoothProfile.STATE_CONNECTED) {
            link.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH);
            if (!link.requestMtu(185)) discover(link);
        } else if (state == BluetoothProfile.STATE_DISCONNECTED || status != BluetoothGatt.GATT_SUCCESS) {
            fail(BleConnectActivity.BT_GATT_CONNECT_FAILURE);
        }
    }

    @Override
    public synchronized void onMtuChanged(BluetoothGatt link, int mtu, int status) {
        if (gatt != link || tx != null) return;
        if (status == BluetoothGatt.GATT_SUCCESS) attPayload = Math.max(20, Math.min(182, mtu - 3));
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
        if (status == BluetoothGatt.GATT_SUCCESS) {
            ready = true;
            if (callback != null) {
                callback.sendEmptyMessage(BleConnectActivity.BT_SERVICES_DISCOVERED);
                callback = null;
            }
        } else {
            fail(BleConnectActivity.BT_SERVICES_DISCOVER_FAILURE);
        }
    }

    @Override
    public synchronized void onCharacteristicWrite(BluetoothGatt link, BluetoothGattCharacteristic characteristic, int status) {
        if (gatt != link || !TX.equals(characteristic.getUuid())) return;
        sending = false;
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

    private synchronized void receive(BluetoothGatt link, BluetoothGattCharacteristic characteristic, byte[] value) {
        if (gatt != link || !RX.equals(characteristic.getUuid()) || value == null) return;
        if (incoming.remaining() < value.length) incoming.clear();
        if (incoming.remaining() >= value.length) incoming.put(value);
    }
}
