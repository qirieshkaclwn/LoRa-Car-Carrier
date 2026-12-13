package com.radio.codec2talkie.app;

import android.Manifest;
import android.app.Application;
import android.content.Context;
import android.content.SharedPreferences;
import android.media.AudioAttributes;
import android.media.AudioDeviceInfo;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.AudioTrack;
import android.os.Handler;
import android.os.Looper;
import android.os.Message;
import android.os.Process;
import android.os.SystemClock;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.RequiresPermission;
import androidx.preference.PreferenceManager;

import java.io.IOException;
import java.util.Objects;
import java.util.Timer;
import java.util.TimerTask;
import java.util.Arrays;
import java.security.GeneralSecurityException;

import com.radio.codec2talkie.protocol.aprs.tools.AprsIsData;
import com.radio.codec2talkie.protocol.message.TextMessage;
import com.radio.codec2talkie.settings.SettingsWrapper;
import com.radio.codec2talkie.storage.log.LogItem;
import com.radio.codec2talkie.storage.log.LogItemRepository;
import com.radio.codec2talkie.protocol.ProtocolCallback;
import com.radio.codec2talkie.protocol.Protocol;
import com.radio.codec2talkie.protocol.Kiss;
import com.radio.codec2talkie.protocol.ProtocolFactory;
import com.radio.codec2talkie.protocol.position.Position;
import com.radio.codec2talkie.settings.PreferenceKeys;
import com.radio.codec2talkie.storage.message.MessageItem;
import com.radio.codec2talkie.storage.message.MessageItemRepository;
import com.radio.codec2talkie.storage.position.PositionItemRepository;
import com.radio.codec2talkie.storage.station.StationItemRepository;
import com.radio.codec2talkie.tools.AudioTools;
import com.radio.codec2talkie.tools.Dsp;
import com.radio.codec2talkie.transport.Transport;
import com.radio.codec2talkie.transport.TransportFactory;

public class AppWorker extends Thread {

    private static final String TAG = AppWorker.class.getSimpleName();

    private static final int AUDIO_MIN_LEVEL = -70;
    private static final int AUDIO_MAX_LEVEL = 0;
    private static final int RECORDER_SAMPLE_SIZE = 16000;
    private static final int AUDIO_SAMPLE_SIZE = 8000;
    private static final int AUDIO_RESAMPLE_COEFFICIENT = 2;
    ///private static final float MIC_GAIN = 0.5f;
    private static final int AUDIO_LOW_CUTOFF_FREQUENCY_HZ = 300;
    private static final int AUDIO_HIGH_CUTOFF_FREQUENCY_HZ = 3400;

    private static final int PROCESS_INTERVAL_MS = 10;
    private static final int MESSAGE_RETRY_INTERVAL_MS = 30000;
    private static final int LISTEN_AFTER_MS = 1500;

    private static final long MSG_RETRY_INTERVAL_MS = 45000;

    private boolean _needTransmission = false;
    private AppMessage _currentStatus = AppMessage.EV_DISCONNECTED;

    private final Protocol _protocol;
    private final Transport _transport;
    private final CallLink callLink;
    private RadioQuality.Signal pendingSignal;
    private final EncryptedCallPackets callPackets;
    private CallAudio callAudio;
    private IOException callReceiveError;
    private int previousAudioMode = AudioManager.MODE_NORMAL;
    private boolean callAudioMode;
    private boolean callSpeakerSelected;

    // input data, bt -> audio
    private AudioTrack _systemAudioPlayer;

    // output data., mic -> bt
    private AudioRecord _systemAudioRecorder;
    private short[] _recordAudioBuffer;
    private short[] _resampleAudioBuffer;
    private Dsp _dsp;

    // callbacks
    private final Handler _onWorkerStateChanged;
    private volatile Handler _onMessageReceived;
    private volatile boolean stopRequested;
    private final Timer _processPeriodicTimer;
    private final Timer _messageRetryPeriodicTimer;

    // listen timer
    private Timer _listenTimer;

    // storage integration
    private final LogItemRepository _logItemRepository;
    private final MessageItemRepository _messageItemRepository;
    private final PositionItemRepository _positionItemRepository;
    private final StationItemRepository _stationItemRepository;

    private final Context _context;
    /** @noinspection FieldCanBeLocal*/
    private final SharedPreferences _sharedPreferences;

