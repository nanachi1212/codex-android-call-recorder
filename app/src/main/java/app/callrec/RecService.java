package app.callrec;

import android.Manifest;
import android.accessibilityservice.AccessibilityService;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.media.AudioManager;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.telephony.TelephonyCallback;
import android.telephony.TelephonyManager;
import android.view.accessibility.AccessibilityEvent;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class RecService extends AccessibilityService {
    static final String FOLDER = Environment.DIRECTORY_MUSIC + "/codex錄音";
    private static final String LINE_PKG = "jp.naver.line.android";
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final ExecutorService writer = Executors.newSingleThreadExecutor();
    private AudioManager audio;
    private TelephonyManager telephony;
    private boolean phoneRegistered;
    private boolean offHook;
    private boolean destroyed;
    private final CallTrigger trigger = new CallTrigger();
    private RecordingJob active;
    private final PhoneListener phoneListener = new PhoneListener();
    private final AudioManager.OnModeChangedListener modeListener = mode -> check();

    private final Runnable tick = new Runnable() {
        @Override public void run() {
            registerPhoneIfAllowed();
            check();
            handler.postDelayed(this, 1000);
        }
    };

    private class PhoneListener extends TelephonyCallback implements TelephonyCallback.CallStateListener {
        @Override public void onCallStateChanged(int state) {
            offHook = state == TelephonyManager.CALL_STATE_OFFHOOK;
            check();
        }
    }

    @Override protected void onServiceConnected() {
        if (audio != null) return;
        audio = getSystemService(AudioManager.class);
        telephony = getSystemService(TelephonyManager.class);
        getSystemService(NotificationManager.class).createNotificationChannel(
                new NotificationChannel("rec", "錄音狀態", NotificationManager.IMPORTANCE_LOW));
        audio.addOnModeChangedListener(getMainExecutor(), modeListener);
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            try {
                startForegroundService(new android.content.Intent(this, KeepService.class));
            } catch (IllegalStateException | SecurityException unavailable) {
                status("系統限制背景麥克風，請開啟一次 codex錄音以恢復待命。", false);
            }
        }
        handler.post(tick);
    }

    private void registerPhoneIfAllowed() {
        if (phoneRegistered || telephony == null ||
                checkSelfPermission(Manifest.permission.READ_PHONE_STATE) != PackageManager.PERMISSION_GRANTED) return;
        try {
            telephony.registerTelephonyCallback(getMainExecutor(), phoneListener);
            phoneRegistered = true;
        } catch (SecurityException | UnsupportedOperationException ignored) {
            // AudioManager also detects phone calls on devices without telephony callbacks.
        }
    }

    @Override public void onAccessibilityEvent(AccessibilityEvent event) {
        if (!LINE_PKG.contentEquals(String.valueOf(event.getPackageName()))) return;
        String window = String.valueOf(event.getClassName()).toLowerCase(java.util.Locale.ROOT);
        boolean callWindow = event.getEventType() == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
                && (window.contains("call") || window.contains("voip"));
        boolean callNotice = event.getEventType() == AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED
                && event.getParcelableData() instanceof Notification n
                && (Notification.CATEGORY_CALL.equals(n.category)
                    || Notification.CallStyle.class.getName().equals(n.extras.getString(Notification.EXTRA_TEMPLATE)));
        if (callWindow || callNotice) {
            trigger.noteLineCall(SystemClock.elapsedRealtime());
            check();
        }
    }
    @Override public void onInterrupt() {}

    @Override public void onDestroy() {
        destroyed = true;
        handler.removeCallbacks(tick);
        if (audio != null) audio.removeOnModeChangedListener(modeListener);
        if (phoneRegistered) telephony.unregisterTelephonyCallback(phoneListener);
        if (active != null) active.requestStop();
        stopService(new android.content.Intent(this, KeepService.class));
        writer.shutdown();
        super.onDestroy();
    }

    private void check() {
        if (destroyed || audio == null) return;
        if (trigger.observe(offHook, audio.getMode())) {
            if (active != null) active.requestStop();
            active = null;
        }
        boolean phone = trigger.mode == AudioManager.MODE_IN_CALL;
        long now = SystemClock.elapsedRealtime();
        if (!trigger.begin(trigger.isRequestedCall(now), active != null, now)) return;
        final long token = trigger.session;
        String label = phone ? "電話" : "LINE";
        final int attempt = trigger.attempts;
        status("偵測到" + label + "，啟動錄音（第 " + attempt + " 次）", true);
        active = new RecordingJob(this, label, attempt == 1, new RecordingJob.Listener() {
            @Override public void update(String message) {
                handler.post(() -> { if (!destroyed && trigger.session == token) status(message, true); });
            }
            @Override public void finish(String message, boolean saved) {
                handler.post(() -> {
                    if (trigger.session == token) {
                        active = null;
                        trigger.finished(token, SystemClock.elapsedRealtime());
                    }
                    if (trigger.session == token || trigger.mode == AudioManager.MODE_NORMAL)
                        status(message, false);
                });
            }
        });
        writer.execute(active);
    }

    private void status(String text, boolean ongoing) {
        prefs(this).edit().putString("lastStatus", text)
                .putLong("lastStatusTime", System.currentTimeMillis()).apply();
        Notification n = new Notification.Builder(this, "rec")
                .setSmallIcon(android.R.drawable.ic_btn_speak_now).setContentTitle("codex錄音")
                .setContentText(text).setOnlyAlertOnce(true).setOngoing(ongoing).build();
        try { getSystemService(NotificationManager.class).notify(1, n); } catch (SecurityException ignored) {}
    }

    static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences("p", MODE_PRIVATE);
    }
}
