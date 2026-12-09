package app.callrec;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.IBinder;

/**
 * 常駐前景服務（麥克風類型）。必須在 App 開在前景時啟動，之後整個程序才保有背景用麥克風的資格；
 * 錄音本身仍在 RecService 做。
 */
public class KeepService extends Service {
    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        getSystemService(NotificationManager.class).createNotificationChannel(
                new NotificationChannel("keep", "待命中（可關閉此類通知）", NotificationManager.IMPORTANCE_MIN));
        Notification n = new Notification.Builder(this, "keep")
                .setSmallIcon(android.R.drawable.ic_btn_speak_now)
                .setContentTitle("codex錄音").setContentText("電話與 LINE 自動錄音待命中")
                .build();
        try {
            startForeground(2, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE);
        } catch (Exception e) {
            stopSelf(); // 背景被系統重啟時不允許，等使用者下次打開 App 再啟動
            return START_NOT_STICKY;
        }
        return START_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
