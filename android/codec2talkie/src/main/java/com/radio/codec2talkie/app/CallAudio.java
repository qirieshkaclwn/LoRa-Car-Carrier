/* Nonblocking audio for LoRa Car calls, GPL-2.0. */
package com.radio.codec2talkie.app;

import android.media.AudioDeviceInfo;
import android.media.AudioRecord;
import android.media.AudioTrack;
import android.media.audiofx.AcousticEchoCanceler;
import android.media.audiofx.AutomaticGainControl;
import android.media.audiofx.NoiseSuppressor;
import android.os.Build;
import android.os.SystemClock;
import android.util.Log;

import com.radio.codec2talkie.tools.Dsp;
import com.radio.opus.Opus;
import com.ustadmobile.codec2.Codec2;

import java.util.ArrayDeque;
import java.util.Arrays;

final class CallAudio {
    private static final String TAG = "LoRaCallAudio";
    private static final int QUEUE_BLOCKS = 104;
    private static final int FRAMES_PER_PACKET = 18;
    private static final int OPUS_FRAME_SAMPLES = 480;
    private static final int OPUS_BLOCKS_PER_FRAME = OPUS_FRAME_SAMPLES / 160;
    private static final int OPUS_MAX_FRAMES = 4;
    private static final int OPUS_HQ_MAX_FRAMES = 2;
    private static final int OPUS_MAX_VOICE = 236;
    private static final int OPUS_BITRATE = 7200;
    private static final int OPUS_HQ_BITRATE = 11000;
    private static final int LOW_FRAME_BITS = 18;
    private static final int MEDIUM_FRAME_BITS = 28;
    private static final int RECORDER_SAMPLE_RATE = 16000;
    private static final int VOICE_SAMPLE_RATE = 8000;
    private static final int BLOCK_SAMPLES = 160;
    private static final int AUDIO_LOW_CUTOFF_HZ = 120;
    private static final int AUDIO_HIGH_CUTOFF_HZ = 3200;
    private static final float[] PLC_DECAY = {0.65f, 0.40f, 0.20f};

