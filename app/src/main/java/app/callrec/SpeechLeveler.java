package app.callrec;

/** Gentle upward leveling for 10–20 ms PCM blocks. A quiet floor keeps pauses quiet. */
final class SpeechLeveler {
    private double gain = 1;
    void process(short[] pcm, int count, int sampleRate) {
        processChannel(pcm, count, sampleRate, 0, 1);
    }

    void processChannel(short[] pcm, int count, int sampleRate, int channel, int channels) {
        if (count == 0) return;
        long energy = 0;
        int peak = 0;
        for (int i = 0; i < count; i++) {
            int value = pcm[i * channels + channel];
            peak = Math.max(peak, Math.abs(value));
            energy += (long) value * value;
        }
        double rms = Math.sqrt((double) energy / count);
        double wanted = rms < 65 ? 1 : Math.max(1, Math.min(4, 3000 / rms));
        // Low-energy intervals should fade back toward unity, not amplify room noise.
        if (rms < 180) wanted = 1 + (wanted - 1) * Math.max(0, (rms - 65) / 115);
        double limit = peak == 0 ? 4 : Math.max(1, 30000.0 / peak);
        double start = Math.min(gain, limit);
        double time = wanted > start ? 0.10 : 0.035;
        gain = Math.min(limit, start + (wanted - start) * -Math.expm1(-count / (sampleRate * time)));
        for (int i = 0; i < count; i++) {
            double g = start + (gain - start) * (i + 1) / count;
            int index = i * channels + channel;
            pcm[index] = (short) Math.max(Short.MIN_VALUE, Math.min(Short.MAX_VALUE, Math.round(pcm[index] * g)));
        }
    }
}
