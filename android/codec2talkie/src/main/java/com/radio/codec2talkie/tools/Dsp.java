package com.radio.codec2talkie.tools;

public class Dsp {
    // Filter coefficients for high-pass and low-pass
    private float hpfA0, hpfA1, hpfA2, hpfB1, hpfB2; // High-pass coefficients
    private float lpfA0, lpfA1, lpfA2, lpfB1, lpfB2; // Low-pass coefficients

    // Intermediate filter states
    private float hpfX1, hpfX2, hpfY1, hpfY2; // High-pass states
    private float lpfX1, lpfX2, lpfY1, lpfY2; // Low-pass states

    private static final float[] DECIMATE_LPF = {
            -0.0046f, 0.0000f, 0.0176f, 0.0000f, -0.0587f, 0.0000f, 0.2957f, 0.5000f,
            0.2957f, 0.0000f, -0.0587f, 0.0000f, 0.0176f, 0.0000f, -0.0046f
    };

    private final int _sampleRate;
    private final float[] _decimateTail = new float[DECIMATE_LPF.length - 1];
    private float _agcGain = 1.0f;

    public Dsp(int sampleRate, float lowCutoffFrequency, float highCutoffFrequency) {
        _sampleRate = sampleRate;
        configureHighPassFilter(lowCutoffFrequency, sampleRate);
        configureLowPassFilter(highCutoffFrequency, sampleRate);
    }

    private void configureHighPassFilter(float cutoffFreq, float sampleRate) {
        double omega = 2 * Math.PI * cutoffFreq / sampleRate;
        double sn = Math.sin(omega);
        double cs = Math.cos(omega);
        double alpha = sn / Math.sqrt(2); // Q = sqrt(2)/2 for Butterworth

        double b0 = (1 + cs) / 2;
        double b1 = -(1 + cs);
        double b2 = (1 + cs) / 2;
        double a0 = 1 + alpha;
        double a1 = -2 * cs;
        double a2 = 1 - alpha;

        hpfA0 = (float)(b0 / a0);
        hpfA1 = (float)(b1 / a0);
        hpfA2 = (float)(b2 / a0);
        hpfB1 = (float)(a1 / a0);
        hpfB2 = (float)(a2 / a0);
    }

    public void updateFilterSettings(float lowCutoffFrequency, float highCutoffFrequency) {
        configureHighPassFilter(lowCutoffFrequency, _sampleRate);
        configureLowPassFilter(highCutoffFrequency, _sampleRate);
    }

    private void configureLowPassFilter(float cutoffFreq, float sampleRate) {
        // Example: Calculate coefficients for low-pass filter (Butterworth, 2nd order)
        double omega = 2 * Math.PI * cutoffFreq / sampleRate;
        double sn = Math.sin(omega);
        double cs = Math.cos(omega);
        double alpha = sn / Math.sqrt(2); // Q = sqrt(2)/2 for Butterworth

        double b0 = (1 - cs) / 2;
        double b1 = 1 - cs;
        double b2 = (1 - cs) / 2;
        double a0 = 1 + alpha;
        double a1 = -2 * cs;
        double a2 = 1 - alpha;

        lpfA0 = (float)(b0 / a0);
        lpfA1 = (float)(b1 / a0);
        lpfA2 = (float)(b2 / a0);
        lpfB1 = (float)(a1 / a0);
        lpfB2 = (float)(a2 / a0);
    }