    private final AudioRecord microphone;
    private final AudioTrack speaker;
    private final long txOpusHq = Opus.create(VOICE_SAMPLE_RATE, 1, Opus.OPUS_APPLICATION_VOIP, OPUS_HQ_BITRATE, 10);
    private final long rxOpusHq = Opus.create(VOICE_SAMPLE_RATE, 1, Opus.OPUS_APPLICATION_VOIP, OPUS_HQ_BITRATE, 10);
    private final long txOpus = Opus.create(VOICE_SAMPLE_RATE, 1, Opus.OPUS_APPLICATION_VOIP, OPUS_BITRATE, 10);
    private final long rxOpus = Opus.create(VOICE_SAMPLE_RATE, 1, Opus.OPUS_APPLICATION_VOIP, OPUS_BITRATE, 10);
    private final long txHigh = Codec2.create(Codec2.CODEC2_MODE_3200);
    private final long rxHigh = Codec2.create(Codec2.CODEC2_MODE_3200);
    private final long tx = Codec2.create(Codec2.CODEC2_MODE_1300);
    private final long rx = Codec2.create(Codec2.CODEC2_MODE_1300);
    private final long txMedium = Codec2.create(Codec2.CODEC2_MODE_700C);
    private final long rxMedium = Codec2.create(Codec2.CODEC2_MODE_700C);
    private final long txLow = Codec2.create(Codec2.CODEC2_MODE_450);
    private final long rxLow = Codec2.create(Codec2.CODEC2_MODE_450);
    private final int frameSizeHigh = Codec2.getBitsSize(txHigh);
    private final int frameSize = Codec2.getBitsSize(tx);
    private final short[] input = new short[BLOCK_SAMPLES * 2];
    private final short[] filtered = new short[input.length];
    private final short[] blockPcm = new short[BLOCK_SAMPLES];
    private final short[] pairPcm = new short[BLOCK_SAMPLES * 2];
    private final short[] opusPcm = new short[OPUS_FRAME_SAMPLES];
    // JNI passes the output array length to opus_encode as max_data_bytes.
    // Leave one length byte per frame and never encode a frame we cannot send.
    private final byte[] opusScratch = new byte[OPUS_MAX_VOICE / OPUS_MAX_FRAMES - 1];
    private final byte[] opusHqScratch = new byte[OPUS_MAX_VOICE / OPUS_HQ_MAX_FRAMES - 1];
    private final short[] lastDecodedBlock = new short[BLOCK_SAMPLES];
    private final short[] concealment = new short[BLOCK_SAMPLES];
    private final Dsp dsp = new Dsp(RECORDER_SAMPLE_RATE,
            AUDIO_LOW_CUTOFF_HZ, AUDIO_HIGH_CUTOFF_HZ);
    private final char[] encodedHigh = new char[frameSizeHigh];
    private final char[] encoded = new char[frameSize];
    private final char[] encodedLow = new char[3];
    private final char[] encodedMedium = new char[4];
    private final ArrayDeque<short[]> captured = new ArrayDeque<>();
    private final ArrayDeque<short[]> playback = new ArrayDeque<>();
    private int inputSize;
    private int outputOffset;
    private boolean active;
    private boolean pttMode;
    private boolean transmitAllowed = true;
    private long lastRxOpusHandle;
    private int opusConcealCount;
    private final PlayoutBuffer playout = new PlayoutBuffer();
    private int concealmentOffset;
    private int concealStep;
    private int concealedFrames;
    private int underrunsAtStart;
    private short lastOutputSample;
    private short[] testPcm;
    private boolean testMode;
    private long testStartedAt;
    private int testProducedSamples;
    private int testPosition;
    private int capturedFrames;
    private int decodedFrames;
    private int writtenSamples;
    private int inputPeak;
    private int outputPeak;
    private AcousticEchoCanceler echoCanceler;
    private NoiseSuppressor noiseSuppressor;
    private AutomaticGainControl gainControl;

    CallAudio(AudioRecord microphone, AudioTrack speaker) {
        this.microphone = microphone;
        this.speaker = speaker;
    }

    void setPttMode(boolean enabled) {
        pttMode = enabled;
        transmitAllowed = !enabled;
    }

    void setTransmitAllowed(boolean allowed) {
        if (pttMode && allowed != transmitAllowed) {
            transmitAllowed = allowed;
            if (allowed) {
                captured.clear();
                inputSize = 0;
                testStartedAt = 0;
                testProducedSamples = 0;
                playback.clear();
                outputOffset = 0;
                playout.end(SystemClock.elapsedRealtime());
                playout.drained();
                concealmentOffset = 0;
                concealStep = PLC_DECAY.length;
            }
        }
    }

    void setTestAudio(short[] samples) {
        testPcm = samples == null ? null : samples.clone();
        testMode = testPcm != null && testPcm.length >= BLOCK_SAMPLES * 2;
        if (!testMode) testPcm = null;
    }

    void start() {
        if (active) return;
        if (!testMode) {
            int sessionId = microphone.getAudioSessionId();
            if (AcousticEchoCanceler.isAvailable()) {
                echoCanceler = AcousticEchoCanceler.create(sessionId);
                if (echoCanceler != null) echoCanceler.setEnabled(true);
            }
            if (NoiseSuppressor.isAvailable()) {
                noiseSuppressor = NoiseSuppressor.create(sessionId);
                if (noiseSuppressor != null) noiseSuppressor.setEnabled(true);
            }
            if (AutomaticGainControl.isAvailable()) {
                gainControl = AutomaticGainControl.create(sessionId);
                if (gainControl != null) gainControl.setEnabled(true);
            }
        }
        speaker.play();
        if (!testMode) microphone.startRecording();
        Log.i(TAG, "Call audio start: testMode=" + testMode + " ptt=" + pttMode
                + " micRate=" + microphone.getSampleRate()
                + " spkRate=" + speaker.getSampleRate());
        active = true;
        capturedFrames = decodedFrames = writtenSamples = inputPeak = outputPeak = 0;
        concealedFrames = 0;
        lastRxOpusHandle = 0;
        opusConcealCount = 0;
        concealStep = PLC_DECAY.length;
        Arrays.fill(lastDecodedBlock, (short) 0);
        underrunsAtStart = Build.VERSION.SDK_INT >= 24 ? speaker.getUnderrunCount() : 0;
        testStartedAt = 0;
        testProducedSamples = 0;
        testPosition = 0;
    }

