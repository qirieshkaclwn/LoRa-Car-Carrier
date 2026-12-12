/* Nonblocking audio for LoRa Car calls, GPL-2.0. */
package com.radio.codec2talkie.app;

import android.media.AudioDeviceInfo;
import android.media.AudioRecord;
import android.media.AudioTrack;
import android.media.audiofx.AcousticEchoCanceler;
import android.os.SystemClock;
import android.util.Log;

import com.radio.codec2talkie.tools.Dsp;
import com.ustadmobile.codec2.Codec2;

import java.util.ArrayDeque;
import java.util.Arrays;

final class CallAudio {
    private static final String TAG = "LoRaCallAudio";
    private static final int QUEUE_FRAMES = 52;
    private static final int PLAYBACK_PRIME_MS = 650;
    private static final int FRAMES_PER_PACKET = 13;
    private static final int LOW_FRAME_BITS = 18;
    private static final int LOW_FRAME_BYTES = 3;
    private static final int RECORDER_SAMPLE_RATE = 16000;
    private static final int VOICE_SAMPLE_RATE = 8000;
    private static final int AUDIO_LOW_CUTOFF_HZ = 300;
    private static final int AUDIO_HIGH_CUTOFF_HZ = 3400;
    private final AudioRecord microphone;
    private final AudioTrack speaker;
    private final long tx = Codec2.create(Codec2.CODEC2_MODE_1300);
    private final long rx = Codec2.create(Codec2.CODEC2_MODE_1300);
    private final long txLow = Codec2.create(Codec2.CODEC2_MODE_450);
    private final long rxLow = Codec2.create(Codec2.CODEC2_MODE_450);
    private final int frameSize = Codec2.getBitsSize(tx);
    private final short[] input = new short[Codec2.getSamplesPerFrame(tx) * 2];
    private final short[] pcm = new short[Codec2.getSamplesPerFrame(tx)];
    private final short[] filtered = new short[input.length];
    private final Dsp dsp = new Dsp(RECORDER_SAMPLE_RATE,
            AUDIO_LOW_CUTOFF_HZ, AUDIO_HIGH_CUTOFF_HZ);
    private final char[] encoded = new char[frameSize];
    private final char[] encodedLow = new char[LOW_FRAME_BYTES];
    private final ArrayDeque<short[]> captured = new ArrayDeque<>();
    private final ArrayDeque<short[]> playback = new ArrayDeque<>();
    private int inputSize;
    private int outputOffset;
    private boolean active;
    private long playbackNotBefore;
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

    CallAudio(AudioRecord microphone, AudioTrack speaker) {
        this.microphone = microphone;
        this.speaker = speaker;
    }

    void setTestAudio(short[] samples) {
        testPcm = samples == null ? null : samples.clone();
        testMode = testPcm != null && testPcm.length >= pcm.length;
        if (!testMode) testPcm = null;
    }

    void start() {
        if (active) return;
        if (!testMode && AcousticEchoCanceler.isAvailable()) {
            echoCanceler = AcousticEchoCanceler.create(microphone.getAudioSessionId());
            if (echoCanceler != null) echoCanceler.setEnabled(true);
        }
        speaker.play();
        if (!testMode) microphone.startRecording();
        active = true;
        capturedFrames = decodedFrames = writtenSamples = inputPeak = outputPeak = 0;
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
        inputSize = outputOffset = 0;
        playbackNotBefore = 0;
        captured.clear();
        playback.clear();
    }

