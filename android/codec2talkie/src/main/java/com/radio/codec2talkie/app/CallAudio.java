/* Nonblocking audio for LoRa Car calls, GPL-2.0. */
package com.radio.codec2talkie.app;

import android.media.AudioRecord;
import android.media.AudioTrack;
import android.media.audiofx.AcousticEchoCanceler;

import com.ustadmobile.codec2.Codec2;

import java.util.ArrayDeque;
import java.util.Arrays;

final class CallAudio {
    private static final int QUEUE_FRAMES = 14;
    private final AudioRecord microphone;
    private final AudioTrack speaker;
    private final long tx = Codec2.create(Codec2.CODEC2_MODE_700C);
    private final long rx = Codec2.create(Codec2.CODEC2_MODE_700C);
    private final int frameSize = Codec2.getBitsSize(tx);
    private final short[] input = new short[Codec2.getSamplesPerFrame(tx) * 2];
    private final short[] pcm = new short[Codec2.getSamplesPerFrame(tx)];
    private final char[] encoded = new char[frameSize];
    private final ArrayDeque<byte[]> captured = new ArrayDeque<>();
    private final ArrayDeque<short[]> playback = new ArrayDeque<>();
    private int inputSize;
    private int outputOffset;
    private AcousticEchoCanceler echoCanceler;

    CallAudio(AudioRecord microphone, AudioTrack speaker) {
        this.microphone = microphone;
        this.speaker = speaker;
    }

    void start() {
        if (AcousticEchoCanceler.isAvailable()) {
            echoCanceler = AcousticEchoCanceler.create(microphone.getAudioSessionId());
            if (echoCanceler != null) echoCanceler.setEnabled(true);
        }
        speaker.play();
        microphone.startRecording();
    }

    void stop() {
        if (microphone.getRecordingState() == AudioRecord.RECORDSTATE_RECORDING) microphone.stop();
        if (speaker.getPlayState() == AudioTrack.PLAYSTATE_PLAYING) speaker.pause();
        if (speaker.getState() == AudioTrack.STATE_INITIALIZED) speaker.flush();
        if (echoCanceler != null) {
            echoCanceler.release();
            echoCanceler = null;
        }
        inputSize = outputOffset = 0;
        captured.clear();
        playback.clear();
    }

    void tick() {
        if (microphone.getRecordingState() == AudioRecord.RECORDSTATE_RECORDING) {
            int count = microphone.read(input, inputSize, input.length - inputSize, AudioRecord.READ_NON_BLOCKING);
            if (count > 0) inputSize += count;
            if (inputSize == input.length) {
                for (int i = 0; i < pcm.length; i++) {
                    pcm[i] = (short)((input[i * 2] + input[i * 2 + 1]) / 2);
                }
                Codec2.encode(tx, pcm, encoded);
                byte[] frame = new byte[frameSize];
                for (int i = 0; i < frameSize; i++) frame[i] = (byte) encoded[i];
                if (captured.size() == QUEUE_FRAMES) captured.removeFirst();
                captured.addLast(frame);
                inputSize = 0;
            }
        }

        while (!playback.isEmpty()) {
            short[] block = playback.peekFirst();
            int written = speaker.write(block, outputOffset, block.length - outputOffset,
                    AudioTrack.WRITE_NON_BLOCKING);
            if (written <= 0) break;
            outputOffset += written;
            if (outputOffset == block.length) {
                playback.removeFirst();
                outputOffset = 0;
            }
        }
    }

    byte[] takeVoice() {
        int frames = Math.min(captured.size(), CallLink.MAX_VOICE / frameSize);
        byte[] result = new byte[frames * frameSize];
        for (int i = 0; i < frames; i++) {
            System.arraycopy(captured.removeFirst(), 0, result, i * frameSize, frameSize);
        }
        return result;
    }

    void play(byte[] voice) {
        if (voice.length % frameSize != 0) return;
        for (int start = 0; start < voice.length; start += frameSize) {
            if (playback.size() == QUEUE_FRAMES) {
                playback.removeFirst();
                outputOffset = 0;
            }
            short[] block = new short[pcm.length];
            Codec2.decode(rx, block, Arrays.copyOfRange(voice, start, start + frameSize));
            playback.addLast(block);
        }
    }

    void close() {
        stop();
        Codec2.destroy(tx);
        Codec2.destroy(rx);
    }
}