    void stop() {
        if (active) {
            AudioDeviceInfo route = speaker.getRoutedDevice();
            Log.i(TAG, "Call audio: capturedFrames=" + capturedFrames + " inputPeak=" + inputPeak
                    + " decodedFrames=" + decodedFrames + " outputPeak=" + outputPeak
                    + " writtenSamples=" + writtenSamples + " playedFrames=" + speaker.getPlaybackHeadPosition()
                    + " concealedFrames=" + concealedFrames
                    + " underruns=" + (Build.VERSION.SDK_INT >= 24 ? speaker.getUnderrunCount() - underrunsAtStart : -1)
                    + " outputDeviceType=" + (route == null ? "unavailable" : route.getType()));
            active = false;
        }
        if (microphone.getRecordingState() == AudioRecord.RECORDSTATE_RECORDING) microphone.stop();
        if (speaker.getPlayState() == AudioTrack.PLAYSTATE_PLAYING) speaker.pause();
        if (speaker.getState() == AudioTrack.STATE_INITIALIZED) speaker.flush();
        if (echoCanceler != null) {
            echoCanceler.release();
            echoCanceler = null;
        }
        if (noiseSuppressor != null) {
            noiseSuppressor.release();
            noiseSuppressor = null;
        }
        if (gainControl != null) {
            gainControl.release();
            gainControl = null;
        }
        inputSize = outputOffset = 0;
        playout.reset();
        concealmentOffset = 0;
        concealStep = PLC_DECAY.length;
        lastOutputSample = 0;
        captured.clear();
        playback.clear();
    }

