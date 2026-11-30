package com.lanshare.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.IBinder;
import android.util.Log;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;

/**
 * 把手机变成主机：在本机启动与桌面端完全一致的服务，
 * 另一台手机/电脑连上来即可互传，不需要中间有一台电脑。
 */
public class HostService extends Service {

    static volatile LanServer SERVER;
    private static final String CHANNEL = "lanshare_host";
    private static final int NOTIFY_ID = 0x4C53;
    private WifiManager.WifiLock wifiLock;

    static boolean isRunning() {
        return SERVER != null && SERVER.getPort() > 0;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        startForegroundSafely(getString(R.string.host_notify_title), getString(R.string.hosting));

        if (SERVER != null && SERVER.getPort() > 0) {
            // 已在运行，直接把地址告诉界面
            updateNotification(SERVER.getPrimaryUrl());
            return START_STICKY;
        }

        System.setProperty("lanshare.name", Build.MODEL == null ? "Android" : Build.MODEL);
        acquireWifiLock();

        new Thread(new Runnable() {
            public void run() {
                try {
                    File dir = getExternalFilesDir("share");
                    if (dir == null) dir = new File(getFilesDir(), "share");
                    LanServer server = new LanServer(dir, new LanServer.Source() {
                        public InputStream open(String path) throws IOException {
                            try {
                                return getAssets().open("web/" + path);
                            } catch (IOException e) {
                                return null;
                            }
                        }
                    });
                    server.start();
                    SERVER = server;
                    updateNotification(server.getPrimaryUrl());
                    Log.i("LanShare", "host started " + server.getPrimaryUrl());
                } catch (Exception e) {
                    Log.e("LanShare", "host start failed", e);
                    updateNotification(null);
                }
            }
        }, "lanshare-host").start();

        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        LanServer s = SERVER;
        SERVER = null;
        if (s != null) s.stop();
        releaseWifiLock();
        super.onDestroy();
    }

    // ------------------------------------------------------------ 通知

    private void startForegroundSafely(String title, String text) {
        try {
            if (Build.VERSION.SDK_INT >= 26) {
                NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
                if (nm != null && nm.getNotificationChannel(CHANNEL) == null) {
                    NotificationChannel ch = new NotificationChannel(CHANNEL, getString(R.string.host_channel),
                            NotificationManager.IMPORTANCE_LOW);
                    ch.setShowBadge(false);
                    nm.createNotificationChannel(ch);
                }
            }
            startForeground(NOTIFY_ID, build(title, text));
        } catch (Exception e) {
            Log.e("LanShare", "startForeground failed", e);
        }
    }

    private Notification build(String title, String text) {
        Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL)
                : new Notification.Builder(this);
        b.setContentTitle(title)
                .setContentText(text)
                .setSmallIcon(R.drawable.ic_stat)
                .setOngoing(true)
                .setOnlyAlertOnce(true);
        Intent open = new Intent(this, MainActivity.class);
        open.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent pi = PendingIntent.getActivity(this, 0, open,
                Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
                        : PendingIntent.FLAG_UPDATE_CURRENT);
        b.setContentIntent(pi);
        return Build.VERSION.SDK_INT >= 16 ? b.build() : b.getNotification();
    }

    private void updateNotification(String url) {
        try {
            String text = url == null ? getString(R.string.host_failed)
                    : getString(R.string.host_notify_text, url);
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) nm.notify(NOTIFY_ID, build(getString(R.string.host_notify_title), text));
        } catch (Exception ignored) {
        }
    }

    // ------------------------------------------------------------ Wi-Fi 保持

    private void acquireWifiLock() {
        try {
            WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            if (wm != null) {
                wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "lanshare:host");
                wifiLock.setReferenceCounted(false);
                wifiLock.acquire();
            }
        } catch (Exception ignored) {
        }
    }

    private void releaseWifiLock() {
        try {
            if (wifiLock != null && wifiLock.isHeld()) wifiLock.release();
        } catch (Exception ignored) {
        }
        wifiLock = null;
    }
}
