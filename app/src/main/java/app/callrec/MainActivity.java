package app.callrec;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ContentUris;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.provider.MediaStore;
import android.provider.Settings;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;

public class MainActivity extends Activity {
    private TextView status;
    private TextView lastResult;
    private Button next;
    private ArrayAdapter<String> adapter;
    private final List<Uri> uris = new ArrayList<>();
    private final SharedPreferences.OnSharedPreferenceChangeListener updates = (sp, key) -> {
        if ("lastStatusTime".equals(key)) {
            showLastResult();
            if (sp.getString("lastStatus", "").startsWith("已儲存")) loadList();
        }
    };

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        int pad = (int) (16 * getResources().getDisplayMetrics().density);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(pad, pad, pad, pad);
        root.setFitsSystemWindows(true);

        status = new TextView(this);
        status.setTextSize(16);
        root.addView(status);

        next = new Button(this);
        next.setOnClickListener(v -> doNextStep());
        root.addView(next);

        TextView tip = new TextView(this);
        tip.setText("錄音存在 Music/codex錄音，點選檔案即可播放。\n收音取決於手機和耳機，請在首次通話後回聽雙方聲音。");
        root.addView(tip);
        lastResult = new TextView(this);
        root.addView(lastResult);

        ListView list = new ListView(this);
        list.setFitsSystemWindows(true);
        list.addHeaderView(root, null, false);
        adapter = new ArrayAdapter<>(this, android.R.layout.simple_list_item_1);
        list.setAdapter(adapter);
        list.setOnItemClickListener((p, v, position, id) -> {
            int i = position - list.getHeaderViewsCount();
            if (i >= 0 && i < uris.size()) startActivity(new Intent(Intent.ACTION_VIEW)
                    .setDataAndType(uris.get(i), "audio/*").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION));
        });
        list.setOnItemLongClickListener((p, v, position, id) -> {
            int i = position - list.getHeaderViewsCount();
            if (i < 0 || i >= uris.size()) return false;
            Uri selected = uris.get(i);
            new AlertDialog.Builder(this)
                    .setMessage("刪除 " + adapter.getItem(i) + "？")
                    .setPositiveButton("刪除", (d, w) -> {
                        getContentResolver().delete(selected, null, null);
                        loadList();
                    })
                    .setNegativeButton("取消", null)
                    .show();
            return true;
        });
        setContentView(list);
    }

    @Override
    protected void onResume() {
        super.onResume();
        RecService.prefs(this).registerOnSharedPreferenceChangeListener(updates);
        refreshSettings();
    }

    @Override protected void onPause() {
        RecService.prefs(this).unregisterOnSharedPreferenceChangeListener(updates);
        super.onPause();
    }

    private void showLastResult() {
        SharedPreferences p = RecService.prefs(this);
        long time = p.getLong("lastStatusTime", 0);
        String stamp = time == 0 ? "" : android.text.format.DateFormat.getTimeFormat(this).format(new java.util.Date(time)) + " ";
        lastResult.setText("最近錄音動作　" + stamp + p.getString("lastStatus", "尚未偵測到通話"));
    }

    private void refreshSettings() {
        boolean allowed = hasPerms();
        boolean ready = allowed && a11yOn();
        if (ready) startForegroundService(new Intent(this, KeepService.class));
        else stopService(new Intent(this, KeepService.class));
        status.setText(ready ? "已設定自動錄音。偵測到電話或 LINE 通話後會嘗試錄音，掛斷後存檔。"
                : "首次使用請授予權限，並在 Android 無障礙服務中啟用「codex錄音」。");
        next.setVisibility(ready ? android.view.View.GONE : android.view.View.VISIBLE);
        next.setText(allowed ? "開啟 codex錄音 無障礙服務" : "允許麥克風及電話權限");
        showLastResult();
        loadList();
    }

    private void doNextStep() {
        if (!hasPerms()) {
            if (RecService.prefs(this).getBoolean("asked", false)
                    && (blocked(Manifest.permission.RECORD_AUDIO) || blocked(Manifest.permission.READ_PHONE_STATE))) {
                startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + getPackageName())));
                return;
            }
            RecService.prefs(this).edit().putBoolean("asked", true).apply();
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO, Manifest.permission.READ_PHONE_STATE,
                    Manifest.permission.POST_NOTIFICATIONS}, 1);
        } else {
            startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS));
        }
    }

    private boolean blocked(String permission) {
        return checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED
                && !shouldShowRequestPermissionRationale(permission);
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] p, int[] r) {
        super.onRequestPermissionsResult(code, p, r);
        refreshSettings();
    }

    private boolean hasPerms() {
        return checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
                && checkSelfPermission(Manifest.permission.READ_PHONE_STATE) == PackageManager.PERMISSION_GRANTED;
    }

    private boolean a11yOn() {
        String s = Settings.Secure.getString(getContentResolver(), Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
        return s != null && s.contains(getPackageName() + "/");
    }

    private void loadList() {
        adapter.clear();
        uris.clear();
        try (Cursor c = getContentResolver().query(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                new String[]{MediaStore.Audio.Media._ID, MediaStore.Audio.Media.DISPLAY_NAME},
                MediaStore.Audio.Media.RELATIVE_PATH + " = ? AND " + MediaStore.Audio.Media.IS_PENDING + " = 0",
                new String[]{RecService.FOLDER + "/"},
                MediaStore.Audio.Media.DATE_ADDED + " DESC")) {
            while (c != null && c.moveToNext()) {
                uris.add(ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, c.getLong(0)));
                adapter.add(c.getString(1));
            }
        }
    }
}