    @RequiresPermission(Manifest.permission.RECORD_AUDIO)
    AppWorker(TransportFactory.TransportType transportType, Handler onWorkerStateChanged,
              Context context, EncryptedCallPackets sessionPackets) throws IOException {
        _onWorkerStateChanged = onWorkerStateChanged;

        _context = context;
        _sharedPreferences = PreferenceManager.getDefaultSharedPreferences(_context);

        _logItemRepository = new LogItemRepository((Application)context);
        _messageItemRepository = new MessageItemRepository((Application)context);
        _positionItemRepository = new PositionItemRepository((Application)context);
        _stationItemRepository = new StationItemRepository((Application)context);

        _transport = TransportFactory.create(transportType, context);
        if (transportType == TransportFactory.TransportType.BLE) {
            _protocol = new Kiss();
            boolean encrypted = _sharedPreferences.getBoolean(PreferenceKeys.APP_CHANNEL_ENCRYPTION, true);
            boolean pttMode = _sharedPreferences.getBoolean(PreferenceKeys.APP_PTT_MODE, true);
            boolean pttHighRate = !"8".equals(_sharedPreferences.getString(PreferenceKeys.KISS_EXTENSIONS_RADIO_SF, "7"));
            String bwPref = _sharedPreferences.getString(PreferenceKeys.APP_BW_MODE, "auto");
            CallLink.BwMode bwMode = "500000".equals(bwPref) ? CallLink.BwMode.FIXED_500
                    : ("250000".equals(bwPref) ? CallLink.BwMode.FIXED_250
                            : ("125000".equals(bwPref) ? CallLink.BwMode.FIXED_125 : CallLink.BwMode.AUTO));
            callPackets = encrypted ? (sessionPackets != null ? sessionPackets : loadCallPackets(context)) : null;
            callLink = new CallLink(new CallLink.Wire() {
                @Override public void send(byte[] packet) throws IOException {
                    try {
                        int type = packet.length > 6 ? (packet[6] & 0xff) : -1;
                        int s24 = packet.length >= 3 ? (((packet[0] & 0xff) << 16) | ((packet[1] & 0xff) << 8) | (packet[2] & 0xff)) : -1;
                        byte[] wireBytes = encrypted ? callPackets.seal(packet) : packet;
                        Log.i(TAG, "TX type=" + type + " s24=" + Integer.toHexString(s24)
                                + " len=" + wireBytes.length + " enc=" + encrypted);
                        _protocol.sendData(null, null, null, wireBytes);
                    } catch (GeneralSecurityException error) {
                        throw new IOException("Could not authenticate the packet", error);
                    }
                }
                @Override public void play(byte[] voice, CallLink.VoiceCodec codec) {
                    Log.i(TAG, "PLAY codec=" + codec + " len=" + voice.length);
                    callAudio.play(voice, codec);
                }
                @Override public void endPttPlayback() {
                    callAudio.endPttPlayback();
                }
                @Override public byte[] takeVoice(CallLink.VoiceCodec codec) {
                    return callAudio.takeVoice(codec);
                }
                @Override public void stateChanged(CallLink.State state) {
                    Log.i(TAG, "STATE " + state + " bw=" + callLink.bandwidthHz());
                    updateCallState(state);
                }
                @Override public void setBandwidth(int bandwidthHz) throws IOException {
                    Log.i(TAG, "SET_BW " + bandwidthHz);
                    ((Kiss)_protocol).setRadioBandwidth(bandwidthHz);
                }
                @Override public void bandwidthChanged(int bandwidthHz) {
                    Log.i(TAG, "BW_CHANGED " + bandwidthHz);
                    sendCallStateMessage(callLink.state());
                }
            }, encrypted, pttMode, pttHighRate, bwMode);
        } else {
            _protocol = ProtocolFactory.create(context);
            callLink = null;
            callPackets = null;
        }

        int audioSource = Integer.parseInt(_sharedPreferences.getString(PreferenceKeys.APP_AUDIO_SOURCE, "6"));
        int audioDestination = Integer.parseInt(_sharedPreferences.getString(PreferenceKeys.APP_AUDIO_DESTINATION, "1"));
        constructSystemAudioDevices(transportType, audioSource, audioDestination);
        _processPeriodicTimer = new Timer();
        _messageRetryPeriodicTimer = new Timer();
    }

    EncryptedCallPackets sessionPackets() {
        return callPackets;
    }

    private static EncryptedCallPackets loadCallPackets(Context context) throws IOException {
        try {
            byte[] key = CallKeyStore.load(context);
            try {
                return new EncryptedCallPackets(key);
            } finally {
                Arrays.fill(key, (byte) 0);
            }
        } catch (GeneralSecurityException | IllegalArgumentException invalidKey) {
            throw new IOException("Call key unavailable", invalidKey);
        }
    }

