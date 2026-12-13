package com.radio.codec2talkie.app;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.bluetooth.BluetoothDevice;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.Binder;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Message;
import android.os.Messenger;
import android.os.PowerManager;
import android.os.RemoteException;
import android.os.SystemClock;
import android.util.Log;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;
import androidx.core.app.ActivityCompat;
import androidx.core.app.NotificationCompat;
import androidx.core.app.NotificationManagerCompat;
import androidx.preference.PreferenceManager;

import com.radio.codec2talkie.MainActivity;
import com.radio.codec2talkie.R;
import com.radio.codec2talkie.connect.BleConnectActivity;
import com.radio.codec2talkie.connect.BleGattWrapper;
import com.radio.codec2talkie.connect.BleHandler;
import com.radio.codec2talkie.protocol.message.TextMessage;
import com.radio.codec2talkie.settings.PreferenceKeys;
import com.radio.codec2talkie.storage.message.MessageItemActivity;
import com.radio.codec2talkie.tracker.Tracker;
import com.radio.codec2talkie.tracker.TrackerFactory;
import com.radio.codec2talkie.transport.TransportFactory;

import java.io.IOException;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

public class AppService extends Service {

    public static TransportFactory.TransportType transportType;
    public static boolean isRunning = false;

    private static final String TAG = AppService.class.getSimpleName();

    private final int SERVICE_NOTIFICATION_ID = 1;
    private final int VOICE_NOTIFICATION_ID = 2;
    /** @noinspection FieldCanBeLocal*/
    private final int MESSAGE_NOTIFICATION_ID = 3;

    private AppWorker _appWorker;
    private Messenger _callbackMessenger;
    private Tracker _tracker;
    private NotificationManager _notificationManager;
    private PowerManager.WakeLock _serviceWakeLock;

    private boolean _voiceNotificationsEnabled = false;

    private static final int MAX_BOARD_LOGS = 250;
    private boolean voiceReady;
    private boolean stopping;
    private boolean destroyed;
    private boolean leavingPtt;
    private EncryptedCallPackets sessionPackets;
    private BleReconnect reconnect;
    private BluetoothDevice reconnectDevice;
    private BleGattWrapper pendingGatt;
    private final Handler bleEvents = new Handler(Looper.getMainLooper(), this::onBleEvent);
    private CallLink.State callState = CallLink.State.IDLE;
    private int callRadioInfo;
    private final ArrayDeque<String> boardLogs = new ArrayDeque<>();
    private final SimpleDateFormat logClock = new SimpleDateFormat("HH:mm:ss", Locale.getDefault());

    public synchronized List<String> getBoardLogs() {
        return new ArrayList<>(boardLogs);
    }

    public synchronized void clearBoardLogs() {
        boardLogs.clear();
    }

    public void requestBoardStatus() {
        if (_appWorker != null) _appWorker.requestBoardStatus();
    }

    private synchronized void appendBoardLog(String line) {
        if (line == null || line.isEmpty()) return;
        if (boardLogs.size() >= MAX_BOARD_LOGS) boardLogs.removeFirst();
        boardLogs.addLast(logClock.format(new Date()) + "  " + line);
    }

    public CallLink.State getCallState() {
        return callState;
    }

    public int getCallRadioInfo() {
        return callRadioInfo;
    }

    public void toggleVoiceChannel() {
        if (voiceReady && _appWorker != null) {
            leavingPtt = callState.isPtt();
            _appWorker.toggleVoiceChannel();
        }
    }

    public void togglePacketTest() {
        if (_appWorker != null) _appWorker.togglePacketTest();
    }

    public void setPttTalking(boolean talking) {
        if (_appWorker != null) _appWorker.setPttTalking(talking);
    }

    private void updateCall(CallLink.State state) {
        callState = state;
        if (state == CallLink.State.IDLE) leavingPtt = false;
        int text;
        switch (state) {
            case WAITING: text = R.string.loracar_channel_waiting; break;
            case ACTIVE: text = R.string.loracar_channel_active; break;
            case ACTIVE_LOW: text = R.string.loracar_channel_active_low; break;
            case ACTIVE_MEDIUM: text = R.string.loracar_channel_active_medium; break;
            case PTT_READY: text = R.string.loracar_ptt_ready; break;
            case PTT_TALKING: text = R.string.loracar_sending; break;
            case PTT_RECEIVING: text = R.string.loracar_receiving; break;
            default: text = R.string.loracar_ready;
        }
        if (_notificationManager != null) showServiceNotification(text, R.drawable.ic_app_action);
    }