    void tick() {
        if (testMode) {
            if (!pttMode || transmitAllowed) {
                long now = SystemClock.elapsedRealtime();
                if (testStartedAt == 0) testStartedAt = now;
                int targetSamples = (int)((now - testStartedAt) * VOICE_SAMPLE_RATE / 1000L);
                while (testProducedSamples + BLOCK_SAMPLES <= targetSamples) {
                    if (testPosition + BLOCK_SAMPLES > testPcm.length) testPosition = 0;
                    System.arraycopy(testPcm, testPosition, blockPcm, 0, BLOCK_SAMPLES);
                    testPosition += BLOCK_SAMPLES;
                    testProducedSamples += BLOCK_SAMPLES;
                    for (short sample : blockPcm) inputPeak = Math.max(inputPeak, Math.abs(sample));
                    capturedFrames++;
                    if (captured.size() == QUEUE_BLOCKS) captured.removeFirst();
                    captured.addLast(blockPcm.clone());
                }
            }
        } else if (microphone.getRecordingState() == AudioRecord.RECORDSTATE_RECORDING) {
            int count = microphone.read(input, inputSize, input.length - inputSize, AudioRecord.READ_NON_BLOCKING);
            if (count > 0) inputSize += count;
            if (inputSize == input.length) {
                if (!pttMode || transmitAllowed) {
                    System.arraycopy(input, 0, filtered, 0, input.length);
                    dsp.audioFilterBandpass(filtered, filtered.length);
                    dsp.downSamplePcm(filtered, blockPcm, RECORDER_SAMPLE_RATE, VOICE_SAMPLE_RATE);
                    dsp.levelSpeech(blockPcm);
                    for (short sample : blockPcm) inputPeak = Math.max(inputPeak, Math.abs(sample));
                    capturedFrames++;
                    if (captured.size() == QUEUE_BLOCKS) captured.removeFirst();
                    captured.addLast(blockPcm.clone());
                }
                inputSize = 0;
            }
        }

        if (pttMode && transmitAllowed) return;
        if (!playout.ready(SystemClock.elapsedRealtime())) return;
        if (concealmentOffset != 0 && !writeConcealment()) return;
        while (!playback.isEmpty()) {
            short[] block = playback.peekFirst();
            int written = speaker.write(block, outputOffset, block.length - outputOffset,
                    AudioTrack.WRITE_NON_BLOCKING);
            if (written <= 0) break;
            lastOutputSample = block[outputOffset + written - 1];
            writtenSamples += written;
            outputOffset += written;
            if (outputOffset == block.length) {
                playback.removeFirst();
                outputOffset = 0;
            }
        }
        // The Java queue can be empty while AudioTrack is still playing. Fill
        // only a short gap near the playback head with smooth PLC decay.
        long queuedSamples = writtenSamples - (speaker.getPlaybackHeadPosition() & 0xffffffffL);
        if (playback.isEmpty() && queuedSamples <= BLOCK_SAMPLES / 2) {
            if (pttMode && concealStep > PLC_DECAY.length) {
                playout.drained();
                return;
            }
            if (!playout.ended() && lastRxOpusHandle != 0 && opusConcealCount < 2) {
                int samples = Opus.decode(lastRxOpusHandle, null, opusPcm, OPUS_FRAME_SAMPLES);
                if (samples == OPUS_FRAME_SAMPLES) {
                    opusConcealCount++;
                    concealedFrames += OPUS_BLOCKS_PER_FRAME;
                    for (int k = 0; k < OPUS_BLOCKS_PER_FRAME; k++) {
                        short[] blk = Arrays.copyOfRange(opusPcm, k * BLOCK_SAMPLES, (k + 1) * BLOCK_SAMPLES);
                        System.arraycopy(blk, 0, lastDecodedBlock, 0, BLOCK_SAMPLES);
                        playback.addLast(blk);
                    }
                    return;
                }
            }
            if (!playout.ended() && concealStep < PLC_DECAY.length) {
                float gain = PLC_DECAY[concealStep++];
                for (int i = 0; i < concealment.length; i++) {
                    concealment[i] = (short) Math.round(lastDecodedBlock[i] * gain);
                }
            } else {
                if (pttMode) concealStep = PLC_DECAY.length + 1;
                for (int i = 0; i < concealment.length; i++) {
                    int fade = Math.max(0, 40 - i);
                    concealment[i] = (short)(lastOutputSample * fade / 40);
                }
            }
            writeConcealment();
        }
    }

    private boolean writeConcealment() {
        int written = speaker.write(concealment, concealmentOffset,
                concealment.length - concealmentOffset, AudioTrack.WRITE_NON_BLOCKING);
        if (written <= 0) return false;
        lastOutputSample = concealment[concealmentOffset + written - 1];
        writtenSamples += written;
        concealmentOffset += written;
        if (concealmentOffset < concealment.length) return false;
        concealmentOffset = 0;
        concealedFrames++;
        return true;
    }