    @RequiresPermission(Manifest.permission.RECORD_AUDIO)
    private void constructSystemAudioDevices(TransportFactory.TransportType transportType, int audioSource, int audioDestination) {
        int _audioRecorderMinBufferSize = AudioRecord.getMinBufferSize(
                RECORDER_SAMPLE_SIZE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT);
        _systemAudioRecorder = new AudioRecord(
                audioSource,
                RECORDER_SAMPLE_SIZE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                4 * _audioRecorderMinBufferSize);
        _dsp = new Dsp(AUDIO_SAMPLE_SIZE, AUDIO_LOW_CUTOFF_FREQUENCY_HZ, AUDIO_HIGH_CUTOFF_FREQUENCY_HZ);

        int _audioPlayerMinBufferSize = AudioTrack.getMinBufferSize(
                AUDIO_SAMPLE_SIZE,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT);
        _systemAudioPlayer = new AudioTrack.Builder()
                .setAudioAttributes(new AudioAttributes.Builder()
                        .setUsage(audioDestination)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build())
                .setAudioFormat(new AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(AUDIO_SAMPLE_SIZE)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build())
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setBufferSizeInBytes((callLink == null ? 10 : 8) * _audioPlayerMinBufferSize)
                .build();

        if (callLink != null && android.os.Build.VERSION.SDK_INT >= 31
                && _systemAudioPlayer.getState() == AudioTrack.STATE_INITIALIZED) {
            _systemAudioPlayer.setStartThresholdInFrames(Math.min(640, _systemAudioPlayer.getBufferSizeInFrames()));
        }

        // Use built in mic and speaker for speech when sound modem is in use
        if (transportType == TransportFactory.TransportType.SOUND_MODEM) {
            selectBuiltinMicAndSpeakerEarpiece(audioDestination != AudioAttributes.USAGE_VOICE_COMMUNICATION);
        }
    }

    private void selectBuiltinMicAndSpeakerEarpiece(boolean isSpeakerOutput) {
        AudioManager audioManager = (AudioManager)_context.getSystemService(Context.AUDIO_SERVICE);

        for (AudioDeviceInfo inputDevice : audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS)) {
            boolean isBuiltIn = inputDevice.getType() == AudioDeviceInfo.TYPE_BUILTIN_MIC;
            Log.i(TAG, "input device: " + isBuiltIn + " " + inputDevice.getProductName() + " " + inputDevice.getType());
            if (isBuiltIn) {
                boolean isSet = _systemAudioRecorder.setPreferredDevice(inputDevice);
                if (!isSet)
                    Log.w(TAG, "cannot select input " + inputDevice.getProductName());
                break;
            }
        }