    public void audioFilterBandpass(short[] pcmBuffer, int pcmBufferSize) {
        for (int i = 0; i < pcmBufferSize; i++) {
            // Apply high-pass filter
            float x0 = pcmBuffer[i];
            float y0 = hpfA0 * x0 + hpfA1 * hpfX1 + hpfA2 * hpfX2 - hpfB1 * hpfY1 - hpfB2 * hpfY2;

            hpfX2 = hpfX1;
            hpfX1 = x0;
            hpfY2 = hpfY1;
            hpfY1 = y0;

            // Apply low-pass filter on the output of high-pass filter
            float z0 = lpfA0 * y0 + lpfA1 * lpfX1 + lpfA2 * lpfX2 - lpfB1 * lpfY1 - lpfB2 * lpfY2;

            lpfX2 = lpfX1;
            //noinspection SuspiciousNameCombination
            lpfX1 = y0;
            lpfY2 = lpfY1;
            lpfY1 = z0;

            // Clamp the filtered sample so filter overshoot does not wrap around int16.
            int sample = Math.round(z0);
            if (sample > Short.MAX_VALUE) {
                sample = Short.MAX_VALUE;
            } else if (sample < Short.MIN_VALUE) {
                sample = Short.MIN_VALUE;
            }
            pcmBuffer[i] = (short) sample;
        }
    }

    public void downSamplePcm(short[] inputSamples, short[] outputSamples, int originalRate, int targetRate) {
        int sampleRatio = originalRate / targetRate;
        if (sampleRatio == 2) {
            int outputIndex = 0;
            int tailLen = _decimateTail.length;
            for (int i = 0; i + 1 < inputSamples.length && outputIndex < outputSamples.length; i += 2) {
                float acc = 0.0f;
                for (int tap = 0; tap < DECIMATE_LPF.length; tap++) {
                    int idx = i - tailLen + tap;
                    float s = idx >= 0 ? inputSamples[idx] : _decimateTail[tailLen + idx];
                    acc += s * DECIMATE_LPF[tap];
                }
                int clamped = Math.round(acc);
                if (clamped > Short.MAX_VALUE) clamped = Short.MAX_VALUE;
                else if (clamped < Short.MIN_VALUE) clamped = Short.MIN_VALUE;
                outputSamples[outputIndex++] = (short) clamped;
            }
            if (inputSamples.length >= tailLen) {
                int start = inputSamples.length - tailLen;
                for (int k = 0; k < tailLen; k++) {
                    _decimateTail[k] = inputSamples[start + k];
                }
            }
            return;
        }

        int outputIndex = 0;

        for (int i = 0; i < inputSamples.length; i += sampleRatio) {
            long sum = 0;
            int count = 0;

            for (int j = 0; j < sampleRatio; j++) {
                if (i + j < inputSamples.length) {
                    sum += inputSamples[i + j];
                    count++;
                }
            }

            outputSamples[outputIndex++] = (short) (sum / count); // Average value
        }
    }

    /** Gently normalizes active speech toward target RMS without boosting silence. */
    public void levelSpeech(short[] samples) {
        long energy = 0;
        int peak = 0;
        for (short s : samples) {
            int abs = Math.abs(s);
            if (abs > peak) peak = abs;
            energy += (long) s * s;
        }
        double rms = Math.sqrt((double) energy / Math.max(1, samples.length));
        float desiredGain = rms >= 220.0 ? (float) Math.min(3.5, Math.max(0.5, 3200.0 / rms)) : 1.0f;
        if (peak > 0 && peak * desiredGain > 26000.0f) {
            desiredGain = 26000.0f / peak;
        }
        float alpha = desiredGain < _agcGain ? 0.35f : 0.12f;
        _agcGain += (desiredGain - _agcGain) * alpha;
        for (int i = 0; i < samples.length; i++) {
            int scaled = Math.round(samples[i] * _agcGain);
            if (scaled > Short.MAX_VALUE) scaled = Short.MAX_VALUE;
            else if (scaled < Short.MIN_VALUE) scaled = Short.MIN_VALUE;
            samples[i] = (short) scaled;
        }
    }

    public  void adjustPcmGain(short[] samples, float gainFactor) {
        for (int i = 0; i < samples.length; i++) {
            // Adjust the sample with the gain factor and avoid clipping
            int adjustedValue = Math.round(samples[i] * gainFactor);

            // Clamp the value to avoid overflow/underflow
            if (adjustedValue > Short.MAX_VALUE) {
                samples[i] = Short.MAX_VALUE;
            } else if (adjustedValue < Short.MIN_VALUE) {
                samples[i] = Short.MIN_VALUE;
            } else {
                samples[i] = (short) adjustedValue;
            }
        }
    }

}