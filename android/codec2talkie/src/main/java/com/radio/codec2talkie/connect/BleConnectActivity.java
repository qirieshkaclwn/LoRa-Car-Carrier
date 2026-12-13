/* LoRa Car BLE chooser derived from Codec2 Talkie, GPL-2.0. */
package com.radio.codec2talkie.connect;

import android.annotation.SuppressLint;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;

import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AppCompatActivity;

import com.radio.codec2talkie.R;

import java.util.ArrayList;
import java.util.List;

@SuppressLint("MissingPermission")
public class BleConnectActivity extends AppCompatActivity {
    public static final int BT_GATT_CONNECT_SUCCESS = 1;
    public static final int BT_GATT_CONNECT_FAILURE = 2;
    public static final int BT_SERVICES_DISCOVERED = 5;
    public static final int BT_SERVICES_DISCOVER_FAILURE = 6;
    public static final int BT_UNSUPPORTED_CHARACTERISTICS = 7;

    private BluetoothAdapter adapter;
    private BluetoothLeScanner scanner;
    private BleGattWrapper pending;
    private String selected;
    private boolean scanning;
    private TextView status;
    private Button refresh;
    private final List<String> addresses = new ArrayList<>();
    private ArrayAdapter<String> devices;

    private final Handler events = new Handler(Looper.getMainLooper(), message -> {
        if (pending == null || message.obj != pending || isFinishing() || isDestroyed()) return true;
        switch (message.what) {
            case BT_SERVICES_DISCOVERED:
                if (!pending.isReady()) {
                    connectionFailed();
                    break;
                }
                BleHandler.setGatt(pending);
                BleHandler.setName(selected);
                pending = null;
                setResult(RESULT_OK, new Intent().putExtra("name", selected));
                finish();
                break;
            case BT_GATT_CONNECT_FAILURE:
            case BT_SERVICES_DISCOVER_FAILURE:
            case BT_UNSUPPORTED_CHARACTERISTICS:
                connectionFailed();
                break;
            default:
                break;
        }
        return true;
    });

    private final androidx.activity.result.ActivityResultLauncher<Intent> enableBt =
            registerForActivityResult(new ActivityResultContracts.StartActivityForResult(), result -> {
                if (result.getResultCode() == RESULT_OK) scan();
                else finish();
            });

    private final Runnable finishScan = () -> {
        stopScan();
        status.setText(addresses.isEmpty() ? R.string.loracar_no_boards : R.string.loracar_scan_title);
        refresh.setEnabled(true);
    };

    private final Runnable connectTimeout = this::connectionFailed;

    private final ScanCallback results = new ScanCallback() {
        @Override
        public void onScanResult(int callbackType, ScanResult result) {
            runOnUiThread(() -> {
                if (!scanning || isFinishing()) return;
                String name = result.getScanRecord() == null ? null : result.getScanRecord().getDeviceName();
                BluetoothDevice device = result.getDevice();
                if (name == null) name = device.getName();
                if (name == null || !name.startsWith("LoRaCar-")) return;
                String address = device.getAddress();
                if (addresses.contains(address)) return;
                addresses.add(address);
                devices.add(name);
            });
        }

        @Override
        public void onScanFailed(int errorCode) {
            runOnUiThread(finishScan);
        }
    };

    @Override
    public void onCreate(Bundle state) {
        super.onCreate(state);
        setTitle(R.string.loracar_scan_title);
        BluetoothManager manager = (BluetoothManager) getSystemService(BLUETOOTH_SERVICE);
        adapter = manager == null ? null : manager.getAdapter();

        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        int margin = (int)(20 * getResources().getDisplayMetrics().density);
        page.setPadding(margin, margin, margin, margin);
        status = new TextView(this);
        status.setTextSize(18);
        page.addView(status);
        ListView list = new ListView(this);
        devices = new ArrayAdapter<>(this, android.R.layout.simple_list_item_1);
        list.setAdapter(devices);
        list.setOnItemClickListener((parent, view, position, id) -> connect(position));
        page.addView(list, new LinearLayout.LayoutParams(-1, 0, 1));
        refresh = new Button(this);
        refresh.setText(R.string.loracar_rescan);
        refresh.setOnClickListener(view -> scan());
        page.addView(refresh);
        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(page, (view, insets) -> {
            androidx.core.graphics.Insets bars = insets.getInsets(
                    androidx.core.view.WindowInsetsCompat.Type.systemBars()
                            | androidx.core.view.WindowInsetsCompat.Type.displayCutout());
            view.setPadding(margin + bars.left, margin + bars.top, margin + bars.right, margin + bars.bottom);
            return insets;
        });
        setContentView(page);

        if (adapter == null) finishScan.run();
        else if (adapter.isEnabled()) scan();
        else enableBt.launch(new Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE));
    }

    private void scan() {
        if (adapter == null || pending != null || scanning) return;
        scanner = adapter.getBluetoothLeScanner();
        if (scanner == null) {
            finishScan.run();
            return;
        }
        addresses.clear();
        devices.clear();
        status.setText(R.string.loracar_scanning);
        refresh.setEnabled(false);
        scanning = true;
        ScanSettings settings = new ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build();
        // Scan without a UUID filter: some Android vendors drop filtered results
        // for advertisements that contain the service UUID only in scan response.
        scanner.startScan(null, settings, results);
        events.postDelayed(finishScan, 10_000);
    }

    private void stopScan() {
        events.removeCallbacks(finishScan);
        if (scanning && scanner != null) scanner.stopScan(results);
        scanning = false;
    }

    private void connect(int position) {
        if (pending != null) return;
        stopScan();
        refresh.setEnabled(false);
        status.setText(R.string.loracar_connecting);
        selected = devices.getItem(position);
        BluetoothDevice target = adapter.getRemoteDevice(addresses.get(position));
        pending = new BleGattWrapper(getApplicationContext(), events);
        pending.connect(target);
        events.postDelayed(connectTimeout, 12000);
    }

    private void connectionFailed() {
        events.removeCallbacks(connectTimeout);
        if (pending != null) pending.close();
        pending = null;
        status.setText(R.string.loracar_radio_error);
        refresh.setEnabled(true);
    }

    @Override
    protected void onDestroy() {
        stopScan();
        events.removeCallbacksAndMessages(null);
        if (pending != null) pending.close();
        super.onDestroy();
    }
}