    public boolean isVoiceReady() {
        return voiceReady;
    }

    public int reconnectAttempt() {
        return reconnect == null ? 0 : reconnect.attempt();
    }

    private final IBinder _binder  = new AppServiceBinder();

    public class AppServiceBinder extends Binder {
        public AppService getService() {
            return AppService.this;
        }
    }

    public String getTransportName() {
        if (reconnect != null) return BleHandler.getName();
        if (_appWorker != null) {
            return _appWorker.getTransportName();
        } else {
            return "";
        }
    }

    public void startTransmit() {
        if (_appWorker != null)
            _appWorker.startTransmit();
    }

    public void startReceive() {
        if (_appWorker != null)
            _appWorker.startReceive();
    }

    public void sendPosition() {
        Message msg = Message.obtain();
        msg.what = AppMessage.CMD_SEND_SINGLE_TRACKING.toInt();
        _onProcess.sendMessage(msg);
    }

    public void startTracking() {
        Message msg = Message.obtain();
        msg.what = AppMessage.CMD_START_TRACKING.toInt();
        _onProcess.sendMessage(msg);
    }

    public void stopTracking() {
        Message msg = Message.obtain();
        msg.what = AppMessage.CMD_STOP_TRACKING.toInt();
        _onProcess.sendMessage(msg);
    }

    public void sendTextMessage(TextMessage textMessage) {
        if (_appWorker != null)
            _appWorker.sendTextMessage(textMessage);
    }

    public boolean isTracking() {
        if (_tracker == null) return false;
        return _tracker.isTracking();
    }

    public void stopRunning() {
        Log.i(TAG, "stopRunning()");
        if (stopping) return;
        stopping = true;
        cancelReconnect();
        if (_appWorker != null) {
            _appWorker.stopRunning();
        } else {
            _onProcess.sendEmptyMessage(AppMessage.EV_DISCONNECTED.toInt());
        }
    }

    @Override
    public void onRebind(Intent intent) {
        Log.i(TAG, "onRebind()");
        super.onRebind(intent);
    }

    @Override
    public boolean onUnbind(Intent intent) {
        Log.i(TAG, "onUnbind()");
        _callbackMessenger = null;
        return true;
    }

    @Nullable
    @Override
    public IBinder onBind(Intent intent) {
        Log.i(TAG, "onBind()");
        return _binder;
    }

    @SuppressLint("WakelockTimeout")
    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        Log.i(TAG, "onStartCommand()");

        // update callback from new intent
        Bundle extras = intent.getExtras();
        assert extras != null;
        _callbackMessenger = (Messenger) extras.get("callback");

        // create if not running
        if (isRunning) {
            Log.i(TAG, "Not starting app service, already running");
        } else {
            _notificationManager = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            assert _notificationManager != null;
            SharedPreferences _sharedPreferences = PreferenceManager.getDefaultSharedPreferences(this);

            _voiceNotificationsEnabled = _sharedPreferences.getBoolean(PreferenceKeys.APP_NOTIFICATIONS_VOICE, false);

            String trackerName = _sharedPreferences.getString(PreferenceKeys.APRS_LOCATION_SOURCE, "manual");
            _tracker = TrackerFactory.create(trackerName);
            _tracker.initialize(getApplicationContext(), position -> { if (_appWorker != null) _appWorker.sendPositionToTnc(position); });

            Notification notification = buildServiceNotification(getString(R.string.loracar_ready), R.drawable.ic_app_action);
            startForeground(SERVICE_NOTIFICATION_ID, notification);

            PowerManager powerManager = (PowerManager) getSystemService(POWER_SERVICE);

            boolean noCpuSleep = _sharedPreferences.getBoolean(PreferenceKeys.APP_NO_CPU_SLEEP, false);
            if (noCpuSleep) {
                _serviceWakeLock = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "App::Service");
                _serviceWakeLock.acquire();
            }

