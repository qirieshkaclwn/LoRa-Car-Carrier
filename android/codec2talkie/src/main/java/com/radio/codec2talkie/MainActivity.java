/* LoRa Car front end for Codec2 Talkie, GPL-2.0. */
package com.radio.codec2talkie;

import android.Manifest;
import android.content.ComponentName;
import android.content.ClipData;
import android.content.ClipDescription;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Messenger;
import android.os.PersistableBundle;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.ContextCompat;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.preference.PreferenceManager;

import com.radio.codec2talkie.app.AppMessage;
import com.radio.codec2talkie.app.AppService;
import com.radio.codec2talkie.app.CallLink;
import com.radio.codec2talkie.app.CallKeyStore;
import com.radio.codec2talkie.connect.BleConnectActivity;
import com.radio.codec2talkie.settings.PreferenceKeys;
import com.radio.codec2talkie.transport.TransportFactory;

import java.io.IOException;
import java.security.GeneralSecurityException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

public class MainActivity extends AppCompatActivity implements ServiceConnection {
    private static final int BACKGROUND = Color.rgb(15, 23, 27);
    private static final int SURFACE = Color.rgb(25, 37, 43);
    private static final int LINE = Color.rgb(54, 72, 79);
    private static final int TEXT = Color.rgb(240, 247, 247);
    private static final int MUTED = Color.rgb(162, 182, 187);
    private static final int RECEIVE = Color.rgb(73, 210, 172);
    private static final int ADVISE = Color.rgb(255, 191, 112);

    public static boolean isPaused = true;
    private AppService service;
    private boolean bound;
    private boolean ready;
    private boolean stopping;
    private Button call;
    private Button decline;
    private CallLink.State callState = CallLink.State.IDLE;
    private Button connect;
    private Button keyButton;
    private boolean starting;
    private TextView radioState;
    private TextView deviceName;
    private TextView signal;

    private final Handler handler = new Handler(Looper.getMainLooper(), message -> {
        if (isDestroyed()) return true;
        switch (AppMessage.values()[message.what]) {
            case EV_CONNECTED:
                ready = true;
                starting = false;
                showState(getString(R.string.loracar_ready), RECEIVE);
                updateControls();
                break;
            case EV_DISCONNECTED:
                clearSession();
                break;
            case EV_CALL_STATE:
                callState = CallLink.State.values()[message.arg1];
                updateCallState();
                break;
            case EV_TX_ERROR:
            case EV_RX_ERROR:
                showState(getString(R.string.loracar_radio_error), ADVISE);
                break;
            case EV_RX_RADIO_LEVEL:
                if (message.arg1 != 0) {
                    signal.setText(String.format(Locale.getDefault(), "RSSI %d dBm   ·   SNR %.1f dB",
                            message.arg1, message.arg2 / 100.0));
                }
                break;
            default:
                break;
        }
        return true;
    });

    private final androidx.activity.result.ActivityResultLauncher<String[]> permissions =
            registerForActivityResult(new ActivityResultContracts.RequestMultiplePermissions(), ignored -> {
                if (allPermissionsGranted()) openDeviceSelection();
                else Toast.makeText(this, R.string.loracar_permissions, Toast.LENGTH_LONG).show();
            });