    void tick() {
        if (testMode) {
            long now = SystemClock.elapsedRealtime();
            if (testStartedAt == 0) testStartedAt = now;
            int targetSamples = (int)((now - testStartedAt) * VOICE_SAMPLE_RATE / 1000L);
            while (testProducedSamples + pcm.length <= targetSamples) {
                if (testPosition + pcm.length > testPcm.length) testPosition = 0;
                System.arraycopy(testPcm, testPosition, pcm, 0, pcm.length);
                testPosition += pcm.length;
                testProducedSamples += pcm.length;
                for (short sample : pcm) inputPeak = Math.max(inputPeak, Math.abs(sample));
                capturedFrames++;
                if (captured.size() == QUEUE_FRAMES) captured.removeFirst();
                captured.addLast(pcm.clone());
            }
        } else if (microphone.getRecordingState() == AudioRecord.RECORDSTATE_RECORDING) {
            int count = microphone.read(input, inputSize, input.length - inputSize, AudioRecord.READ_NON_BLOCKING);
            if (count > 0) inputSize += count;
            if (inputSize == input.length) {
                System.arraycopy(input, 0, filtered, 0, input.length);
                dsp.audioFilterBandpass(filtered, filtered.length);
                dsp.downSamplePcm(filtered, pcm, RECORDER_SAMPLE_RATE, VOICE_SAMPLE_RATE);
                for (short sample : pcm) inputPeak = Math.max(inputPeak, Math.abs(sample));
                capturedFrames++;
                if (captured.size() == QUEUE_FRAMES) captured.removeFirst();
                captured.addLast(pcm.clone());
                inputSize = 0;
            }
        }

        if (SystemClock.elapsedRealtime() < playbackNotBefore) return;
        while (!playback.isEmpty()) {
            short[] block = playback.peekFirst();
            int written = speaker.write(block, outputOffset, block.length - outputOffset,
                    AudioTrack.WRITE_NON_BLOCKING);
            if (written <= 0) break;
            writtenSamples += written;
            outputOffset += written;
            if (outputOffset == block.length) {
                playback.removeFirst();
                outputOffset = 0;
            }
        }
    }

    byte[] takeVoice(boolean low) {
        int frames = Math.min(captured.size(), FRAMES_PER_PACKET);
        byte[] result = new byte[low ? (frames * LOW_FRAME_BITS + 7) / 8 : frames * frameSize];
        for (int i = 0; i < frames; i++) {
            short[] frame = captured.removeFirst();
            if (low) {
                Codec2.encode(txLow, frame, encodedLow);
                for (int bit = 0; bit < LOW_FRAME_BITS; bit++) {
                    int destination = i * LOW_FRAME_BITS + bit;
                    int value = (encodedLow[bit / 8] >> (7 - bit % 8)) & 1;
                    result[destination / 8] |= (byte)(value << (7 - destination % 8));
                }
            } else {
                Codec2.encode(tx, frame, encoded);
                for (int j = 0; j < frameSize; j++) result[i * frameSize + j] = (byte) encoded[j];
            }
        }
        return result;
    }

    void play(byte[] voice, boolean low) {
        if (playback.isEmpty()) {
            playbackNotBefore = SystemClock.elapsedRealtime() + PLAYBACK_PRIME_MS;
        }
        int frames = low ? voice.length * 8 / LOW_FRAME_BITS : voice.length / frameSize;
        int expected = low ? (frames * LOW_FRAME_BITS + 7) / 8 : frames * frameSize;
        if (frames > FRAMES_PER_PACKET || voice.length != expected) return;
        for (int i = 0; i < frames; i++) {
            if (playback.size() == QUEUE_FRAMES) {
                playback.removeFirst();
                outputOffset = 0;
            }
            short[] block = new short[pcm.length];
            if (low) {
                byte[] frame = new byte[LOW_FRAME_BYTES];
                for (int bit = 0; bit < LOW_FRAME_BITS; bit++) {
                    int source = i * LOW_FRAME_BITS + bit;
                    int value = (voice[source / 8] >> (7 - source % 8)) & 1;
                    frame[bit / 8] |= (byte)(value << (7 - bit % 8));
                }
                Codec2.decode(rxLow, block, frame);
            } else {
                int start = i * frameSize;
                Codec2.decode(rx, block, Arrays.copyOfRange(voice, start, start + frameSize));
            }
            decodedFrames++;
            for (short sample : block) outputPeak = Math.max(outputPeak, Math.abs(sample));
            playback.addLast(block);
        }
    }

    void close() {
        stop();
        Codec2.destroy(tx);
        Codec2.destroy(rx);
        Codec2.destroy(txLow);
        Codec2.destroy(rxLow);
    }
}