        for (AudioDeviceInfo outputDevice : audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)) {
            boolean isBuiltIn = outputDevice.getType() == (isSpeakerOutput ? AudioDeviceInfo.TYPE_BUILTIN_SPEAKER : AudioDeviceInfo.TYPE_BUILTIN_EARPIECE);
            Log.i(TAG, "output device: " + isBuiltIn + " " + outputDevice.getProductName() + " " + outputDevice.getType());
            if (isBuiltIn) {
                boolean isSet = _systemAudioPlayer.setPreferredDevice(outputDevice);
                if (!isSet)
                    Log.w(TAG, "cannot select output " + outputDevice.getProductName());
                break;
            }
        }
    }

    public static int getAudioMinLevel() {
        return AUDIO_MIN_LEVEL;
    }

    public static int getAudioMaxLevel() {
        return AUDIO_MAX_LEVEL;
    }

    public String getTransportName() {
        return _transport.name();
    }

    public void toggleVoiceChannel() {
        Handler handler = _onMessageReceived;
        if (handler != null && callLink != null) handler.sendEmptyMessage(AppMessage.CMD_TOGGLE_VOICE_CHANNEL.toInt());
    }

    void rejoinPtt() {
        if (!stopRequested && callLink != null && callLink.isPttMode()) toggleVoiceChannel();
    }

    public void togglePacketTest() {
        Handler handler = _onMessageReceived;
        if (handler != null && callLink != null) handler.sendEmptyMessage(AppMessage.CMD_TOGGLE_PACKET_TEST.toInt());
    }

    public void setPttTalking(boolean talking) {
        Handler handler = _onMessageReceived;
        if (handler != null && callLink != null) {
            handler.sendMessage(handler.obtainMessage(
                    talking ? AppMessage.CMD_PTT_START.toInt() : AppMessage.CMD_PTT_STOP.toInt()));
        }
    }

    public void requestBoardStatus() {
        Handler handler = _onMessageReceived;
        if (handler != null) {
            handler.sendEmptyMessage(AppMessage.CMD_REQUEST_BOARD_LOG.toInt());
        }
    }

    private void updateCallState(CallLink.State state) {
        AudioManager audio = (AudioManager)_context.getSystemService(Context.AUDIO_SERVICE);
        if (state.isActive() && !callLink.isPacketTest()) {
            if (audio != null && !callAudioMode) {
                previousAudioMode = audio.getMode();
                audio.setMode(AudioManager.MODE_IN_COMMUNICATION);
                callAudioMode = true;
                if (_systemAudioPlayer.getAudioAttributes().getUsage() == AudioAttributes.USAGE_VOICE_COMMUNICATION) {
                    selectCallSpeaker(audio);
                }
            }
            callAudio.setTransmitAllowed(!state.isPtt() || state == CallLink.State.PTT_TALKING);
            callAudio.start();
        } else {
            callAudio.setTransmitAllowed(false);
            callAudio.stop();
            restoreAudioMode(audio);
        }
        sendCallStateMessage(state);
    }

    private void sendCallStateMessage(CallLink.State state) {
        int bwCode = 0;
        int packedInfo = 0;
        if (callLink != null) {
            bwCode = callLink.bandwidthHz() == CallLink.BW_500 ? 2
                    : (callLink.bandwidthHz() == CallLink.BW_250 ? 1 : 0);
            packedInfo = (callLink.activeCodec().ordinal() & 0xff) | (bwCode << 8);
        }
        Message message = _onWorkerStateChanged.obtainMessage(
                AppMessage.EV_CALL_STATE.toInt(), state.ordinal(), packedInfo);
        message.sendToTarget();
    }

    private void selectCallSpeaker(AudioManager audio) {
        if (android.os.Build.VERSION.SDK_INT >= 31) {
            AudioDeviceInfo current = audio.getCommunicationDevice();
            if (current != null && current.getType() != AudioDeviceInfo.TYPE_BUILTIN_EARPIECE) return;
            for (AudioDeviceInfo device : audio.getAvailableCommunicationDevices()) {
                if (device.getType() == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER) {
                    callSpeakerSelected = audio.setCommunicationDevice(device);
                    return;
                }
            }
        } else if (!audio.isSpeakerphoneOn() && !audio.isWiredHeadsetOn() && !audio.isBluetoothScoOn()) {
            audio.setSpeakerphoneOn(true);
            callSpeakerSelected = true;
        }
    }

    private void restoreAudioMode(AudioManager audio) {
        if (callAudioMode && audio != null) {
            if (callSpeakerSelected) {
                if (android.os.Build.VERSION.SDK_INT >= 31) {
                    audio.clearCommunicationDevice();
                } else {
                    audio.setSpeakerphoneOn(false);
                }
                callSpeakerSelected = false;
            }
            audio.setMode(previousAudioMode);
            callAudioMode = false;
        }
    }

    public void startReceive() {
        _needTransmission = false;
    }

    public void startTransmit() {
        _needTransmission = true;
    }

    public void stopRunning() {
        stopRequested = true;
        Handler handler = _onMessageReceived;
        if (handler != null) handler.sendEmptyMessage(AppMessage.CMD_QUIT.toInt());
    }

    public void sendPositionToTnc(Position position) {
        if (_currentStatus == AppMessage.EV_DISCONNECTED) return;
        Message msg = new Message();
        msg.what = AppMessage.CMD_SEND_LOCATION_TO_TNC.toInt();
        msg.obj = position;
        Log.i(TAG, String.format("Position sent: %s, lat: %f, lon: %f, course: %f, speed: %f, alt: %f",
                position.maidenHead, position.latitude, position.longitude,
                position.bearingDegrees, position.speedMetersPerSecond, position.altitudeMeters));
        _onMessageReceived.sendMessage(msg);
    }

    public void sendTextMessage(TextMessage textMessage) {
        Message msg = Message.obtain();
        msg.what = AppMessage.CMD_SEND_MESSAGE.toInt();
        msg.obj = textMessage;
        _onMessageReceived.sendMessage(msg);
    }

    private void sendStatusUpdate(AppMessage newStatus, String note) {

        if (newStatus != _currentStatus) {
            _currentStatus = newStatus;
            Message msg = Message.obtain();
            msg.what = newStatus.toInt();
            if (note != null) {
                msg.obj = note;
            }
            _onWorkerStateChanged.sendMessage(msg);
        }
        if (newStatus != AppMessage.EV_LISTENING) {
            restartListening();
        }
    }

    private void sendRxRadioLevelUpdate(int rssi, int snr) {
        Message msg = Message.obtain();
        msg.what = AppMessage.EV_RX_RADIO_LEVEL.toInt();
        msg.arg1 = rssi;
        msg.arg2 = snr;
        _onWorkerStateChanged.sendMessage(msg);
    }

    private void sendTelemetryUpdate(int batVoltage) {
        Message msg = Message.obtain();
        msg.what = AppMessage.EV_TELEMETRY.toInt();
        msg.arg1 = batVoltage;
        _onWorkerStateChanged.sendMessage(msg);
    }
    private void sendRxAudioLevelUpdate(short [] pcmAudioSamples) {
        Message msg = Message.obtain();
        msg.what = AppMessage.EV_RX_LEVEL.toInt();
        msg.arg1 = AudioTools.getSampleLevelDb(pcmAudioSamples);
        _onWorkerStateChanged.sendMessage(msg);
    }

    private void sendTxAudioLevelUpdate(short [] pcmAudioSamples) {
        Message msg = Message.obtain();
        msg.what = AppMessage.EV_TX_LEVEL.toInt();
        msg.arg1 = AudioTools.getSampleLevelDb(pcmAudioSamples);
        _onWorkerStateChanged.sendMessage(msg);
    }

    private void recordAndSendAudioFrame() throws IOException {
        _systemAudioRecorder.read(_recordAudioBuffer, 0, _recordAudioBuffer.length);
        _dsp.audioFilterBandpass(_recordAudioBuffer, _recordAudioBuffer.length);
        _dsp.downSamplePcm(_recordAudioBuffer, _resampleAudioBuffer, RECORDER_SAMPLE_SIZE, AUDIO_SAMPLE_SIZE);
        //_dsp.adjustPcmGain(_resampleAudioBuffer, MIC_GAIN);
        _protocol.sendPcmAudio(null, null, _resampleAudioBuffer);
    }

    private final ProtocolCallback _protocolCallback = new ProtocolCallback() {
        @Override
        protected void onReceivePosition(Position position) {
            Log.i(TAG, String.format("Position received: %s→%s, %s, lat: %f, lon: %f, course: %f, speed: %f, alt: %f, sym: %s, range: %.2f, status: %s, comment: %s",
                    position.srcCallsign, position.dstCallsign, position.maidenHead, position.latitude, position.longitude,
                    position.bearingDegrees, position.speedMetersPerSecond, position.altitudeMeters,
                    position.symbolCode, position.rangeMiles, position.status, position.comment));
            _positionItemRepository.upsertPositionItem(position.toPositionItem(false));
            _stationItemRepository.upsertStationItem(position.toStationItem());

            String note = (position.srcCallsign == null ? "UNK" : position.srcCallsign) + "→" +
                    (position.dstCallsign == null ? "UNK" : position.dstCallsign);
            sendStatusUpdate(AppMessage.EV_POSITION_RECEIVED, note);
        }

        @Override
        protected void onReceivePcmAudio(String src, String dst, short[] pcmFrame) {
            String note = (src == null ? "UNK" : src) + "→" + (dst == null ? "UNK" : dst);
            sendStatusUpdate(AppMessage.EV_VOICE_RECEIVED, note);
            sendRxAudioLevelUpdate(pcmFrame);
            if (_systemAudioPlayer.getPlayState() != AudioTrack.PLAYSTATE_PLAYING)
                _systemAudioPlayer.play();
            _systemAudioPlayer.write(pcmFrame, 0, pcmFrame.length);
            _systemAudioPlayer.stop();
        }

        @Override
        protected void onReceiveCompressedAudio(String src, String dst, byte[] audioFrame) {
            if (callLink != null) {
                // The firmware sends a signal report just before the KISS data frame.
                // Consume it even if this frame fails authentication or replay checks.
                RadioQuality.Signal signal = pendingSignal;
                pendingSignal = null;
                try {
                    boolean diagnosticReplay = callLink.isTesting() && callPackets != null
                            && callPackets.hasSeenNonce(audioFrame);
                    byte[] packet = callPackets == null ? audioFrame
                            : callPackets.open(audioFrame, diagnosticReplay);
                    if (packet == null) {
                        Log.w(TAG, "RX drop key/hmac/replay rawLen=" + audioFrame.length);
                    } else {
                        int type = packet.length > 6 ? (packet[6] & 0xff) : -1;
                        int s24 = packet.length >= 3 ? (((packet[0] & 0xff) << 16) | ((packet[1] & 0xff) << 8) | (packet[2] & 0xff)) : -1;
                        Log.i(TAG, "RX type=" + type + " s24=" + Integer.toHexString(s24)
                                + " len=" + packet.length + " state=" + callLink.state()
                                + " bw=" + callLink.bandwidthHz());
                        callLink.receive(packet, SystemClock.elapsedRealtime(), diagnosticReplay, signal);
                    }
                } catch (IOException error) {
                    callReceiveError = error;
                } catch (GeneralSecurityException error) {
                    callReceiveError = new IOException("Could not authenticate the packet", error);
                }
            }
        }

        @Override
        protected void onReceiveTextMessage(TextMessage textMessage) {
            String note = (textMessage.src == null ? "UNK" : textMessage.src) + "→" +
                    (textMessage.dst == null ? "UNK" : textMessage.dst);
            sendStatusUpdate(AppMessage.EV_TEXT_MESSAGE_RECEIVED, note + ": " + textMessage.text);

            MessageItem messageItem = textMessage.toMessageItem(false);
            // mark source message as acked
            if (textMessage.isAutoReply()) {
                _messageItemRepository.ackMessageItem(messageItem);
            // insert new incoming message
            } else if (!SettingsWrapper.isMyCallsign(_sharedPreferences, textMessage.src)) {
                _messageItemRepository.upsertMessageItem(messageItem);
                // ack text message if needed
                if (textMessage.shouldAcknowledge(_context)) {
                    TextMessage ackMessage = textMessage.getAckMessage();
                    ackMessage.needsRetry = SettingsWrapper.isMessageAckEnabled(_sharedPreferences);
                    sendTextMessage(ackMessage);
                    _messageItemRepository.ackMessageItem(messageItem);
                }
            }
            Log.i(TAG, "message received: " + textMessage.text);
        }

        @Override
        protected void onReceiveData(String src, String dst, String path, byte[] data) {
            String note = (src == null ? "UNK" : src) + "→" + (dst == null ? "UNK" : dst);
            sendStatusUpdate(AppMessage.EV_DATA_RECEIVED, note);
        }

        @Override
        protected void onReceiveSignalLevel(short rssi, short snr) {
            Log.i(TAG, "RX_SIGNAL rssi=" + rssi + " snr=" + snr);
            if (callLink != null) pendingSignal = new RadioQuality.Signal(rssi, snr, SystemClock.elapsedRealtime());
            sendRxRadioLevelUpdate(rssi, snr);
        }

        @Override
        protected void onReceiveTelemetry(int batVoltage) {
            sendTelemetryUpdate(batVoltage);
        }

        @Override
        protected void onReceiveLog(String logData) {
            Log.i("LoRaBoardLog", logData);
            storeLogData(logData, false);
            Message msg = _onWorkerStateChanged.obtainMessage(AppMessage.EV_BOARD_LOG.toInt(), logData);
            msg.sendToTarget();
        }

        @Override
        protected void onTransmitPcmAudio(String src, String dst, short[] frame) {
            String note = (src == null ? "UNK" : src) + "→" + (dst == null ? "UNK" : dst);
            sendStatusUpdate(AppMessage.EV_TRANSMITTED_VOICE, note);
            sendTxAudioLevelUpdate(frame);
        }

        @Override
        protected void onTransmitCompressedAudio(String src, String dst, byte[] frame) {
            Log.w(TAG, "onTransmitCompressedAudio is not supported");
        }

        @Override
        protected void onTransmitTextMessage(TextMessage textMessage) {
            String note = (textMessage.src == null ? "UNK" : textMessage.src) + "→" +
                    (textMessage.dst == null ? "UNK" : textMessage.dst);
            sendStatusUpdate(AppMessage.EV_TEXT_MESSAGE_TRANSMITTED, note);
            if (!textMessage.isAutoReply()) {
                MessageItem messageItem = textMessage.toMessageItem(true);
                _messageItemRepository.upsertMessageItem(messageItem);
            }
            Log.i(TAG, "message sent: " + textMessage.text);
        }

        @Override
        protected void onTransmitPosition(Position position) {
            _positionItemRepository.upsertPositionItem(position.toPositionItem(true));
            _stationItemRepository.upsertStationItem(position.toStationItem());
        }

        @Override
        protected void onTransmitData(String src, String dst, String path, byte[] data) {
            String note = (src == null ? "UNK" : src) + "→" + (dst == null ? "UNK" : dst);
            sendStatusUpdate(AppMessage.EV_TRANSMITTED_VOICE, note);
        }

        @Override
        protected void onTransmitLog(String logData) {
            Log.i(TAG, "TX-LOG: " + logData);
            storeLogData(logData, true);
        }

        @Override
        protected void onProtocolRxError() {
            pendingSignal = null;
            sendStatusUpdate(AppMessage.EV_RX_ERROR, null);
            Log.e(TAG, "Protocol RX error");
        }

        @Override
        protected void onProtocolTxError() {
            sendStatusUpdate(AppMessage.EV_TX_ERROR, null);
            Log.e(TAG, "Protocol TX error");
        }
    };

    private void storeLogData(String logData, boolean isTransmit) {
        AprsIsData aprsIsData = AprsIsData.fromString(logData);
        if (aprsIsData != null) {
            LogItem logItem = new LogItem();
            logItem.setTimestampEpoch(System.currentTimeMillis());
            logItem.setIsTransmit(isTransmit);
            logItem.setSrcCallsign(aprsIsData.src);
            logItem.setLogLine(logData);
            _logItemRepository.insertLogItem(logItem);
            _stationItemRepository.upsertStationItem(logItem.toStationItem());
            if (aprsIsData.hasThirdParty()) {
                LogItem logItemThirdParty = new LogItem();
                logItemThirdParty.setTimestampEpoch(System.currentTimeMillis());
                logItemThirdParty.setIsTransmit(isTransmit);
                logItemThirdParty.setSrcCallsign(aprsIsData.thirdParty.src);
                logItemThirdParty.setLogLine(aprsIsData.thirdParty.convertToString(true));
                _logItemRepository.insertLogItem(logItemThirdParty);
                _stationItemRepository.upsertStationItem(logItemThirdParty.toStationItem());
            }
        }
    }

    private void restartListening() {
        cancelListening();
        startListening();
    }

    private void startListening() {
        if (_currentStatus == AppMessage.EV_LISTENING) {
            return;
        }
        _listenTimer = new Timer();
        _listenTimer.schedule(new TimerTask() {
            @Override
            public void run() {
                onListening();
            }
        }, LISTEN_AFTER_MS);
    }

    private void cancelListening() {
        try {
            if (_listenTimer != null) {
                _listenTimer.cancel();
                _listenTimer.purge();
            }
        } catch (IllegalStateException e) {
            e.printStackTrace();
        }
    }

    private void onListening() {
        sendRxAudioLevelUpdate(null);
        sendTxAudioLevelUpdate(null);
        sendRxRadioLevelUpdate(0, 0);
        sendStatusUpdate(AppMessage.EV_LISTENING, null);
    }

    private void processRecordPlaybackToggle() throws IOException {
        // playback -> recording
        if (_needTransmission && _systemAudioRecorder.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) {
            _systemAudioPlayer.stop();
            _systemAudioRecorder.startRecording();
            sendRxAudioLevelUpdate(null);
        }
        // recording -> playback
        if (!_needTransmission && _systemAudioRecorder.getRecordingState() == AudioRecord.RECORDSTATE_RECORDING) {
            _protocol.flush();
            _systemAudioRecorder.stop();
            sendTxAudioLevelUpdate(null);
        }
    }

    private void cleanup() {
        Log.i(TAG, "cleanup() started");
        cancelListening();
        _processPeriodicTimer.cancel();
        _messageRetryPeriodicTimer.cancel();
        if (callAudio != null) {
            callAudio.close();
            restoreAudioMode((AudioManager)_context.getSystemService(Context.AUDIO_SERVICE));
        }
        try {
            _systemAudioRecorder.stop();
        } catch (IllegalStateException ignored) {}
        _systemAudioRecorder.release();

        try {
            _systemAudioPlayer.stop();
        } catch (IllegalStateException ignored) {}
        _systemAudioPlayer.release();

        try {
            _protocol.flush();
        } catch (IOException e) {
            e.printStackTrace();
        }
        _protocol.close();
        try {
            _transport.close();
        } catch (IOException e) {
            e.printStackTrace();
        }
        Log.i(TAG, "cleanup() completed");
    }

    private void processRxTx() throws IOException {
        if (callLink != null) {
            _protocol.receive();
            if (callReceiveError != null) throw callReceiveError;
            if (callLink.state().isActive() && !callLink.isPacketTest()) callAudio.tick();
            long now = SystemClock.elapsedRealtime();
            callLink.tick(now);
            if (callLink.isPacketTest()) {
                if (callLink.reportPacketTest(now)) {
                    PacketTest test = callLink.packetTest();
                    Message report = _onWorkerStateChanged.obtainMessage(AppMessage.EV_PACKET_TEST.toInt(),
                            callLink.isTesting() ? 1 : 0, callLink.packetTestSecondsLeft(now));
                    report.getData().putInt("sent", test.sent);
                    report.getData().putInt("received", test.received);
                    report.getData().putInt("missing", test.missing());
                    report.getData().putInt("outOfOrder", test.outOfOrder);
                    report.getData().putInt("duplicates", test.duplicates);
                    report.sendToTarget();
                }
                return;
            }
            CallLink.Metrics metrics = callLink.metrics(now);
            if (metrics != null) {
                Message message = _onWorkerStateChanged.obtainMessage(AppMessage.EV_CHANNEL_METRICS.toInt(),
                        metrics.receiveBps, metrics.sendBps);
                message.getData().putInt("missed", metrics.missedPercent);
                message.getData().putInt("rtt", metrics.roundTripMs);
                message.sendToTarget();
            }
            return;
        }
        processRecordPlaybackToggle();

        // recording
        if (_systemAudioRecorder.getRecordingState() == AudioRecord.RECORDSTATE_RECORDING) {
            recordAndSendAudioFrame();
        } else {
            // playback
            if (_protocol.receive()) {
                sendStatusUpdate(AppMessage.EV_RECEIVING, null);
            }
        }
    }

    private void quitProcessing() {
        Log.i(TAG, "quitProcessing()");
        _processPeriodicTimer.cancel();
        _processPeriodicTimer.purge();
        _messageRetryPeriodicTimer.cancel();
        _messageRetryPeriodicTimer.purge();
        Objects.requireNonNull(Looper.myLooper()).quitSafely();
    }

    private void onWorkerIncomingMessage(Message msg) {
        try {
            switch (AppMessage.values()[msg.what]) {
                case CMD_PROCESS:
                    processRxTx();
                    break;
                case CMD_TOGGLE_PACKET_TEST:
                    callLink.togglePacketTest(SystemClock.elapsedRealtime());
                    break;
                case CMD_TOGGLE_VOICE_CHANNEL:
                    if (callLink.isTesting()) break;
                    callLink.toggle(SystemClock.elapsedRealtime());
                    break;
                case CMD_PTT_START:
                    if (!callLink.isTesting()) callLink.setPttTalking(true, SystemClock.elapsedRealtime());
                    break;
                case CMD_PTT_STOP:
                    if (!callLink.isTesting()) callLink.setPttTalking(false, SystemClock.elapsedRealtime());
                    break;
                case CMD_REQUEST_BOARD_LOG:
                    if (_protocol instanceof Kiss) ((Kiss) _protocol).requestBoardStatus();
                    break;
                case CMD_QUIT:
                    quitProcessing();
                    break;
                case CMD_SEND_LOCATION_TO_TNC:
                    _protocol.sendPosition((Position) msg.obj);
                    break;
                case CMD_SEND_MESSAGE:
                    TextMessage textMessage = (TextMessage) msg.obj;
                    _protocol.sendTextMessage(textMessage);
                    break;
                case CMD_RETRY_MESSAGE:
                    long maxRetryCount = _sharedPreferences.getLong(PreferenceKeys.APRS_IS_MSG_RETRY_CNT, 1);
                    Log.i(TAG, "Retrying message sending");
                    for (MessageItem retryMessageItem : _messageItemRepository.getMessagesToRetry(maxRetryCount, MSG_RETRY_INTERVAL_MS)) {
                        _protocol.sendTextMessage(TextMessage.fromMessageItem(retryMessageItem));
                    }
                    break;
                default:
                    break;
            }
        } catch (IOException | IllegalStateException | SecurityException e) {
            Log.e(TAG, "Audio/link error", e);
            quitProcessing();
        }
    }

    private void startWorkerMessageHandler() {
        // message handler
        _onMessageReceived = new Handler(Objects.requireNonNull(Looper.myLooper())) {
            @Override
            public void handleMessage(@NonNull Message msg) {
                onWorkerIncomingMessage(msg);
            }
        };
        // periodic audio processing
        _processPeriodicTimer.schedule(new TimerTask() {
            @Override
            public void run() {
                Message msg = new Message();
                msg.what = AppMessage.CMD_PROCESS.toInt();
                _onMessageReceived.sendMessage(msg);
            }
        }, 0, PROCESS_INTERVAL_MS);
        // periodic message retries if enabled
        if (SettingsWrapper.isMessageAckEnabled(_sharedPreferences)) {
            _messageRetryPeriodicTimer.schedule(new TimerTask() {
                @Override
                public void run() {
                    Message msg = new Message();
                    msg.what = AppMessage.CMD_RETRY_MESSAGE.toInt();
                    _onMessageReceived.sendMessage(msg);
                }
            }, 0, MESSAGE_RETRY_INTERVAL_MS);
        }
    }

    @Override
    public void run() {
        Log.i(TAG, "Starting message loop");
        android.os.Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO);
        Looper.prepare();

        try {
            _protocol.initialize(_transport, _context, _protocolCallback);
            if (callLink != null) {
                callAudio = new CallAudio(_systemAudioRecorder, _systemAudioPlayer);
                callAudio.setPttMode(callLink.isPttMode());
                if (TestAudioSource.hasAudio()) callAudio.setTestAudio(TestAudioSource.copyPcm());
            } else {
                _systemAudioPlayer.play();
                _recordAudioBuffer = new short[AUDIO_RESAMPLE_COEFFICIENT * _protocol.getPcmAudioRecordBufferSize()];
                _resampleAudioBuffer = new short[_protocol.getPcmAudioRecordBufferSize()];
            }
            startWorkerMessageHandler();
            if (!stopRequested) {
                sendStatusUpdate(AppMessage.EV_CONNECTED, null);
                Looper.loop();
            }
        } catch (IOException | RuntimeException e) {
            Log.e(TAG, "Failed to start voice link", e);
        }

        cleanup();
        _onWorkerStateChanged.sendEmptyMessage(AppMessage.EV_DISCONNECTED.toInt());
        Log.i(TAG, "Exiting message loop");
    }
}