    private final androidx.activity.result.ActivityResultLauncher<Intent> deviceSelection =
            registerForActivityResult(new ActivityResultContracts.StartActivityForResult(), result -> {
                if (result.getResultCode() != RESULT_OK || result.getData() == null) {
                    clearSession();
                    return;
                }
                setDeviceName(result.getData().getStringExtra("name"));
                showState(getString(R.string.loracar_connecting), ADVISE);
                startSession(true);
            });

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        if (getSupportActionBar() != null) getSupportActionBar().hide();
        setVolumeControlStream(android.media.AudioManager.STREAM_VOICE_CALL);
        createScreen();
        seedProfile();
        if (AppService.isRunning) startSession(false);
    }

    private void seedProfile() {
        SharedPreferences prefs = PreferenceManager.getDefaultSharedPreferences(this);
        prefs.edit()
                .putString(PreferenceKeys.PORTS_TYPE, "BLE")
                .putString(PreferenceKeys.CODEC_TYPE, "Codec2")
                .putString(PreferenceKeys.CODEC2_MODE, "MODE_700C=8")
                .putString(PreferenceKeys.CODEC2_TX_FRAME_MAX_SIZE, "24")
                .putString(PreferenceKeys.APP_AUDIO_SOURCE, "7")
                .putString(PreferenceKeys.APP_AUDIO_DESTINATION, "2")
                .putString(PreferenceKeys.APRS_LOCATION_SOURCE, "manual")
                .putBoolean(PreferenceKeys.APRS_ENABLED, false)
                .putBoolean(PreferenceKeys.KISS_ENABLED, true)
                .putBoolean(PreferenceKeys.KISS_EXTENSIONS_ENABLED, true)
                .putString(PreferenceKeys.KISS_EXTENSIONS_RADIO_FREQUENCY, "433920000")
                .putString(PreferenceKeys.KISS_EXTENSIONS_RADIO_POWER, "17")
                .putString(PreferenceKeys.KISS_EXTENSIONS_RADIO_SF, "7")
                .putBoolean(PreferenceKeys.APP_NO_CPU_SLEEP, true)
                .apply();
    }

    private List<String> requiredPermissions() {
        List<String> list = new ArrayList<>();
        list.add(Manifest.permission.RECORD_AUDIO);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            list.add(Manifest.permission.BLUETOOTH_CONNECT);
            list.add(Manifest.permission.BLUETOOTH_SCAN);
        } else {
            list.add(Manifest.permission.ACCESS_FINE_LOCATION);
        }
        return list;
    }

    private boolean hasPermission(String permission) {
        return ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED;
    }

    private boolean allPermissionsGranted() {
        for (String permission : requiredPermissions()) {
            if (!hasPermission(permission)) return false;
        }
        return true;
    }

    private void connectOrDisconnect() {
        if (service != null && AppService.isRunning) {
            stopping = true;
            updateControls();
            service.stopRunning();
            return;
        }
        if (!CallKeyStore.hasKey(this)) {
            showKeyDialog();
            return;
        }
        List<String> missing = new ArrayList<>();
        for (String permission : requiredPermissions()) {
            if (!hasPermission(permission)) missing.add(permission);
        }
        if (Build.VERSION.SDK_INT >= 33 && !hasPermission(Manifest.permission.POST_NOTIFICATIONS)
                && !getPreferences(MODE_PRIVATE).getBoolean("asked_notifications", false)) {
            getPreferences(MODE_PRIVATE).edit().putBoolean("asked_notifications", true).apply();
            missing.add(Manifest.permission.POST_NOTIFICATIONS);
        }
        if (missing.isEmpty()) openDeviceSelection();
        else permissions.launch(missing.toArray(new String[0]));
    }

    private void openDeviceSelection() {
        deviceSelection.launch(new Intent(this, BleConnectActivity.class));
    }

    private void startSession(boolean newSession) {
        starting = newSession;
        Intent intent = new Intent(this, AppService.class)
                .putExtra("transportType", TransportFactory.TransportType.BLE)
                .putExtra("callback", new Messenger(handler));
        if (newSession) {
            ContextCompat.startForegroundService(this, intent);
        } else {
            startService(intent);
        }
        if (!bound) bound = bindService(intent, this, Context.BIND_AUTO_CREATE);
        connect.setEnabled(false);
        keyButton.setEnabled(false);
    }

    @Override
    public void onServiceConnected(ComponentName name, IBinder binder) {
        service = ((AppService.AppServiceBinder) binder).getService();
        if (AppService.isRunning && service.isVoiceReady()) {
            ready = true;
            setDeviceName(service.getTransportName());
            callState = service.getCallState();
            updateCallState();
        }
        updateControls();
    }

    @Override
    public void onServiceDisconnected(ComponentName name) {
        clearSession();
    }

    private void clearSession() {
        ready = false;
        starting = false;
        callState = CallLink.State.IDLE;
        stopping = false;
        if (bound) {
            unbindService(this);
            bound = false;
        }
        service = null;
        stopService(new Intent(this, AppService.class));
        deviceName.setText(R.string.loracar_no_device);
        signal.setText(R.string.loracar_config);
        showState(getString(R.string.loracar_disconnected), MUTED);
        updateControls();
    }

    @Override
    protected void onResume() {
        super.onResume();
        isPaused = false;
    }

    @Override
    protected void onPause() {
        isPaused = true;
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        handler.removeCallbacksAndMessages(null);
        if (bound) unbindService(this);
        super.onDestroy();
    }

    private void createScreen() {
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setBackgroundColor(BACKGROUND);
        ViewCompat.setOnApplyWindowInsetsListener(scroll, (view, insets) -> {
            Insets bars = insets.getInsets(WindowInsetsCompat.Type.systemBars()
                    | WindowInsetsCompat.Type.displayCutout());
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom);
            return insets;
        });

        LinearLayout page = column();
        page.setPadding(dp(24), dp(28), dp(24), dp(24));
        scroll.addView(page);
        page.addView(label(getString(R.string.app_name), 36, TEXT, true));

        LinearLayout connection = column();
        connection.setPadding(dp(18), dp(17), dp(18), dp(14));
        connection.setBackground(paint(SURFACE, LINE, 18));
        add(page, connection, 24, -2);
        radioState = label(getString(R.string.loracar_disconnected), 14, MUTED, true);
        connection.addView(radioState);
        deviceName = label(getString(R.string.loracar_no_device), 22, TEXT, true);
        add(connection, deviceName, 5, -2);
        connect = new Button(this);
        connect.setAllCaps(false);
        connect.setTextColor(TEXT);
        connect.setBackgroundTintList(ColorStateList.valueOf(LINE));
        connect.setOnClickListener(ignored -> connectOrDisconnect());
        add(connection, connect, 13, dp(52));
        keyButton = new Button(this);
        keyButton.setAllCaps(false);
        keyButton.setTextColor(TEXT);
        keyButton.setBackgroundTintList(ColorStateList.valueOf(SURFACE));
        keyButton.setOnClickListener(view -> showKeyDialog());
        add(connection, keyButton, 4, dp(48));

        View space = new View(this);
        page.addView(space, new LinearLayout.LayoutParams(1, dp(20), 1f));
        call = new Button(this);
        call.setAllCaps(false);
        call.setTextSize(28);
        call.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        call.setGravity(Gravity.CENTER);
        call.setOnClickListener(view -> {
            if (service != null && ready) service.callPrimary();
        });
        add(page, call, 0, dp(112));
        decline = new Button(this);
        decline.setAllCaps(false);
        decline.setText(R.string.loracar_decline);
        decline.setTextColor(TEXT);
        decline.setBackgroundTintList(ColorStateList.valueOf(LINE));
        decline.setOnClickListener(view -> {
            if (service != null && ready) service.callEnd();
        });
        add(page, decline, 12, dp(52));

        signal = label(getString(R.string.loracar_config), 14, MUTED, false);
        signal.setGravity(Gravity.CENTER);
        add(page, signal, 22, -2);
        setContentView(scroll);
        updateControls();
    }

    private void showState(String value, int color) {
        radioState.setText(value);
        radioState.setTextColor(color);
    }

    private void updateCallState() {
        if (!ready) return;
        int label = R.string.loracar_ready;
        int color = RECEIVE;
        switch (callState) {
            case DIALING: label = R.string.loracar_call_dialing; color = ADVISE; break;
            case INCOMING: label = R.string.loracar_call_incoming; break;
            case ACCEPTING: label = R.string.loracar_connecting; color = ADVISE; break;
            case ACTIVE: label = R.string.loracar_call_active; break;
            case ENDED: label = R.string.loracar_call_ended; break;
            case UNANSWERED: label = R.string.loracar_call_unanswered; color = ADVISE; break;
            case LOST: label = R.string.loracar_call_lost; color = ADVISE; break;
            default: break;
        }
        showState(getString(label), color);
        updateControls();
    }

    private void updateControls() {
        boolean inCall = callState == CallLink.State.DIALING || callState == CallLink.State.ACCEPTING
                || callState == CallLink.State.ACTIVE;
        boolean incoming = callState == CallLink.State.INCOMING;
        call.setEnabled(ready && !stopping);
        call.setText(incoming ? R.string.loracar_answer
                : inCall ? R.string.loracar_end_call : R.string.loracar_dial);
        call.setTextColor(ready ? BACKGROUND : MUTED);
        call.setBackground(paint(ready ? (inCall ? ADVISE : RECEIVE) : SURFACE, LINE, 26));
        decline.setVisibility(incoming ? View.VISIBLE : View.GONE);
        keyButton.setEnabled(!starting && service == null && !AppService.isRunning);
        keyButton.setText(CallKeyStore.hasKey(this) ? R.string.loracar_key_ready : R.string.loracar_key_title);
        connect.setEnabled(!starting && !stopping && !inCall && !incoming && (service == null || AppService.isRunning));
        connect.setText(service != null && AppService.isRunning
                ? R.string.loracar_disconnect : R.string.loracar_connect);
    }

    private void showKeyDialog() {
        if (starting || AppService.isRunning) return;
        LinearLayout body = column();
        body.setPadding(dp(20), 0, dp(20), dp(8));
        EditText input = new EditText(this);
        input.setSingleLine(true);
        input.setInputType(android.text.InputType.TYPE_CLASS_TEXT
                | android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD);
        if (Build.VERSION.SDK_INT >= 26) input.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        input.setHint(R.string.loracar_key_enter);
        body.addView(input);
        if (CallKeyStore.hasKey(this)) {
            try {
                byte[] prior = CallKeyStore.load(this);
                input.setText(CallKeyStore.format(prior));
                Arrays.fill(prior, (byte)0);
            } catch (GeneralSecurityException | IOException | IllegalArgumentException invalid) {
                input.setError(getString(R.string.loracar_key_unavailable));
            }
        }
        Button generate = new Button(this);
        generate.setText(R.string.loracar_key_generate);
        generate.setOnClickListener(view -> {
            byte[] key = CallKeyStore.generate();
            input.setText(CallKeyStore.format(key));
            Arrays.fill(key, (byte)0);
            input.setError(null);
        });
        body.addView(generate);
        Button copy = new Button(this);
        copy.setText(R.string.loracar_key_copy);
        copy.setOnClickListener(view -> {
            try {
                byte[] key = CallKeyStore.parse(input.getText().toString());
                ClipData clip = ClipData.newPlainText(getString(R.string.loracar_key_title), CallKeyStore.format(key));
                Arrays.fill(key, (byte)0);
                if (Build.VERSION.SDK_INT >= 33) {
                    PersistableBundle extras = new PersistableBundle();
                    extras.putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true);
                    clip.getDescription().setExtras(extras);
                }
                ClipboardManager clipboard = (ClipboardManager)getSystemService(Context.CLIPBOARD_SERVICE);
                if (clipboard != null) clipboard.setPrimaryClip(clip);
            } catch (IllegalArgumentException invalid) {
                input.setError(getString(R.string.loracar_key_invalid));
            }
        });
        body.addView(copy);
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle(R.string.loracar_key_title)
                .setMessage(R.string.loracar_key_help)
                .setView(body)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.loracar_key_save, null)
                .create();
        dialog.setOnShowListener(ignored -> dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(view -> {
            byte[] key = null;
            try {
                key = CallKeyStore.parse(input.getText().toString());
                CallKeyStore.save(this, key);
                dialog.dismiss();
                updateControls();
            } catch (IllegalArgumentException invalid) {
                input.setError(getString(R.string.loracar_key_invalid));
            } catch (GeneralSecurityException | IOException error) {
                input.setError(getString(R.string.loracar_key_unavailable));
            } finally {
                if (key != null) Arrays.fill(key, (byte)0);
            }
        }));
        dialog.show();
        if (dialog.getWindow() != null) dialog.getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE);
    }

    private void setDeviceName(String value) {
        if (value != null && !value.isEmpty()) deviceName.setText(value.split(" \\| ", 2)[0]);
    }

    private LinearLayout column() {
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        return layout;
    }

    private TextView label(String value, int size, int color, boolean bold) {
        TextView label = new TextView(this);
        label.setText(value);
        label.setTextSize(size);
        label.setTextColor(color);
        if (bold) label.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        return label;
    }

    private void add(LinearLayout parent, View view, int top, int height) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, height);
        params.topMargin = dp(top);
        parent.addView(view, params);
    }

    private GradientDrawable paint(int fill, int stroke, int rounding) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setColor(fill);
        drawable.setCornerRadius(dp(rounding));
        drawable.setStroke(dp(1), stroke);
        return drawable;
    }

    private int dp(float amount) {
        return Math.round(amount * getResources().getDisplayMetrics().density);
    }
}
