package app.callrec;

import android.content.ContentValues;
import android.content.Context;
import android.media.*;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import android.provider.MediaStore;
import java.io.IOException;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/** One MediaStore row per call attempt. Publish only after the writer finalizes the file. */
final class RecordingJob implements Runnable, EnhancedCapture.Monitor {
    interface Listener {
        void update(String message);
        void finish(String message, boolean saved);
    }

    private final Context context;
    private final String label;
    private final Listener listener;
    private final int source;
    private final boolean enhance;
    private volatile boolean stop;
    private boolean signal;
    private boolean seenLevels;
    private boolean systemMuted;
    private String route = "未知輸入";
    private String lastUpdate = "";
    private String captureMode;
    private String interruption;

    RecordingJob(Context context, String label, boolean allowEnhancement, Listener listener) {
        this.context = context;
        this.label = label;
        this.listener = listener;
        source = RecService.prefs(context).getInt("src", MediaRecorder.AudioSource.VOICE_RECOGNITION);
        enhance = allowEnhancement && RecService.prefs(context).getBoolean("enhance", true);
    }
    void requestStop() { stop = true; }
    @Override public boolean stopped() { return stop; }

    @Override public void run() {
        Uri uri = null;
        boolean saved = false;
        String result = "未開始錄音";
        try {
            if (stop) throw new IOException("通話已結束");
            String name = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date()) + "_"
                    + label.replaceAll("[^\\p{L}\\p{N}_ .-]", "_") + ".m4a";
            ContentValues v = new ContentValues();
            v.put(MediaStore.Audio.Media.DISPLAY_NAME, name);
            v.put(MediaStore.Audio.Media.MIME_TYPE, "audio/mp4");
            v.put(MediaStore.Audio.Media.RELATIVE_PATH, RecService.FOLDER);
            v.put(MediaStore.Audio.Media.IS_PENDING, 1);
            uri = context.getContentResolver().insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, v);
            if (uri == null) throw new IOException("無法建立音檔");
            boolean recorded = false;
            if (enhance) {
                AudioManager audio = context.getSystemService(AudioManager.class);
                if (Boolean.parseBoolean(audio.getProperty(AudioManager.PROPERTY_SUPPORT_AUDIO_SOURCE_UNPROCESSED))) {
                    recorded = recordEnhanced(uri, MediaRecorder.AudioSource.UNPROCESSED, 2, "原始雙聲道");
                }
                if (!recorded && !stop) recorded = recordEnhanced(uri, source, 2, "語音辨識雙聲道");
                if (!recorded && !stop) recorded = recordEnhanced(uri, source, 1, "語音辨識單聲道");
            }
            if (!recorded) {
                if (stop) throw new IOException("通話結束前音源未就緒");
                captureMode = "原音";
                originalRecording(uri);
            }
            verifyAudio(uri);
            v.clear();
            v.put(MediaStore.Audio.Media.IS_PENDING, 0);
            if (context.getContentResolver().update(uri, v, null, null) != 1)
                throw new IOException("音檔未能發布");
            saved = true;
            result = "已儲存 " + name + " · " + captureMode + " · " + diagnostic()
                    + (interruption == null ? "" : " · 中斷前的片段：" + interruption);
        } catch (Exception ex) {
            result = "錄音失敗 · " + error(ex);
        } finally {
            if (!saved && uri != null) {
                try { context.getContentResolver().delete(uri, null, null); } catch (RuntimeException ignored) {}
            }
            listener.finish(result, saved);
        }
    }

    private boolean recordEnhanced(Uri uri, int audioSource, int channels, String mode) throws IOException {
        try (ParcelFileDescriptor fd = open(uri); EnhancedCapture capture = new EnhancedCapture()) {
            try {
                capture.open(context, audioSource, channels, fd.getFileDescriptor());
            } catch (IOException | RuntimeException unavailable) {
                listener.update(mode + "無法啟動，改試備用音源 · " + error(unavailable));
                return false;
            }
            captureMode = mode;
            listener.update(label + "錄音中 · " + captureMode);
            interruption = capture.record(this);
            return true;
        }
    }

    private ParcelFileDescriptor open(Uri uri) throws IOException {
        ParcelFileDescriptor fd = context.getContentResolver().openFileDescriptor(uri, "rwt");
        if (fd == null) throw new IOException("無法開啟音檔");
        return fd;
    }

    private void verifyAudio(Uri uri) throws IOException {
        MediaExtractor reader = new MediaExtractor();
        try (ParcelFileDescriptor fd = context.getContentResolver().openFileDescriptor(uri, "r")) {
            if (fd == null) throw new IOException("無法讀回錄音");
            reader.setDataSource(fd.getFileDescriptor());
            for (int i = 0; i < reader.getTrackCount(); i++) {
                String mime = reader.getTrackFormat(i).getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("audio/")) {
                    reader.selectTrack(i);
                    if (reader.getSampleSize() > 0) return;
                    reader.unselectTrack(i);
                }
            }
            throw new IOException("找不到含音訊資料的音軌");
        } finally { reader.release(); }
    }

    private void originalRecording(Uri uri) throws IOException {
        MediaRecorder rec = new MediaRecorder(context);
        try (ParcelFileDescriptor fd = open(uri)) {
            rec.setAudioSource(source);
            rec.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4);
            rec.setAudioEncoder(MediaRecorder.AudioEncoder.AAC);
            rec.setAudioChannels(1);
            rec.setAudioSamplingRate(48000);
            rec.setAudioEncodingBitRate(128000);
            rec.setOutputFile(fd.getFileDescriptor());
            rec.prepare();
            rec.start();
            rec.getMaxAmplitude();
            listener.update(label + "錄音中 · 原音");
            long checkedAt = SystemClock.elapsedRealtime();
            while (!stop) {
                SystemClock.sleep(100);
                if (SystemClock.elapsedRealtime() - checkedAt >= 2000) {
                    inspect(rec);
                    checkedAt = SystemClock.elapsedRealtime();
                }
            }
            inspect(rec);
            rec.stop();
        } finally { rec.release(); }
    }

    private void inspect(MediaRecorder rec) {
        AudioRecordingConfiguration c = rec.getActiveRecordingConfiguration();
        levels(rec.getMaxAmplitude(), c != null && c.isClientSilenced(), rec.getRoutedDevice());
    }

    @Override public void levels(int peak, boolean silenced, AudioDeviceInfo device) {
        signal |= peak > 0 && !silenced;
        seenLevels = true;
        systemMuted |= silenced;
        if (device != null) {
            switch (device.getType()) {
                case AudioDeviceInfo.TYPE_BLUETOOTH_SCO:
                case AudioDeviceInfo.TYPE_BLE_HEADSET: route = "藍牙麥克風"; break;
                case AudioDeviceInfo.TYPE_BUILTIN_MIC: route = "手機麥克風"; break;
                case AudioDeviceInfo.TYPE_WIRED_HEADSET: route = "有線耳麥"; break;
                default: route = "輸入裝置 " + device.getType();
            }
        }
        String state = label + "錄音中 · " + captureMode + " · " + route
                + (silenced ? " · 系統靜音" : peak == 0 ? " · 此段無訊號" : " · 偵測到聲音");
        if (!state.equals(lastUpdate)) { listener.update(state); lastUpdate = state; }
    }

    private String diagnostic() {
        if (!seenLevels) return "通話過短，未量測音量";
        if (!signal) return systemMuted ? "系統靜音，未偵測到聲音" : "未偵測到聲音";
        return route + "有訊號，雙方聲音請回聽確認" + (systemMuted ? "（部分時間系統靜音）" : "");
    }

    private static String error(Exception ex) {
        String msg = ex.getLocalizedMessage();
        return msg == null ? ex.getClass().getSimpleName() : msg;
    }
}