            isRunning = true;
            stopping = false;

            transportType = (TransportFactory.TransportType) extras.get("transportType");
            assert transportType != null;
            startAppWorker();

            Log.i(TAG, "App service started");
        }

        return START_NOT_STICKY;
    }

    @Override
    public void onDestroy() {
        destroyed = true;
        stopping = true;
        cancelReconnect();
        if (_appWorker != null) _appWorker.stopRunning();
        if (_serviceWakeLock != null && _serviceWakeLock.isHeld()) _serviceWakeLock.release();
        _serviceWakeLock = null;
        voiceReady = false;
        isRunning = false;
        super.onDestroy();
    }

    private boolean hasLinkPermissions() {
        return ActivityCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
                && (transportType != TransportFactory.TransportType.BLE || Build.VERSION.SDK_INT < 31
                || ActivityCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED);
    }

    private boolean recoverLostBle() {
        if (stopping || _appWorker == null || transportType != TransportFactory.TransportType.BLE) return false;
        BleGattWrapper old = BleHandler.getGatt();
        BluetoothDevice device = old == null ? null : old.lostDevice();
        if (device == null || !hasLinkPermissions()) return false;
        if (reconnect == null) {
            reconnect = new BleReconnect(SystemClock.elapsedRealtime(), leavingPtt ? CallLink.State.IDLE : callState);
            reconnectDevice = device;
            // Keep the authenticated packet replay window while rebuilding the transport.
            sessionPackets = _appWorker.sessionPackets();
        }
        _appWorker = null;
        BleHandler.setGatt(null);
        callState = CallLink.State.IDLE;
        voiceReady = false;
        scheduleReconnect();
        return true;
    }

    private void clearAttempt() {
        bleEvents.removeCallbacksAndMessages(null);
        if (pendingGatt != null) pendingGatt.close();
        pendingGatt = null;
    }

    private void cancelReconnect() {
        clearAttempt();
        reconnect = null;
        reconnectDevice = null;
        sessionPackets = null;
    }

    private void scheduleReconnect() {
        clearAttempt();
        if (stopping || reconnect == null) return;
        int delay = reconnect.nextDelay(SystemClock.elapsedRealtime());
        if (delay < 0 || !hasLinkPermissions()) {
            cancelReconnect();
            _onProcess.sendEmptyMessage(AppMessage.EV_DISCONNECTED.toInt());
            return;
        }
        int attempt = reconnect.attempt();
        String text = getString(R.string.loracar_reconnecting, attempt);
        appendBoardLog(text);
        _notificationManager.notify(SERVICE_NOTIFICATION_ID, buildServiceNotification(text, R.drawable.ic_app_action));
        _onProcess.obtainMessage(AppMessage.EV_RECONNECTING.toInt(), attempt, 0).sendToTarget();
        bleEvents.postDelayed(this::connectAgain, delay);
    }

    private void connectAgain() {
        if (stopping || reconnect == null) return;
        long timeout = reconnect.timeout(SystemClock.elapsedRealtime());
        if (timeout == 0 || !hasLinkPermissions()) {
            scheduleReconnect();
            return;
        }
        pendingGatt = new BleGattWrapper(getApplicationContext(), bleEvents);
        bleEvents.postDelayed(this::scheduleReconnect, timeout);
        pendingGatt.connect(reconnectDevice);
    }

    private boolean onBleEvent(Message message) {
        // A callback posted just before a timeout must not adopt a newer connection.
        if (stopping || pendingGatt == null || message.obj != pendingGatt) return true;
        if (message.what == BleConnectActivity.BT_SERVICES_DISCOVERED && pendingGatt.isReady()
                && reconnect.timeout(SystemClock.elapsedRealtime()) > 0) {
            bleEvents.removeCallbacksAndMessages(null);
            BleHandler.setGatt(pendingGatt);
            pendingGatt = null;
            startAppWorker();
        } else {
            scheduleReconnect();
        }
        return true;
    }

    @SuppressLint("MissingPermission")
    private void startAppWorker() {

        try {
            if (!hasLinkPermissions()) throw new IOException("Missing permission for the voice link");
            Log.i(TAG, "Started app worker: " + transportType.toString());

            if (transportType == TransportFactory.TransportType.BLE && BleHandler.getGatt() == null) {
                throw new IOException("No selected Bluetooth device");
            }
            _appWorker = new AppWorker(transportType, _onProcess, getApplicationContext(), sessionPackets);
            _appWorker.start();

        } catch (IOException | RuntimeException e) {
            Log.e(TAG, "Could not start voice link", e);
            if (transportType == TransportFactory.TransportType.BLE && BleHandler.getGatt() != null) {
                BleHandler.getGatt().close();
            }
            Toast.makeText(AppService.this, R.string.worker_failed_to_start_processing, Toast.LENGTH_LONG).show();
            _onProcess.sendEmptyMessage(AppMessage.EV_DISCONNECTED.toInt());
        }
    }

    private void deliverToParent(Message msg) {
        if (_callbackMessenger != null) {
            Message sendMsg = new Message();
            sendMsg.copyFrom(msg);
            try {
                _callbackMessenger.send(sendMsg);
            } catch (RemoteException unavailable) {
                _callbackMessenger = null;
            }
        }
    }

    private final Handler _onProcess = new Handler(Objects.requireNonNull(Looper.myLooper())) {
        @Override
        public void handleMessage(@NonNull Message msg) {
            if (destroyed || !isRunning) return;
            AppMessage event = AppMessage.values()[msg.what];
            if (event == AppMessage.EV_DISCONNECTED && recoverLostBle()) return;
            if (stopping && event != AppMessage.EV_DISCONNECTED) return;
            deliverToParent(msg);
            switch (event) {
                case EV_CONNECTED:
                    boolean rejoinPtt = reconnect != null && reconnect.rejoinPtt;
                    if (reconnect == null) clearBoardLogs();
                    cancelReconnect();
                    voiceReady = true;
                    updateCall(CallLink.State.IDLE);
                    if (rejoinPtt) _appWorker.rejoinPtt();
                    break;
                case EV_BOARD_LOG:
                    appendBoardLog((String) msg.obj);
                    break;
                case EV_CALL_STATE:
                    callRadioInfo = msg.arg2;
                    updateCall(CallLink.State.values()[msg.arg1]);
                    break;
                case EV_DISCONNECTED:
                    cancelReconnect();
                    if (transportType == TransportFactory.TransportType.BLE) BleHandler.setGatt(null);
                    callState = CallLink.State.IDLE;
                    voiceReady = false;
                    isRunning = false;
                    _appWorker = null;
                    _tracker.stopTracking();
                    if (_serviceWakeLock != null && _serviceWakeLock.isHeld()) _serviceWakeLock.release();
                    _serviceWakeLock = null;
                    stopForeground(true);
                    stopSelf();
                    break;
                case EV_VOICE_RECEIVED:
                    showVoiceNotification(R.string.app_notifications_voice_title, R.string.app_notifications_voice_summary);
                    break;
                case EV_TEXT_MESSAGE_RECEIVED:
                    showMessageNotification(R.string.app_notifications_text_title, (String)msg.obj);
                    break;
                case EV_LISTENING:
                    hideVoiceNotification();
                    break;
                case CMD_SEND_SINGLE_TRACKING:
                    _tracker.sendPosition();
                    break;
                case CMD_START_TRACKING:
                    showServiceNotification(R.string.app_service_notif_text_tracking, R.drawable.ic_app_action);
                    _tracker.startTracking();
                    Message startedTrackingMessage = Message.obtain();
                    startedTrackingMessage.what = AppMessage.EV_STARTED_TRACKING.toInt();
                    deliverToParent(startedTrackingMessage);
                    break;
                case CMD_STOP_TRACKING:
                    showServiceNotification(R.string.app_service_notif_text_ptt_ready, R.drawable.ic_app_action);
                    _tracker.stopTracking();
                    Message stoppedTrackingMessage = Message.obtain();
                    stoppedTrackingMessage.what = AppMessage.EV_STOPPED_TRACKING.toInt();
                    deliverToParent(stoppedTrackingMessage);
                    break;
                default:
                    break;
            }
        }
    };

    private void showServiceNotification(int resId, int iconResId) {
        String text = getString(resId);
        _notificationManager.notify(SERVICE_NOTIFICATION_ID, buildServiceNotification(text, iconResId));
    }

    private void showVoiceNotification(int titleResId, int textResId) {
        if (!MainActivity.isPaused || !_voiceNotificationsEnabled) return;
        String title = getString(titleResId);
        String text = getString(textResId);
        _notificationManager.notify(VOICE_NOTIFICATION_ID, buildFullScreenNotification(title, text));
    }

    private void showMessageNotification(int titleResId, String note) {
        if (!MessageItemActivity.isPaused || !_voiceNotificationsEnabled) return;
        String title = getString(titleResId);
        _notificationManager.notify(MESSAGE_NOTIFICATION_ID, buildMessageNotification(title, note));
    }

    private void hideVoiceNotification() {
        if (!_voiceNotificationsEnabled) return;
        _notificationManager.cancel(VOICE_NOTIFICATION_ID);
    }

    @RequiresApi(Build.VERSION_CODES.O)
    private String createNotificationChannel(String channelId, String channelName, int importance) {
        NotificationChannel channel = new NotificationChannel(channelId, channelName, NotificationManager.IMPORTANCE_LOW);
        channel.setImportance(importance);
        channel.setLockscreenVisibility(Notification.VISIBILITY_PUBLIC);
        _notificationManager.createNotificationChannel(channel);
        return channelId;
    }

    private Notification buildServiceNotification(String text, int iconResId) {
        String channelId = "";
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
            channelId = createNotificationChannel("alpha", "Service", NotificationManager.IMPORTANCE_LOW);

        Intent notificationIntent = new Intent(getApplicationContext(), MainActivity.class);
        notificationIntent.setFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent intent = PendingIntent.getActivity(getApplicationContext(), 0,
                notificationIntent, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);

        return new NotificationCompat.Builder(this, channelId)
                .setOngoing(true)
                .setSmallIcon(iconResId)
                .setContentTitle(getString(R.string.app_service_notif_title))
                .setContentText(text)
                .setPriority(NotificationManagerCompat.IMPORTANCE_LOW)
                .setCategory(NotificationCompat.CATEGORY_SERVICE)
                .setChannelId(channelId)
                .setContentIntent(intent)
                .setOnlyAlertOnce(true)
                .build();
    }

    private Notification buildFullScreenNotification(String title, String text) {
        String channelId = "";
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
            channelId = createNotificationChannel("beta", "Voice", NotificationManager.IMPORTANCE_HIGH);

        Intent fullScreenIntent = new Intent(this, MainActivity.class);
        PendingIntent fullScreenPendingIntent = PendingIntent.getActivity(this, 0,
                fullScreenIntent, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);

        return new NotificationCompat.Builder(this, channelId)
                .setContentTitle(title)
                .setContentText(text)
                .setSmallIcon(R.drawable.ic_app_action)
                .setChannelId(channelId)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setCategory(NotificationCompat.CATEGORY_CALL)
                .setFullScreenIntent(fullScreenPendingIntent, true)
                .setAutoCancel(true)
                .build();
    }

    private Notification buildMessageNotification(String title, String text) {
        String channelId = "";
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
            channelId = createNotificationChannel("gamma", "Message", NotificationManager.IMPORTANCE_HIGH);

        // extract group name from the note
        String[] srcDstText = text.split(": ");
        String groupName = srcDstText[0].split("→")[1];

        Intent notificationIntent = new Intent(this, MessageItemActivity.class);
        notificationIntent.putExtra("groupName", groupName);
        notificationIntent.setFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent pendingIntent = PendingIntent.getActivity(this, 0,
                notificationIntent, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);

        return new NotificationCompat.Builder(this, channelId)
                .setContentTitle(title)
                .setContentText(text)
                .setSmallIcon(R.drawable.ic_app_action)
                .setChannelId(channelId)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setCategory(NotificationCompat.CATEGORY_MESSAGE)
                .setContentIntent(pendingIntent)
                .setAutoCancel(true)
                .build();
    }
}