    byte[] takeVoice(CallLink.VoiceCodec codec) {
        if (codec == CallLink.VoiceCodec.OPUS_HQ) {
            return encodeOpus(txOpusHq, OPUS_HQ_MAX_FRAMES, opusHqScratch);
        }
        if (codec == CallLink.VoiceCodec.OPUS) {
            return encodeOpus(txOpus, OPUS_MAX_FRAMES, opusScratch);
        }
        if (codec == CallLink.VoiceCodec.HIGH) {
            int frames = Math.min(captured.size(), FRAMES_PER_PACKET);
            byte[] result = new byte[frames * frameSizeHigh];
            for (int i = 0; i < frames; i++) {
                short[] frame = captured.removeFirst();
                Codec2.encode(txHigh, frame, encodedHigh);
                for (int j = 0; j < frameSizeHigh; j++) result[i * frameSizeHigh + j] = (byte) encodedHigh[j];
            }
            return result;
        }
        boolean packed = codec != CallLink.VoiceCodec.NORMAL;
        int bits = codec == CallLink.VoiceCodec.MEDIUM ? MEDIUM_FRAME_BITS : LOW_FRAME_BITS;
        long encoder = codec == CallLink.VoiceCodec.MEDIUM ? txMedium : txLow;
        char[] packedFrame = codec == CallLink.VoiceCodec.MEDIUM ? encodedMedium : encodedLow;
        int frames = Math.min(captured.size() / 2, FRAMES_PER_PACKET);
        byte[] result = new byte[packed ? (frames * bits + 7) / 8 : frames * frameSize];
        for (int i = 0; i < frames; i++) {
            short[] first = captured.removeFirst();
            short[] second = captured.removeFirst();
            System.arraycopy(first, 0, pairPcm, 0, BLOCK_SAMPLES);
            System.arraycopy(second, 0, pairPcm, BLOCK_SAMPLES, BLOCK_SAMPLES);
            if (packed) {
                Codec2.encode(encoder, pairPcm, packedFrame);
                for (int bit = 0; bit < bits; bit++) {
                    int destination = i * bits + bit;
                    int value = (packedFrame[bit / 8] >> (7 - bit % 8)) & 1;
                    result[destination / 8] |= (byte)(value << (7 - destination % 8));
                }
            } else {
                Codec2.encode(tx, pairPcm, encoded);
                for (int j = 0; j < frameSize; j++) result[i * frameSize + j] = (byte) encoded[j];
            }
        }
        return result;
    }

    void play(byte[] voice, CallLink.VoiceCodec codec) {
        if (pttMode && transmitAllowed) return;
        if (codec == CallLink.VoiceCodec.OPUS_HQ) {
            if (rxOpusHq != 0) decodeOpus(rxOpusHq, OPUS_HQ_MAX_FRAMES, voice, codec);
            return;
        }
        if (codec == CallLink.VoiceCodec.OPUS) {
            if (rxOpus != 0) decodeOpus(rxOpus, OPUS_MAX_FRAMES, voice, codec);
            return;
        }
        lastRxOpusHandle = 0;
        if (codec == CallLink.VoiceCodec.HIGH) {
            int frames = voice.length / frameSizeHigh;
            if (frames == 0 || frames > FRAMES_PER_PACKET || voice.length != frames * frameSizeHigh) return;
            playout.packet(SystemClock.elapsedRealtime(), codec, frames * 20, pttMode);
            for (int i = 0; i < frames; i++) {
                short[] block = new short[BLOCK_SAMPLES];
                int start = i * frameSizeHigh;
                Codec2.decode(rxHigh, block, Arrays.copyOfRange(voice, start, start + frameSizeHigh));
                enqueueDecodedBlock(block);
            }
            return;
        }
        boolean packed = codec != CallLink.VoiceCodec.NORMAL;
        int bits = codec == CallLink.VoiceCodec.MEDIUM ? MEDIUM_FRAME_BITS : LOW_FRAME_BITS;
        long decoder = codec == CallLink.VoiceCodec.MEDIUM ? rxMedium : rxLow;
        int frames = packed ? voice.length * 8 / bits : voice.length / frameSize;
        int expected = packed ? (frames * bits + 7) / 8 : frames * frameSize;
        if (frames == 0 || frames > FRAMES_PER_PACKET || voice.length != expected) return;
        playout.packet(SystemClock.elapsedRealtime(), codec, frames * 40, pttMode);
        for (int i = 0; i < frames; i++) {
            if (packed) {
                byte[] frame = new byte[(bits + 7) / 8];
                for (int bit = 0; bit < bits; bit++) {
                    int source = i * bits + bit;
                    int value = (voice[source / 8] >> (7 - source % 8)) & 1;
                    frame[bit / 8] |= (byte)(value << (7 - bit % 8));
                }
                Codec2.decode(decoder, pairPcm, frame);
            } else {
                int start = i * frameSize;
                Codec2.decode(rx, pairPcm, Arrays.copyOfRange(voice, start, start + frameSize));
            }
            enqueueDecodedBlock(Arrays.copyOfRange(pairPcm, 0, BLOCK_SAMPLES));
            enqueueDecodedBlock(Arrays.copyOfRange(pairPcm, BLOCK_SAMPLES, BLOCK_SAMPLES * 2));
        }
    }

