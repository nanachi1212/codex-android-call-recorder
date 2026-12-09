package app.callrec;

import android.content.Context;
import android.media.*;
import android.os.SystemClock;
import java.io.FileDescriptor;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/** Worker-thread capture using public microphone APIs. Caller owns the output descriptor. */
final class EnhancedCapture implements AutoCloseable {
    interface Monitor {
        boolean stopped();
        void levels(int rawPeak, boolean silenced, AudioDeviceInfo route);
    }
    private static final int RATE = 48000;
    private AudioRecord input;
    private MediaCodec codec;
    private MediaMuxer mux;
    private boolean muxStarted;
    private int track;
    private long frames;
    private int packets;
    private final MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
    private SpeechLeveler[] levelers;
    private int channels;

    void open(Context context, int source, int channels, FileDescriptor fd) throws IOException {
        if (context.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) !=
                android.content.pm.PackageManager.PERMISSION_GRANTED) {
            throw new SecurityException("麥克風權限未開啟");
        }
        this.channels = channels;
        levelers = new SpeechLeveler[channels];
        for (int i = 0; i < channels; i++) levelers[i] = new SpeechLeveler();
        int mask = channels == 2 ? AudioFormat.CHANNEL_IN_STEREO : AudioFormat.CHANNEL_IN_MONO;
        AudioFormat format = new AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(RATE).setChannelMask(mask).build();
        int minimum = AudioRecord.getMinBufferSize(RATE, mask, AudioFormat.ENCODING_PCM_16BIT);
        if (minimum <= 0) throw new IOException("手機不支援此聲道格式");
        input = new AudioRecord.Builder().setContext(context).setAudioSource(source).setAudioFormat(format)
                .setBufferSizeInBytes(Math.max(minimum, channels * RATE / 2)).build();
        MediaFormat aac = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, RATE, channels);
        aac.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC);
        aac.setInteger(MediaFormat.KEY_BIT_RATE, channels == 2 ? 192000 : 128000);
        codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC);
        codec.configure(aac, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
        mux = new MediaMuxer(fd, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
        codec.start();
        input.startRecording();
        if (input.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) throw new IOException("麥克風未啟動");
        if (channels == 2) {
            AudioRecordingConfiguration config = input.getActiveRecordingConfiguration();
            if (config != null && (config.isClientSilenced() || config.getFormat().getChannelCount() < 2))
                throw new IOException("目前通話未提供雙聲道輸入");
        }
    }

    String record(Monitor monitor) throws IOException {
        short[] block = new short[channels * RATE / 50];
        int intervalPeak = 0;
        long lastStatus = 0;
        long lastRead = SystemClock.elapsedRealtime();
        String interruption = null;
        while (!monitor.stopped()) {
            int n = input.read(block, 0, block.length, AudioRecord.READ_NON_BLOCKING);
            if (n < 0) {
                interruption = "讀取音源失敗 (" + n + ")";
                break;
            }
            if (n == 0) {
                if (SystemClock.elapsedRealtime() - lastRead > 2500) {
                    interruption = "音源未傳回取樣";
                    break;
                }
                SystemClock.sleep(8);
                continue;
            }
            lastRead = SystemClock.elapsedRealtime();
            for (int i = 0; i < n; i++) intervalPeak = Math.max(intervalPeak, Math.abs((int) block[i]));
            for (int channel = 0; channel < channels; channel++)
                levelers[channel].processChannel(block, n / channels, RATE, channel, channels);
            int offset = 0;
            while (offset < n) {
                int slot = nextInput();
                ByteBuffer buffer = codec.getInputBuffer(slot);
                buffer.clear();
                int length = Math.min(n - offset, buffer.remaining() / (2 * channels) * channels);
                if (length == 0) throw new IOException("編碼器輸入緩衝區不足");
                buffer.order(ByteOrder.nativeOrder()).asShortBuffer().put(block, offset, length);
                codec.queueInputBuffer(slot, 0, length * 2, frames * 1000000L / RATE, 0);
                offset += length;
                frames += length / channels;
                drain(0);
            }
            if (lastRead - lastStatus >= 2000) {
                AudioRecordingConfiguration config = input.getActiveRecordingConfiguration();
                monitor.levels(intervalPeak, config != null && config.isClientSilenced(), input.getRoutedDevice());
                intervalPeak = 0;
                lastStatus = lastRead;
            }
        }
        if (frames == 0) throw new IOException(interruption == null ? "通話結束前未收到取樣" : interruption);
        AudioRecordingConfiguration config = input.getActiveRecordingConfiguration();
        monitor.levels(intervalPeak, config != null && config.isClientSilenced(), input.getRoutedDevice());
        int slot = nextInput();
        codec.queueInputBuffer(slot, 0, 0, frames * 1000000L / RATE, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
        long deadline = SystemClock.elapsedRealtime() + 3000;
        while (!drain(10000)) {
            if (SystemClock.elapsedRealtime() >= deadline) throw new IOException("編碼器結束逾時");
        }
        if (!muxStarted || packets == 0) throw new IOException("音檔沒有可播放的內容");
        mux.stop();
        muxStarted = false;
        return interruption;
    }

    private int nextInput() throws IOException {
        long deadline = SystemClock.elapsedRealtime() + 3000;
        int slot;
        while ((slot = codec.dequeueInputBuffer(10000)) < 0) {
            drain(0);
            if (SystemClock.elapsedRealtime() >= deadline) throw new IOException("編碼器沒有回應");
        }
        return slot;
    }

    private boolean drain(long waitUs) {
        while (true) {
            int index = codec.dequeueOutputBuffer(info, waitUs);
            if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                track = mux.addTrack(codec.getOutputFormat());
                mux.start();
                muxStarted = true;
            } else if (index >= 0) {
                if (info.size > 0 && (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                    mux.writeSampleData(track, codec.getOutputBuffer(index), info);
                    packets++;
                }
                boolean end = (info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                codec.releaseOutputBuffer(index, false);
                if (end) return true;
            } else return false;
            waitUs = 0;
        }
    }

    @Override public void close() {
        if (input != null) input.release();
        if (codec != null) codec.release();
        if (mux != null) {
            if (muxStarted) try { mux.stop(); } catch (RuntimeException ignored) {}
            mux.release();
        }
    }
}
