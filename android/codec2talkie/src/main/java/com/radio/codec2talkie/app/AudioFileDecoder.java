/* Decodes a user-selected audio file into 8 kHz mono PCM for link testing. */
package com.radio.codec2talkie.app;

import android.content.Context;
import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.net.Uri;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

public final class AudioFileDecoder {
    private static final int OUTPUT_SAMPLE_RATE = 8000;
    private static final int MAX_SECONDS = 300;

    private AudioFileDecoder() {}

    public static short[] decode(Context context, Uri uri) throws IOException {
        if ("file".equals(uri.getScheme()) && uri.getPath() != null) {
            short[] wav = decodePcmWav(new File(uri.getPath()));
            if (wav != null) return wav;
        }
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
                        int frameBytes = Math.max(1, channels) * Short.BYTES;
                        while (output.remaining() >= frameBytes && mono.size() < maxSourceSamples) {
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

    static short[] decodePcmWav(File file) throws IOException {
        if (!file.isFile() || file.length() < 44) return null;
        try (InputStream stream = new FileInputStream(file)) {
            byte[] header = new byte[12];
            if (stream.read(header) != 12) return null;
            if (header[0] != 'R' || header[1] != 'I' || header[2] != 'F' || header[3] != 'F'
                    || header[8] != 'W' || header[9] != 'A' || header[10] != 'V' || header[11] != 'E') {
                return null;
            }
            int channels = 0;
            int sampleRate = 0;
            int bitsPerSample = 0;
            int audioFormat = 0;
            byte[] chunkHeader = new byte[8];
            while (stream.read(chunkHeader) == 8) {
                ByteBuffer meta = ByteBuffer.wrap(chunkHeader).order(ByteOrder.LITTLE_ENDIAN);
                int chunkSize = meta.getInt(4);
                if (chunkSize < 0) return null;
                String id = new String(chunkHeader, 0, 4);
                if ("fmt ".equals(id) && chunkSize >= 16) {
                    byte[] fmt = new byte[chunkSize];
                    if (readFully(stream, fmt) < chunkSize) return null;
                    ByteBuffer buf = ByteBuffer.wrap(fmt).order(ByteOrder.LITTLE_ENDIAN);
                    audioFormat = buf.getShort(0) & 0xffff;
                    channels = buf.getShort(2) & 0xffff;
                    sampleRate = buf.getInt(4);
                    bitsPerSample = buf.getShort(14) & 0xffff;
                } else if ("data".equals(id)) {
                    if (audioFormat != 1 || bitsPerSample != 16 || channels < 1 || sampleRate <= 0) {
                        return null;
                    }
                    int maxBytes = Math.min(chunkSize, sampleRate * MAX_SECONDS * channels * Short.BYTES);
                    byte[] raw = new byte[maxBytes];
                    int read = readFully(stream, raw);
                    int frameBytes = channels * Short.BYTES;
                    int frames = read / frameBytes;
                    if (frames == 0) return null;
                    ByteBuffer pcmBuf = ByteBuffer.wrap(raw, 0, frames * frameBytes).order(ByteOrder.LITTLE_ENDIAN);
                    short[] mono = new short[frames];
                    for (int i = 0; i < frames; i++) {
                        int mixed = 0;
                        for (int ch = 0; ch < channels; ch++) mixed += pcmBuf.getShort();
                        mono[i] = (short) (mixed / channels);
                    }
                    return resample(mono, sampleRate, OUTPUT_SAMPLE_RATE);
                } else {
                    long skipped = 0;
                    while (skipped < chunkSize) {
                        long step = stream.skip(chunkSize - skipped);
                        if (step <= 0) break;
                        skipped += step;
                    }
                }
            }
        }
        return null;
    }

    private static int readFully(InputStream stream, byte[] target) throws IOException {
        int total = 0;
        while (total < target.length) {
            int count = stream.read(target, total, target.length - total);
            if (count <= 0) break;
            total += count;
        }
        return total;
    }

    static short[] resample(short[] input, int sourceRate, int targetRate) {
        if (sourceRate == targetRate) return input;
        int length = (int)((long) input.length * targetRate / sourceRate);
        short[] output = new short[length];
        int radius = 32;
        int phases = 128;
        double cutoff = 0.42 * Math.min(1.0, (double) targetRate / sourceRate);
        double[][] weights = new double[phases][2 * radius];
        for (int phase = 0; phase < phases; phase++) {
            double sum = 0;
            for (int tap = 0; tap < weights[phase].length; tap++) {
                double distance = tap - radius + 1 - (double) phase / phases;
                double angle = 2 * Math.PI * cutoff * distance;
                double sinc = angle == 0 ? 1 : Math.sin(angle) / angle;
                double window = (1 + Math.cos(Math.PI * distance / radius)) / 2;
                double weight = sinc * window;
                weights[phase][tap] = weight;
                sum += weight;
            }
            for (int tap = 0; tap < weights[phase].length; tap++) weights[phase][tap] /= sum;
        }
        for (int i = 0; i < length; i++) {
            long position = (long) i * sourceRate;
            int center = (int) (position / targetRate);
            int phase = (int) ((position % targetRate) * phases / targetRate);
            double sample = 0;
            for (int tap = 0; tap < weights[phase].length; tap++) {
                int source = Math.max(0, Math.min(input.length - 1, center + tap - radius + 1));
                sample += input[source] * weights[phase][tap];
            }
            output[i] = (short) Math.max(Short.MIN_VALUE, Math.min(Short.MAX_VALUE, Math.round(sample)));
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
