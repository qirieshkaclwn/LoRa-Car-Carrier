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
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Messenger;
import android.os.PersistableBundle;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;
import android.text.InputType;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.widget.SwitchCompat;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.ContextCompat;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.preference.PreferenceManager;

import com.radio.codec2talkie.app.AppMessage;
import com.radio.codec2talkie.app.AudioFileDecoder;
import com.radio.codec2talkie.app.AppService;
import com.radio.codec2talkie.app.AppUpdater;
import com.radio.codec2talkie.app.CallLink;
import com.radio.codec2talkie.app.CallKeyStore;
import com.radio.codec2talkie.app.OtaFlasher;
import com.radio.codec2talkie.app.OtaProtocol;
import com.radio.codec2talkie.app.TestAudioSource;
import com.radio.codec2talkie.connect.BleConnectActivity;
import com.radio.codec2talkie.connect.BleGattWrapper;
import com.radio.codec2talkie.connect.BleHandler;
import com.radio.codec2talkie.settings.PreferenceKeys;
import com.radio.codec2talkie.transport.TransportFactory;

import java.io.File;
import java.io.IOException;
import java.security.GeneralSecurityException;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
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
    private Button leaveButton;
    private Button pttTestButton;
    private boolean pttTestTransmitting;
    private CallLink.State callState = CallLink.State.IDLE;
    private CallLink.VoiceCodec activeCodec = CallLink.VoiceCodec.HIGH;
    private int activeBwKhz = 125;
    private Button connect;
    private Button keyButton;
    private Button settingsButton;
    private TextView encryptionStatus;
    private Button testButton;
    private TextToSpeech testTts;
    private Button packetTestButton;
    private TextView packetTestResult;
    private Button boardLogsButton;
    private AlertDialog boardLogsDialog;
    private TextView boardLogsText;
    private ScrollView boardLogsScroll;
    private Button boardLogsStatusButton;
    private Button otaButton;
    private boolean otaRunning;
    private OtaFlasher activeOtaFlasher;
    private AlertDialog otaDialog;
    private final ArrayList<String> lastBoardLogs = new ArrayList<>();
    private final SimpleDateFormat boardLogClock = new SimpleDateFormat("HH:mm:ss", Locale.getDefault());
    private boolean packetTestRunning;
    private boolean starting;
    private TextView radioState;
    private TextView deviceName;
    private TextView signal;
    private TextView channelMetrics;
    private TextView versionLabel;
    private AppUpdater.ReleaseInfo pendingUpdate;
    private boolean updateBusy;

    private final Handler handler = new Handler(Looper.getMainLooper(), message -> {
        if (isDestroyed()) return true;
        switch (AppMessage.values()[message.what]) {
            case EV_CONNECTED:
                ready = true;
                starting = false;
                if (service != null) setDeviceName(service.getTransportName());
                showState(getString(R.string.loracar_ready), RECEIVE);
                updateControls();
                break;
            case EV_RECONNECTING:
                appendBoardLogLine(getString(R.string.loracar_reconnecting, message.arg1));
                showReconnecting(message.arg1);
                break;
            case EV_BOARD_LOG:
                appendBoardLogLine((String) message.obj);
                break;
            case EV_DISCONNECTED:
                clearSession();
                break;
            case EV_CALL_STATE:
                if (!callState.isActive()) channelMetrics.setText(R.string.loracar_channel_measuring);
                callState = CallLink.State.values()[message.arg1];
                setCallRadioInfo(message.arg2);
                updateCallState();
                break;
            case EV_PACKET_TEST:
                packetTestRunning = message.arg1 != 0;
                Bundle packetCounts = message.getData();
                String testStatus = packetTestRunning
                        ? (message.arg2 < 0 ? getString(R.string.loracar_packet_test_waiting)
                                : getString(R.string.loracar_packet_test_running, message.arg2))
                        : getString(packetCounts.getInt("received") > 0
                                ? R.string.loracar_packet_test_done : R.string.loracar_packet_test_no_rx);
                packetTestResult.setText(testStatus + "\n" + getString(R.string.loracar_packet_test_counts,
                        packetCounts.getInt("sent"), packetCounts.getInt("received"),
                        packetCounts.getInt("missing"), packetCounts.getInt("duplicates"),
                        packetCounts.getInt("outOfOrder")));
                packetTestResult.setVisibility(View.VISIBLE);
                updateCallState();
                break;
            case EV_CHANNEL_METRICS:
                if (callState.isActive()) {
                    int missed = message.getData().getInt("missed", -1);
                    int rtt = message.getData().getInt("rtt", -1);
                    String rates = getString(R.string.loracar_channel_rates, message.arg1, message.arg2);
                    String details = missed < 0 ? "" : getString(R.string.loracar_channel_missed, missed);
                    if (rtt >= 0) {
                        String latency = getString(R.string.loracar_channel_rtt, rtt);
                        details = details.isEmpty() ? latency : details + "   ·   " + latency;
                    }
                    channelMetrics.setText(details.isEmpty() ? rates : rates + "\n" + details);
                }
                break;
            case EV_TX_ERROR:
            case EV_RX_ERROR:
                if (callState == CallLink.State.IDLE) {
                    showState(getString(R.string.loracar_radio_error), ADVISE);
                }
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
        SharedPreferences.Editor editor = prefs.edit();
        seedString(prefs, editor, PreferenceKeys.PORTS_TYPE, "BLE");
        seedString(prefs, editor, PreferenceKeys.CODEC_TYPE, "Codec2");
        seedString(prefs, editor, PreferenceKeys.CODEC2_MODE, "MODE_700C=8");
        seedString(prefs, editor, PreferenceKeys.CODEC2_TX_FRAME_MAX_SIZE, "24");
        seedString(prefs, editor, PreferenceKeys.APP_AUDIO_SOURCE, "7");
        seedString(prefs, editor, PreferenceKeys.APP_AUDIO_DESTINATION, "2");
        seedString(prefs, editor, PreferenceKeys.APRS_LOCATION_SOURCE, "manual");
        seedBoolean(prefs, editor, PreferenceKeys.APRS_ENABLED, false);
        seedBoolean(prefs, editor, PreferenceKeys.KISS_ENABLED, true);
        seedBoolean(prefs, editor, PreferenceKeys.KISS_EXTENSIONS_ENABLED, true);
        seedString(prefs, editor, PreferenceKeys.KISS_EXTENSIONS_RADIO_MOD, "0");
        seedString(prefs, editor, PreferenceKeys.KISS_EXTENSIONS_RADIO_FREQUENCY, "433920000");
        seedString(prefs, editor, PreferenceKeys.KISS_EXTENSIONS_RADIO_FREQUENCY_TX, "433920000");
        seedBoolean(prefs, editor, PreferenceKeys.KISS_EXTENSIONS_RADIO_SPLIT_FREQ, false);
        seedString(prefs, editor, PreferenceKeys.KISS_EXTENSIONS_RADIO_BANDWIDTH, "125000");
        seedString(prefs, editor, PreferenceKeys.KISS_EXTENSIONS_RADIO_POWER, "17");
        seedString(prefs, editor, PreferenceKeys.KISS_EXTENSIONS_RADIO_SF, "7");
        seedString(prefs, editor, PreferenceKeys.KISS_EXTENSIONS_RADIO_CR, "5");
        seedString(prefs, editor, PreferenceKeys.KISS_EXTENSIONS_RADIO_SYNC, "12");
        seedBoolean(prefs, editor, PreferenceKeys.KISS_EXTENSIONS_RADIO_CRC, true);
        seedBoolean(prefs, editor, PreferenceKeys.APP_NO_CPU_SLEEP, true);
        seedBoolean(prefs, editor, PreferenceKeys.APP_PTT_MODE, true);
        editor.apply();
    }

    private void seedString(SharedPreferences prefs, SharedPreferences.Editor editor,
                            String key, String value) {
        if (!prefs.contains(key)) editor.putString(key, value);
    }

    private void seedBoolean(SharedPreferences prefs, SharedPreferences.Editor editor,
                             String key, boolean value) {
        if (!prefs.contains(key)) editor.putBoolean(key, value);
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
        if (isEncryptionEnabled() && !CallKeyStore.hasKey(this)) {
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
            lastBoardLogs.clear();
            refreshBoardLogsView();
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
        syncBoardLogs();
        if (service.reconnectAttempt() > 0) {
            showReconnecting(service.reconnectAttempt());
            return;
        }
        if (AppService.isRunning && service.isVoiceReady()) {
            ready = true;
            starting = false;
            setDeviceName(service.getTransportName());
            callState = service.getCallState();
            setCallRadioInfo(service.getCallRadioInfo());
            updateCallState();
        }
        updateControls();
    }

    @Override
    public void onServiceDisconnected(ComponentName name) {
        clearSession();
    }

    private void resetChannelUi() {
        ready = false;
        starting = false;
        callState = CallLink.State.IDLE;
        activeCodec = CallLink.VoiceCodec.HIGH;
        activeBwKhz = 125;
        pttTestTransmitting = false;
        packetTestRunning = false;
        packetTestResult.setVisibility(View.GONE);
        call.setPressed(false);
        signal.setText(radioSummary());
    }

    private void showReconnecting(int attempt) {
        resetChannelUi();
        if (service != null) setDeviceName(service.getTransportName());
        showState(getString(R.string.loracar_reconnecting, attempt), ADVISE);
        updateControls();
    }

    private void clearSession() {
        resetChannelUi();
        stopping = false;
        if (bound) {
            unbindService(this);
            bound = false;
        }
        service = null;
        stopService(new Intent(this, AppService.class));
        deviceName.setText(R.string.loracar_no_device);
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
        if (activeOtaFlasher != null) activeOtaFlasher.cancel();
        finishOtaUi();
        if (boardLogsDialog != null) boardLogsDialog.dismiss();
        stopTestTts();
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
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        TextView title = label(getString(R.string.app_name), 36, TEXT, true);
        header.addView(title, new LinearLayout.LayoutParams(0, -2, 1f));
        versionLabel = label(getString(R.string.loracar_version, BuildConfig.VERSION_NAME),
                14, MUTED, false);
        versionLabel.setGravity(Gravity.END);
        versionLabel.setPadding(dp(8), dp(8), 0, dp(8));
        versionLabel.setOnClickListener(view -> onVersionClicked());
        header.addView(versionLabel);
        page.addView(header);
        checkForUpdates(true);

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
        settingsButton = new Button(this);
        settingsButton.setAllCaps(false);
        settingsButton.setTextColor(TEXT);
        settingsButton.setBackgroundTintList(ColorStateList.valueOf(SURFACE));
        settingsButton.setText(R.string.loracar_settings);
        settingsButton.setOnClickListener(view -> showLinkSettingsDialog());
        add(connection, settingsButton, 4, dp(48));
        encryptionStatus = label(getString(R.string.loracar_encryption_off), 14, ADVISE, true);
        add(connection, encryptionStatus, 4, -2);
        testButton = new Button(this);
        testButton.setAllCaps(false);
        testButton.setTextColor(TEXT);
        testButton.setBackgroundTintList(ColorStateList.valueOf(SURFACE));
        testButton.setOnClickListener(view -> showTestAudioDialog());
        add(connection, testButton, 4, dp(48));
        packetTestButton = new Button(this);
        packetTestButton.setAllCaps(false);
        packetTestButton.setTextColor(TEXT);
        packetTestButton.setBackgroundTintList(ColorStateList.valueOf(SURFACE));
        packetTestButton.setOnClickListener(view -> {
            if (service != null && ready) service.togglePacketTest();
        });
        add(connection, packetTestButton, 4, dp(48));
        packetTestResult = label("", 14, TEXT, false);
        packetTestResult.setVisibility(View.GONE);
        add(connection, packetTestResult, 6, -2);
        boardLogsButton = new Button(this);
        boardLogsButton.setAllCaps(false);
        boardLogsButton.setTextColor(TEXT);
        boardLogsButton.setBackgroundTintList(ColorStateList.valueOf(SURFACE));
        boardLogsButton.setText(R.string.loracar_board_logs);
        boardLogsButton.setOnClickListener(view -> showBoardLogsDialog());
        add(connection, boardLogsButton, 4, dp(48));
        otaButton = new Button(this);
        otaButton.setAllCaps(false);
        otaButton.setTextColor(TEXT);
        otaButton.setBackgroundTintList(ColorStateList.valueOf(SURFACE));
        otaButton.setText(R.string.loracar_ota_button);
        otaButton.setOnClickListener(view -> confirmOtaFlash());
        add(connection, otaButton, 4, dp(48));

        View space = new View(this);
        page.addView(space, new LinearLayout.LayoutParams(1, dp(20), 1f));
        call = new Button(this);
        call.setAllCaps(false);
        call.setTextSize(28);
        call.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        call.setGravity(Gravity.CENTER);
        call.setOnClickListener(view -> {
            if (service != null && ready && !callState.isPtt()) service.toggleVoiceChannel();
        });
        call.setOnTouchListener((view, event) -> {
            if (!callState.isPtt() || service == null || !ready || stopping || packetTestRunning) {
                return false;
            }
            int action = event.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN) {
                if (!pttTestTransmitting) {
                    view.setPressed(true);
                    service.setPttTalking(true);
                }
                return true;
            }
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                if (!pttTestTransmitting) {
                    view.setPressed(false);
                    service.setPttTalking(false);
                }
                return true;
            }
            return false;
        });
        add(page, call, 0, dp(112));
        pttTestButton = new Button(this);
        pttTestButton.setAllCaps(false);
        pttTestButton.setTextColor(TEXT);
        pttTestButton.setBackgroundTintList(ColorStateList.valueOf(SURFACE));
        pttTestButton.setVisibility(View.GONE);
        pttTestButton.setOnClickListener(view -> {
            if (service != null && ready && callState.isPtt()) {
                pttTestTransmitting = !pttTestTransmitting;
                service.setPttTalking(pttTestTransmitting);
                updateControls();
            }
        });
        add(page, pttTestButton, 8, dp(48));
        leaveButton = new Button(this);
        leaveButton.setAllCaps(false);
        leaveButton.setTextColor(TEXT);
        leaveButton.setText(R.string.loracar_channel_leave);
        leaveButton.setBackgroundTintList(ColorStateList.valueOf(SURFACE));
        leaveButton.setVisibility(View.GONE);
        leaveButton.setOnClickListener(view -> {
            if (service != null && ready) {
                pttTestTransmitting = false;
                service.toggleVoiceChannel();
            }
        });
        add(page, leaveButton, 6, dp(48));
        signal = label(radioSummary(), 14, MUTED, false);
        signal.setGravity(Gravity.CENTER);
        add(page, signal, 22, -2);
        channelMetrics = label(getString(R.string.loracar_channel_measuring), 15, TEXT, false);
        channelMetrics.setGravity(Gravity.CENTER);
        add(page, channelMetrics, 12, -2);
        setContentView(scroll);
        updateControls();
    }

    private void showState(String value, int color) {
        radioState.setText(value);
        radioState.setTextColor(color);
    }

    private void updateCallState() {
        if (!ready) return;
        int color = RECEIVE;
        String text;
        switch (callState) {
            case WAITING:
                text = getString(R.string.loracar_channel_waiting);
                color = ADVISE;
                break;
            case ACTIVE:
                text = getString(R.string.loracar_channel_active_bw, 1300, activeBwKhz);
                break;
            case ACTIVE_LOW:
                text = getString(R.string.loracar_channel_active_bw, 450, activeBwKhz);
                break;
            case ACTIVE_MEDIUM:
                text = getString(R.string.loracar_channel_active_bw, 700, activeBwKhz);
                break;
            case PTT_READY:
                text = getString(R.string.loracar_ptt_ready_mode, activeCodecLabel());
                break;
            case PTT_TALKING:
                text = getString(R.string.loracar_ptt_talking_mode, activeCodecLabel());
                color = ADVISE;
                break;
            case PTT_RECEIVING:
                text = getString(R.string.loracar_ptt_receiving_mode, activeCodecLabel());
                break;
            default:
                pttTestTransmitting = false;
                text = getString(R.string.loracar_ready);
                break;
        }
        showState(text, color);
        updateControls();
    }

    private String activeCodecLabel() {
        if (activeCodec == CallLink.VoiceCodec.OPUS_HQ) {
            return getString(R.string.loracar_codec_opus_hq);
        }
        if (activeCodec == CallLink.VoiceCodec.OPUS) {
            return getString(R.string.loracar_codec_opus, activeBwKhz);
        }
        int bitrate = activeCodec == CallLink.VoiceCodec.NORMAL ? 1300 : 3200;
        return getString(R.string.loracar_codec_ptt, bitrate, activeBwKhz);
    }

    private void setCallRadioInfo(int packed) {
        int codecIndex = packed & 0xff;
        CallLink.VoiceCodec[] codecs = CallLink.VoiceCodec.values();
        activeCodec = codecIndex < codecs.length ? codecs[codecIndex] : CallLink.VoiceCodec.HIGH;
        int bwCode = (packed >>> 8) & 0x03;
        activeBwKhz = bwCode == 2 ? 500 : (bwCode == 1 ? 250 : 125);
    }

    private void updateControls() {
        boolean inChannel = callState != CallLink.State.IDLE;
        boolean pttActive = callState.isPtt();
        if (!pttActive) pttTestTransmitting = false;
        call.setEnabled(ready && !stopping && !packetTestRunning && !otaRunning);
        packetTestButton.setVisibility(ready ? View.VISIBLE : View.GONE);
        packetTestButton.setEnabled(!stopping && !otaRunning && (!inChannel || packetTestRunning));
        packetTestButton.setText(packetTestRunning ? R.string.loracar_packet_test_stop : R.string.loracar_packet_test);
        if (pttActive) {
            int buttonColor = callState == CallLink.State.PTT_TALKING
                    ? ADVISE
                    : (callState == CallLink.State.PTT_RECEIVING ? RECEIVE : LINE);
            int textColor = callState == CallLink.State.PTT_READY ? TEXT : BACKGROUND;
            call.setText(callState == CallLink.State.PTT_TALKING
                    ? R.string.loracar_release
                    : (callState == CallLink.State.PTT_RECEIVING
                            ? R.string.loracar_receiving : R.string.loracar_ptt_hint));
            call.setTextColor(textColor);
            call.setBackground(paint(buttonColor, LINE, 26));
        } else {
            call.setText(inChannel ? R.string.loracar_channel_leave : R.string.loracar_channel_join);
            call.setTextColor(ready ? BACKGROUND : MUTED);
            call.setBackground(paint(ready ? (inChannel ? ADVISE : RECEIVE) : SURFACE, LINE, 26));
        }
        pttTestButton.setVisibility(ready && pttActive && TestAudioSource.hasAudio() ? View.VISIBLE : View.GONE);
        pttTestButton.setEnabled(!stopping);
        pttTestButton.setText(pttTestTransmitting ? R.string.loracar_ptt_test_stop : R.string.loracar_ptt_test_start);
        leaveButton.setVisibility(ready && pttActive ? View.VISIBLE : View.GONE);
        leaveButton.setEnabled(!stopping);
        channelMetrics.setVisibility(ready && callState.isActive() && !packetTestRunning ? View.VISIBLE : View.GONE);
        boolean encrypted = isEncryptionEnabled();
        encryptionStatus.setVisibility(encrypted ? View.GONE : View.VISIBLE);
        keyButton.setVisibility(encrypted ? View.VISIBLE : View.GONE);
        keyButton.setEnabled(!starting && service == null && !AppService.isRunning);
        keyButton.setText(CallKeyStore.hasKey(this) ? R.string.loracar_key_ready : R.string.loracar_key_title);
        settingsButton.setEnabled(!starting && !stopping && !inChannel
                && (service == null || !AppService.isRunning));
        testButton.setEnabled(!starting && !stopping && !inChannel
                && (service == null || !AppService.isRunning));
        testButton.setText(TestAudioSource.hasAudio()
                ? R.string.loracar_test_audio_enabled : R.string.loracar_test_audio);
        connect.setEnabled(!starting && !stopping && !inChannel && !otaRunning
                && (service == null || AppService.isRunning));
        connect.setText(service != null && service.reconnectAttempt() > 0
                ? R.string.loracar_cancel_reconnect
                : service != null && AppService.isRunning ? R.string.loracar_disconnect : R.string.loracar_connect);
        if (otaButton != null) {
            otaButton.setVisibility(ready ? View.VISIBLE : View.GONE);
            otaButton.setEnabled(ready && !stopping && !inChannel && !packetTestRunning && !otaRunning);
        }
        boardLogsButton.setEnabled(!otaRunning);
        if (boardLogsStatusButton != null) {
            boardLogsStatusButton.setEnabled(ready && service != null && !stopping && !otaRunning);
        }
    }

    private void confirmOtaFlash() {
        if (!ready || otaRunning || callState != CallLink.State.IDLE || packetTestRunning) return;
        BleGattWrapper gatt = BleHandler.getGatt();
        if (gatt == null || !gatt.isOtaSupported()) {
            Toast.makeText(this, R.string.loracar_ota_unsupported, Toast.LENGTH_LONG).show();
            return;
        }
        if (gatt.getOtaMaxPayload() < OtaProtocol.CONTROL_SIZE) {
            Toast.makeText(this, R.string.loracar_ota_mtu, Toast.LENGTH_LONG).show();
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle(R.string.loracar_ota_confirm_title)
                .setMessage(R.string.loracar_ota_confirm_message)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.loracar_ota_start, (d, w) -> startOtaFlash(gatt))
                .show();
    }

    private void startOtaFlash(BleGattWrapper gatt) {
        if (!ready || stopping || otaRunning || packetTestRunning || callState != CallLink.State.IDLE
                || gatt != BleHandler.getGatt() || !gatt.isOtaSupported()) return;
        otaRunning = true;
        updateControls();

        LinearLayout body = column();
        body.setPadding(dp(20), dp(12), dp(20), dp(8));
        TextView statusText = label(getString(R.string.loracar_ota_preparing), 14, TEXT, false);
        body.addView(statusText);
        ProgressBar bar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        bar.setMax(100);
        bar.setProgress(0);
        add(body, bar, 12, -2);

        otaDialog = new AlertDialog.Builder(this)
                .setTitle(R.string.loracar_ota_title)
                .setView(body)
                .setCancelable(false)
                .setNegativeButton(android.R.string.cancel, (d, w) -> {
                    if (activeOtaFlasher != null) activeOtaFlasher.cancel();
                })
                .create();
        otaDialog.show();

        activeOtaFlasher = new OtaFlasher(this, gatt, new OtaFlasher.Listener() {
            @Override public void onProgress(int writtenBytes, int totalBytes) {
                runOnUiThread(() -> {
                    if (isDestroyed() || !otaRunning) return;
                    int pct = totalBytes > 0 ? Math.min(100, (int) (writtenBytes * 100L / totalBytes)) : 0;
                    bar.setProgress(pct);
                    if (writtenBytes == totalBytes && otaDialog != null) {
                        otaDialog.getButton(AlertDialog.BUTTON_NEGATIVE).setEnabled(false);
                        statusText.setText(R.string.loracar_ota_finishing);
                        return;
                    }
                    statusText.setText(getString(R.string.loracar_ota_progress,
                            writtenBytes / 1024, Math.max(1, totalBytes / 1024), pct));
                });
            }

            @Override public void onSuccess() {
                runOnUiThread(() -> {
                    if (isDestroyed()) return;
                    finishOtaUi();
                    Toast.makeText(MainActivity.this, R.string.loracar_ota_success, Toast.LENGTH_LONG).show();
                    if (service != null) {
                        stopping = true;
                        service.stopRunning();
                    }
                    updateControls();
                });
            }

            @Override public void onError(String message) {
                runOnUiThread(() -> {
                    if (isDestroyed()) return;
                    finishOtaUi();
                    Toast.makeText(MainActivity.this,
                            getString(R.string.loracar_ota_failed, message), Toast.LENGTH_LONG).show();
                    updateControls();
                });
            }
        });
        activeOtaFlasher.start();
    }

    private void finishOtaUi() {
        otaRunning = false;
        activeOtaFlasher = null;
        if (otaDialog != null) {
            otaDialog.dismiss();
            otaDialog = null;
        }
    }

    private void syncBoardLogs() {
        lastBoardLogs.clear();
        if (service != null) lastBoardLogs.addAll(service.getBoardLogs());
        refreshBoardLogsView();
    }

    private void appendBoardLogLine(String line) {
        if (line == null || line.isEmpty()) return;
        if (lastBoardLogs.size() >= 250) lastBoardLogs.remove(0);
        lastBoardLogs.add(boardLogClock.format(new Date()) + "  " + line);
        refreshBoardLogsView();
    }

    private void refreshBoardLogsView() {
        if (boardLogsText == null || boardLogsScroll == null) return;
        if (lastBoardLogs.isEmpty()) {
            boardLogsText.setText(R.string.loracar_board_logs_empty);
            boardLogsText.setTextColor(MUTED);
        } else {
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < lastBoardLogs.size(); i++) {
                if (i > 0) sb.append('\n');
                sb.append(lastBoardLogs.get(i));
            }
            boardLogsText.setText(sb.toString());
            boardLogsText.setTextColor(TEXT);
            boardLogsScroll.post(() -> boardLogsScroll.fullScroll(View.FOCUS_DOWN));
        }
    }

    private void showBoardLogsDialog() {
        if (boardLogsDialog != null && boardLogsDialog.isShowing()) return;
        if (service != null) {
            lastBoardLogs.clear();
            lastBoardLogs.addAll(service.getBoardLogs());
        }
        LinearLayout body = column();
        body.setPadding(dp(16), dp(8), dp(16), dp(8));

        LinearLayout actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        boardLogsStatusButton = new Button(this);
        boardLogsStatusButton.setAllCaps(false);
        boardLogsStatusButton.setText(R.string.loracar_board_logs_status);
        boardLogsStatusButton.setEnabled(ready && service != null && !stopping);
        boardLogsStatusButton.setOnClickListener(v -> {
            if (service != null && ready) service.requestBoardStatus();
        });
        Button copyBtn = new Button(this);
        copyBtn.setAllCaps(false);
        copyBtn.setText(R.string.loracar_board_logs_copy);
        copyBtn.setOnClickListener(v -> {
            if (lastBoardLogs.isEmpty()) return;
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < lastBoardLogs.size(); i++) {
                if (i > 0) sb.append('\n');
                sb.append(lastBoardLogs.get(i));
            }
            ClipboardManager cb = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            if (cb != null) {
                cb.setPrimaryClip(ClipData.newPlainText("LoRaCar Board Logs", sb.toString()));
                Toast.makeText(this, R.string.loracar_board_logs_copied, Toast.LENGTH_SHORT).show();
            }
        });
        Button clearBtn = new Button(this);
        clearBtn.setAllCaps(false);
        clearBtn.setText(R.string.loracar_board_logs_clear);
        clearBtn.setOnClickListener(v -> {
            if (service != null) service.clearBoardLogs();
            lastBoardLogs.clear();
            refreshBoardLogsView();
        });
        LinearLayout.LayoutParams btnParams = new LinearLayout.LayoutParams(0, -2, 1f);
        actions.addView(boardLogsStatusButton, btnParams);
        actions.addView(copyBtn, btnParams);
        actions.addView(clearBtn, btnParams);
        body.addView(actions);

        boardLogsScroll = new ScrollView(this);
        boardLogsScroll.setBackground(paint(BACKGROUND, LINE, 10));
        int pad = dp(10);
        boardLogsText = new TextView(this);
        boardLogsText.setPadding(pad, pad, pad, pad);
        boardLogsText.setTextSize(12);
        boardLogsText.setTypeface(Typeface.MONOSPACE);
        boardLogsText.setTextIsSelectable(true);
        boardLogsScroll.addView(boardLogsText);
        add(body, boardLogsScroll, 8, dp(320));
        refreshBoardLogsView();

        boardLogsDialog = new AlertDialog.Builder(this)
                .setTitle(R.string.loracar_board_logs_title)
                .setView(body)
                .setPositiveButton(android.R.string.ok, null)
                .create();
        boardLogsDialog.setOnDismissListener(d -> {
            boardLogsDialog = null;
            boardLogsText = null;
            boardLogsScroll = null;
            boardLogsStatusButton = null;
        });
        boardLogsDialog.show();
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

    private String radioSummary() {
        SharedPreferences prefs = PreferenceManager.getDefaultSharedPreferences(this);
        long frequency = parseLong(prefs.getString(PreferenceKeys.KISS_EXTENSIONS_RADIO_FREQUENCY,
                "433920000"), 433920000L);
        int sf = (int)parseLong(prefs.getString(PreferenceKeys.KISS_EXTENSIONS_RADIO_SF, "7"), 7);
        int power = (int)parseLong(prefs.getString(PreferenceKeys.KISS_EXTENSIONS_RADIO_POWER, "17"), 17);
        boolean ptt = prefs.getBoolean(PreferenceKeys.APP_PTT_MODE, true);
        String bwMode = prefs.getString(PreferenceKeys.APP_BW_MODE, "auto");
        int modeRes;
        if (!ptt) {
            modeRes = R.string.loracar_mode_duplex;
        } else if ("500000".equals(bwMode)) {
            modeRes = R.string.loracar_mode_ptt_500;
        } else if ("250000".equals(bwMode) && sf != 8) {
            modeRes = R.string.loracar_mode_ptt_250;
        } else if (!"125000".equals(bwMode)) {
            modeRes = R.string.loracar_mode_ptt_auto;
        } else {
            modeRes = sf == 8 ? R.string.loracar_mode_ptt_sf8 : R.string.loracar_mode_ptt_sf7;
        }
        String mode = getString(modeRes);
        return getString(R.string.loracar_config_summary,
                String.format(Locale.getDefault(), "%.3f", frequency / 1_000_000.0), sf, power, mode);
    }

    private void updateSettingsSummary() {
        if (signal != null) signal.setText(radioSummary());
    }

    private boolean isEncryptionEnabled() {
        return PreferenceManager.getDefaultSharedPreferences(this)
                .getBoolean(PreferenceKeys.APP_CHANNEL_ENCRYPTION, true);
    }

    private void showLinkSettingsDialog() {
        if (starting || AppService.isRunning) return;
        SharedPreferences prefs = PreferenceManager.getDefaultSharedPreferences(this);
        ScrollView scroll = new ScrollView(this);
        LinearLayout body = column();
        int side = dp(20);
        body.setPadding(side, 0, side, dp(8));
        scroll.addView(body);

        body.addView(label(getString(R.string.loracar_settings_help), 14, MUTED, false));

        SwitchCompat ptt = new SwitchCompat(this);
        ptt.setText(R.string.loracar_ptt_mode);
        ptt.setTextColor(TEXT);
        ptt.setChecked(prefs.getBoolean(PreferenceKeys.APP_PTT_MODE, true));
        add(body, ptt, 12, dp(48));
        body.addView(label(getString(R.string.loracar_ptt_mode_help), 13, MUTED, false));

        SwitchCompat encryption = new SwitchCompat(this);
        encryption.setText(R.string.loracar_encryption);
        encryption.setTextColor(TEXT);
        encryption.setChecked(isEncryptionEnabled());
        add(body, encryption, 12, dp(48));
        body.addView(label(getString(R.string.loracar_encryption_help), 13, MUTED, false));

        TextView frequencyLabel = label(getString(R.string.loracar_settings_frequency), 14, TEXT, true);
        add(body, frequencyLabel, 16, -2);
        EditText frequency = new EditText(this);
        frequency.setSingleLine(true);
        frequency.setInputType(InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_DECIMAL);
        long frequencyHz = parseLong(prefs.getString(PreferenceKeys.KISS_EXTENSIONS_RADIO_FREQUENCY,
                "433920000"), 433920000L);
        frequency.setText(String.format(Locale.US, "%.3f", frequencyHz / 1_000_000.0));
        body.addView(frequency);

        TextView sfLabel = label(getString(R.string.loracar_settings_sf), 14, TEXT, true);
        add(body, sfLabel, 16, -2);
        String[] sfEntries = {"SF7", "SF8"};
        String[] sfValues = {"7", "8"};
        Spinner sf = spinner(sfEntries,
                indexOf(sfValues, prefs.getString(PreferenceKeys.KISS_EXTENSIONS_RADIO_SF, "7"), 0));
        body.addView(sf);

        TextView bwLabel = label(getString(R.string.loracar_settings_bw), 14, TEXT, true);
        add(body, bwLabel, 16, -2);
        String[] bwEntries = {
                getString(R.string.loracar_bw_auto),
                getString(R.string.loracar_bw_500),
                getString(R.string.loracar_bw_250),
                getString(R.string.loracar_bw_125)
        };
        String[] bwValues = {"auto", "500000", "250000", "125000"};
        Spinner bw = spinner(bwEntries,
                indexOf(bwValues, prefs.getString(PreferenceKeys.APP_BW_MODE, "auto"), 0));
        body.addView(bw);

        TextView powerLabel = label(getString(R.string.loracar_settings_power), 14, TEXT, true);
        add(body, powerLabel, 16, -2);
        String[] powerEntries = new String[16];
        String[] powerValues = new String[16];
        for (int i = 0; i < powerEntries.length; i++) {
            int value = i + 2;
            powerEntries[i] = value + " dBm";
            powerValues[i] = Integer.toString(value);
        }
        Spinner power = spinner(powerEntries,
                indexOf(powerValues, prefs.getString(PreferenceKeys.KISS_EXTENSIONS_RADIO_POWER, "17"), 15));
        body.addView(power);

        TextView sourceLabel = label(getString(R.string.loracar_settings_audio_source), 14, TEXT, true);
        add(body, sourceLabel, 16, -2);
        String[] sourceEntries = getResources().getStringArray(R.array.ports_sound_modem_audio_source_entries);
        String[] sourceValues = getResources().getStringArray(R.array.ports_sound_modem_audio_source_values);
        Spinner source = spinner(sourceEntries,
                indexOf(sourceValues, prefs.getString(PreferenceKeys.APP_AUDIO_SOURCE, "7"), 4));
        body.addView(source);

        TextView destinationLabel = label(getString(R.string.loracar_settings_audio_destination), 14, TEXT, true);
        add(body, destinationLabel, 16, -2);
        String[] destinationEntries = getResources().getStringArray(R.array.ports_sound_modem_audio_destination_entries);
        String[] destinationValues = getResources().getStringArray(R.array.ports_sound_modem_audio_destination_values);
        Spinner destination = spinner(destinationEntries,
                indexOf(destinationValues, prefs.getString(PreferenceKeys.APP_AUDIO_DESTINATION, "2"), 1));
        body.addView(destination);

        body.addView(label(getString(R.string.loracar_settings_note), 13, MUTED, false));

        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle(R.string.loracar_settings_title)
                .setView(scroll)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.loracar_key_save, null)
                .create();
        dialog.setOnShowListener(ignored -> dialog.getButton(AlertDialog.BUTTON_POSITIVE)
                .setOnClickListener(view -> {
                    long hz;
                    try {
                        String value = frequency.getText().toString().trim().replace(',', '.');
                        hz = Math.round(Double.parseDouble(value) * 1_000_000.0);
                    } catch (NumberFormatException invalid) {
                        frequency.setError(getString(R.string.loracar_settings_invalid_frequency));
                        return;
                    }
                    if (hz < 430000000L || hz > 440000000L) {
                        frequency.setError(getString(R.string.loracar_settings_invalid_frequency));
                        return;
                    }
                    String selectedBw = bwValues[bw.getSelectedItemPosition()];
                    prefs.edit()
                            .putBoolean(PreferenceKeys.APP_PTT_MODE, ptt.isChecked())
                            .putBoolean(PreferenceKeys.APP_CHANNEL_ENCRYPTION, encryption.isChecked())
                            .putString(PreferenceKeys.APP_BW_MODE, selectedBw)
                            .putString(PreferenceKeys.KISS_EXTENSIONS_RADIO_FREQUENCY, Long.toString(hz))
                            .putString(PreferenceKeys.KISS_EXTENSIONS_RADIO_FREQUENCY_TX, Long.toString(hz))
                            .putBoolean(PreferenceKeys.KISS_EXTENSIONS_RADIO_SPLIT_FREQ, false)
                            .putString(PreferenceKeys.KISS_EXTENSIONS_RADIO_MOD, "0")
                            .putString(PreferenceKeys.KISS_EXTENSIONS_RADIO_BANDWIDTH,
                                    "500000".equals(selectedBw) ? "500000"
                                            : ("250000".equals(selectedBw) ? "250000" : "125000"))
                            .putString(PreferenceKeys.KISS_EXTENSIONS_RADIO_POWER,
                                    powerValues[power.getSelectedItemPosition()])
                            .putString(PreferenceKeys.KISS_EXTENSIONS_RADIO_SF,
                                    sfValues[sf.getSelectedItemPosition()])
                            .putString(PreferenceKeys.KISS_EXTENSIONS_RADIO_CR, "5")
                            .putString(PreferenceKeys.KISS_EXTENSIONS_RADIO_SYNC, "12")
                            .putBoolean(PreferenceKeys.KISS_EXTENSIONS_RADIO_CRC, true)
                            .putString(PreferenceKeys.APP_AUDIO_SOURCE,
                                    sourceValues[source.getSelectedItemPosition()])
                            .putString(PreferenceKeys.APP_AUDIO_DESTINATION,
                                    destinationValues[destination.getSelectedItemPosition()])
                            .apply();
                    updateSettingsSummary();
                    updateControls();
                    dialog.dismiss();
                    Toast.makeText(this, R.string.loracar_settings_saved, Toast.LENGTH_SHORT).show();
                }));
        dialog.show();
    }

    private Spinner spinner(String[] entries, int selection) {
        Spinner spinner = new Spinner(this);
        spinner.setAdapter(new ArrayAdapter<>(this,
                android.R.layout.simple_spinner_dropdown_item, entries));
        spinner.setSelection(selection);
        return spinner;
    }

    private int indexOf(String[] values, String value, int fallback) {
        for (int i = 0; i < values.length; i++) {
            if (values[i].equals(value)) return i;
        }
        return fallback;
    }

    private long parseLong(String value, long fallback) {
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException invalid) {
            return fallback;
        }
    }

    private void showTestAudioDialog() {
        if (starting || AppService.isRunning) return;
        AlertDialog.Builder builder = new AlertDialog.Builder(this)
                .setTitle(R.string.loracar_test_audio_title)
                .setMessage(TestAudioSource.hasAudio()
                        ? getString(R.string.loracar_test_audio_selected, TestAudioSource.name())
                        : getString(R.string.loracar_test_audio_help))
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.loracar_test_audio_choose,
                        (dialog, which) -> loadTestVoice());
        if (TestAudioSource.hasAudio()) {
            builder.setNeutralButton(R.string.loracar_test_audio_disable, (dialog, which) -> {
                TestAudioSource.clear();
                updateControls();
            });
        }
        builder.show();
    }

    private void loadTestVoice() {
        Toast.makeText(this, R.string.loracar_test_audio_loading, Toast.LENGTH_SHORT).show();
        stopTestTts();
        testTts = new TextToSpeech(this, status -> {
            if (status != TextToSpeech.SUCCESS || testTts == null) {
                runOnUiThread(() -> Toast.makeText(this, R.string.loracar_test_audio_failed,
                        Toast.LENGTH_LONG).show());
                stopTestTts();
                return;
            }
            int available = testTts.setLanguage(new Locale("ru", "RU"));
            if (available == TextToSpeech.LANG_MISSING_DATA
                    || available == TextToSpeech.LANG_NOT_SUPPORTED) {
                runOnUiThread(() -> Toast.makeText(this, R.string.loracar_test_audio_no_voice,
                        Toast.LENGTH_LONG).show());
                stopTestTts();
                return;
            }
            File output = new File(getCacheDir(), "loracar_test_voice.wav");
            if (output.exists() && !output.delete()) {
                runOnUiThread(() -> Toast.makeText(this, R.string.loracar_test_audio_failed,
                        Toast.LENGTH_LONG).show());
                stopTestTts();
                return;
            }
            testTts.setOnUtteranceProgressListener(new UtteranceProgressListener() {
                @Override public void onStart(String utteranceId) {}

                @Override public void onDone(String utteranceId) {
                    decodeTestVoice(output);
                }

                @Override public void onError(String utteranceId) {
                    runOnUiThread(() -> Toast.makeText(MainActivity.this,
                            R.string.loracar_test_audio_failed, Toast.LENGTH_LONG).show());
                    stopTestTts();
                }
            });
            int result = testTts.synthesizeToFile(getString(R.string.loracar_test_audio_phrase),
                    new Bundle(), output, "loracar-test-voice");
            if (result != TextToSpeech.SUCCESS) {
                runOnUiThread(() -> Toast.makeText(this, R.string.loracar_test_audio_failed,
                        Toast.LENGTH_LONG).show());
                stopTestTts();
            }
        });
    }

    private void decodeTestVoice(File source) {
        new Thread(() -> {
            try {
                short[] pcm = AudioFileDecoder.decode(getApplicationContext(), Uri.fromFile(source));
                if (pcm.length < 320) throw new IOException("Audio is too short");
                TestAudioSource.set(pcm, getString(R.string.loracar_test_audio_name));
                int seconds = Math.max(1, pcm.length / 8000);
                runOnUiThread(() -> {
                    updateControls();
                    Toast.makeText(this, getString(R.string.loracar_test_audio_ready, seconds),
                            Toast.LENGTH_LONG).show();
                });
            } catch (Exception error) {
                runOnUiThread(() -> Toast.makeText(this,
                        R.string.loracar_test_audio_failed, Toast.LENGTH_LONG).show());
            } finally {
                if (source.exists()) source.delete();
                stopTestTts();
            }
        }, "loracar-test-voice").start();
    }

    private void stopTestTts() {
        TextToSpeech current = testTts;
        testTts = null;
        if (current != null) {
            current.stop();
            current.shutdown();
        }
    }

    private void onVersionClicked() {
        if (updateBusy) return;
        if (pendingUpdate != null && pendingUpdate.versionCode > BuildConfig.VERSION_CODE) {
            showUpdateDialog(pendingUpdate);
        } else {
            checkForUpdates(false);
        }
    }

    private void checkForUpdates(boolean silent) {
        if (updateBusy) return;
        updateBusy = true;
        if (!silent) {
            Toast.makeText(this, R.string.loracar_update_checking, Toast.LENGTH_SHORT).show();
        }
        new Thread(() -> {
            try {
                AppUpdater.ReleaseInfo info = AppUpdater.fetchLatest();
                runOnUiThread(() -> {
                    updateBusy = false;
                    if (isDestroyed()) return;
                    if (info.versionCode > BuildConfig.VERSION_CODE) {
                        pendingUpdate = info;
                        versionLabel.setText(getString(R.string.loracar_update_badge, info.versionName));
                        versionLabel.setTextColor(ADVISE);
                        if (!silent) showUpdateDialog(info);
                    } else if (!silent) {
                        Toast.makeText(this, R.string.loracar_update_none, Toast.LENGTH_SHORT).show();
                    }
                });
            } catch (Exception error) {
                runOnUiThread(() -> {
                    updateBusy = false;
                    if (!silent && !isDestroyed()) {
                        Toast.makeText(this, R.string.loracar_update_failed, Toast.LENGTH_LONG).show();
                    }
                });
            }
        }, "loracar-update-check").start();
    }

    private void showUpdateDialog(AppUpdater.ReleaseInfo info) {
        new AlertDialog.Builder(this)
                .setTitle(R.string.loracar_update_title)
                .setMessage(getString(R.string.loracar_update_message,
                        info.versionName, BuildConfig.VERSION_NAME))
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.loracar_update_install, (d, which) -> installUpdate(info))
                .show();
    }

    private void installUpdate(AppUpdater.ReleaseInfo info) {
        if (updateBusy) return;
        if (!AppUpdater.canInstallPackages(this)) {
            Toast.makeText(this, R.string.loracar_update_permission, Toast.LENGTH_LONG).show();
            startActivity(AppUpdater.installPermissionIntent(this));
            return;
        }
        updateBusy = true;
        versionLabel.setText(R.string.loracar_update_downloading);
        new Thread(() -> {
            try {
                File apk = AppUpdater.downloadAndVerify(getApplicationContext(), info);
                runOnUiThread(() -> {
                    updateBusy = false;
                    if (isDestroyed()) return;
                    versionLabel.setText(getString(R.string.loracar_update_badge, info.versionName));
                    startActivity(AppUpdater.installIntent(this, apk));
                });
            } catch (Exception error) {
                runOnUiThread(() -> {
                    updateBusy = false;
                    if (isDestroyed()) return;
                    versionLabel.setText(pendingUpdate != null
                            ? getString(R.string.loracar_update_badge, pendingUpdate.versionName)
                            : getString(R.string.loracar_version, BuildConfig.VERSION_NAME));
                    Toast.makeText(this, R.string.loracar_update_failed, Toast.LENGTH_LONG).show();
                });
            }
        }, "loracar-update-download").start();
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
