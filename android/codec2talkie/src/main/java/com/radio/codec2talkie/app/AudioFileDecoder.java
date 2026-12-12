/* Decodes a user-selected audio file into 8 kHz mono PCM for link testing. */
package com.radio.codec2talkie.app;

import android.content.Context;
import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.net.Uri;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

public final class AudioFileDecoder {
    private static final int OUTPUT_SAMPLE_RATE = 8000;
    private static final int MAX_SECONDS = 300;

    private AudioFileDecoder() {}

    public static short[] decode(Context context, Uri uri) throws IOException {
        MediaExtractor extractor = new MediaExtractor();
        MediaCodec codec = null;
        try {
            extractor.setDataSource(context, uri, null);
            int track = -1;
            MediaFormat format = null;
            for (int i = 0; i < extractor.getTrackCount(); i++) {
                MediaFormat candidate = extractor.getTrackFormat(i);
                String mime = candidate.getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("audio/")) {
                    track = i;
                    format = candidate;
                    break;
                }
            }
            if (track < 0 || format == null) throw new IOException("Audio track not found");
            extractor.selectTrack(track);

            String mime = format.getString(MediaFormat.KEY_MIME);
            int sourceRate = format.containsKey(MediaFormat.KEY_SAMPLE_RATE)
                    ? format.getInteger(MediaFormat.KEY_SAMPLE_RATE) : OUTPUT_SAMPLE_RATE;
            int channels = format.containsKey(MediaFormat.KEY_CHANNEL_COUNT)
                    ? format.getInteger(MediaFormat.KEY_CHANNEL_COUNT) : 1;
            codec = MediaCodec.createDecoderByType(mime);
            codec.configure(format, null, null, 0);
            codec.start();

            ShortBuilder mono = new ShortBuilder();
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            boolean inputDone = false;
            boolean outputDone = false;
            int maxSourceSamples = sourceRate * MAX_SECONDS;
            while (!outputDone) {
                if (!inputDone) {
                    int inputIndex = codec.dequeueInputBuffer(10_000);
                    if (inputIndex >= 0) {
                        ByteBuffer input = codec.getInputBuffer(inputIndex);
                        int size = input == null ? -1 : extractor.readSampleData(input, 0);
                        if (size < 0) {
                            codec.queueInputBuffer(inputIndex, 0, 0, 0,
                                    MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            inputDone = true;
                        } else {
                            codec.queueInputBuffer(inputIndex, 0, size,
                                    extractor.getSampleTime(), 0);
                            extractor.advance();
                        }
                    }
                }

                int outputIndex = codec.dequeueOutputBuffer(info, 10_000);
                if (outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    MediaFormat changed = codec.getOutputFormat();
                    if (changed.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                        sourceRate = changed.getInteger(MediaFormat.KEY_SAMPLE_RATE);
                    }
                    if (changed.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                        channels = changed.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
                    }
                    maxSourceSamples = sourceRate * MAX_SECONDS;
                } else if (outputIndex >= 0) {
                    ByteBuffer output = codec.getOutputBuffer(outputIndex);
                    if (output != null && info.size > 0) {
                        output.position(info.offset);
                        output.limit(info.offset + info.size);
                        output.order(ByteOrder.LITTLE_ENDIAN);
                        while (output.remaining() >= 2 && mono.size() < maxSourceSamples) {
                            int mixed = 0;
                            for (int channel = 0; channel < Math.max(1, channels); channel++) {
                                mixed += output.getShort();
                            }
                            mono.add((short)(mixed / Math.max(1, channels)));
                        }
                    }
                    codec.releaseOutputBuffer(outputIndex, false);
                    if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        outputDone = true;
                    }
                }
            }

            short[] decoded = mono.toArray();
            if (decoded.length == 0) throw new IOException("Audio file is empty");
            return resample(decoded, sourceRate, OUTPUT_SAMPLE_RATE);
        } finally {
            if (codec != null) {
                try {
                    codec.stop();
                } catch (IllegalStateException ignored) {
                    // Decoder may already have stopped after an error.
                }
                codec.release();
            }
            extractor.release();
        }
    }

    private static short[] resample(short[] input, int sourceRate, int targetRate) {
        if (sourceRate == targetRate) return input;
        int length = (int)((long)input.length * targetRate / sourceRate);
        short[] output = new short[length];
        double step = (double)sourceRate / targetRate;
        for (int i = 0; i < length; i++) {
            double position = i * step;
            int first = Math.min(input.length - 1, (int)position);
            int second = Math.min(input.length - 1, first + 1);
            double fraction = position - first;
            output[i] = (short)Math.round(input[first] * (1.0 - fraction)
                    + input[second] * fraction);
        }
        return output;
    }

    private static final class ShortBuilder {
        private short[] data = new short[4096];
        private int size;

        void add(short value) {
            if (size == data.length) {
                short[] larger = new short[data.length * 2];
                System.arraycopy(data, 0, larger, 0, data.length);
                data = larger;
            }
            data[size++] = value;
        }

        int size() {
            return size;
        }

        short[] toArray() {
            short[] result = new short[size];
            System.arraycopy(data, 0, result, 0, size);
            return result;
        }
    }
}