    void endPttPlayback() {
        playout.end(SystemClock.elapsedRealtime());
        // Even a single 20/40/60 ms frame must cross AudioTrack's start threshold.
        if (!playback.isEmpty()) {
            while (playback.size() < 4) playback.addLast(new short[BLOCK_SAMPLES]);
        }
    }

    private void enqueueDecodedBlock(short[] block) {
        if (playback.size() == QUEUE_BLOCKS) {
            playback.removeFirst();
            outputOffset = 0;
        }
        decodedFrames++;
        for (short sample : block) outputPeak = Math.max(outputPeak, Math.abs(sample));
        System.arraycopy(block, 0, lastDecodedBlock, 0, BLOCK_SAMPLES);
        concealStep = 0;
        playback.addLast(block);
    }

    private byte[] encodeOpus(long handle, int maxFrames, byte[] scratch) {
        if (handle == 0) return new byte[0];
        byte[] packed = new byte[OPUS_MAX_VOICE];
        int pos = 0;
        int frames = 0;
        while (frames < maxFrames && !captured.isEmpty()) {
            if (frames > 0 && captured.size() < OPUS_BLOCKS_PER_FRAME) break;
            Arrays.fill(opusPcm, (short) 0);
            for (int k = 0; k < OPUS_BLOCKS_PER_FRAME && !captured.isEmpty(); k++) {
                System.arraycopy(captured.removeFirst(), 0, opusPcm, k * BLOCK_SAMPLES, BLOCK_SAMPLES);
            }
            int len = Opus.encode(handle, opusPcm, OPUS_FRAME_SAMPLES, scratch);
            if (len <= 0 || len > scratch.length) break;
            packed[pos++] = (byte) len;
            System.arraycopy(scratch, 0, packed, pos, len);
            pos += len;
            frames++;
        }
        return Arrays.copyOf(packed, pos);
    }

    private void decodeOpus(long handle, int maxFrames, byte[] voice, CallLink.VoiceCodec codec) {
        int pos = 0;
        int decoded = 0;
        int durationMs = 0;
        while (pos < voice.length && decoded < maxFrames) {
            int len = voice[pos++] & 0xff;
            if (len == 0 || pos + len > voice.length) break;
            byte[] frame = Arrays.copyOfRange(voice, pos, pos + len);
            pos += len;
            int samples = Opus.decode(handle, frame, opusPcm, OPUS_FRAME_SAMPLES);
            if (samples == OPUS_FRAME_SAMPLES) {
                durationMs += 60;
                lastRxOpusHandle = handle;
                opusConcealCount = 0;
                for (int k = 0; k < OPUS_BLOCKS_PER_FRAME; k++) {
                    enqueueDecodedBlock(Arrays.copyOfRange(opusPcm, k * BLOCK_SAMPLES, (k + 1) * BLOCK_SAMPLES));
                }
            }
            decoded++;
        }
        playout.packet(SystemClock.elapsedRealtime(), codec, durationMs, pttMode);
    }

    void close() {
        stop();
        if (txOpusHq != 0) Opus.destroy(txOpusHq);
        if (rxOpusHq != 0) Opus.destroy(rxOpusHq);
        if (txOpus != 0) Opus.destroy(txOpus);
        if (rxOpus != 0) Opus.destroy(rxOpus);
        Codec2.destroy(txHigh);
        Codec2.destroy(rxHigh);
        Codec2.destroy(tx);
        Codec2.destroy(rx);
        Codec2.destroy(txMedium);
        Codec2.destroy(rxMedium);
        Codec2.destroy(txLow);
        Codec2.destroy(rxLow);
    }
}
