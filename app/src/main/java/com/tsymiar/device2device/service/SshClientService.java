package com.tsymiar.device2device.service;

import android.app.Notification;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;
import android.text.TextUtils;
import android.util.Log;

import androidx.core.app.NotificationCompat;

import com.tsymiar.device2device.R;
import com.tsymiar.device2device.activity.SshClientActivity;
import com.tsymiar.device2device.utils.SshClientHolder;

/** SSH 连接的前台服务：状态栏常驻通知，下拉点击即可回到会话界面。 */
public class SshClientService extends Service {
    private static final String TAG = "SshClientService";
    private static final String CHANNEL_ID = "ssh_client_foreground";
    private static final int NOTIFICATION_ID = 1002;

    /** 保活锁：切后台/锁屏后防 CPU 与 WiFi 休眠把 SSH TCP 连接掐断 */
    private PowerManager.WakeLock wakeLock;
    private WifiManager.WifiLock wifiLock;

    public static final String ACTION_START = "com.tsymiar.device2device.ssh.START";
    public static final String ACTION_STOP = "com.tsymiar.device2device.ssh.STOP";
    public static final String EXTRA_TITLE = "title";

    public static void start(Context ctx, String title) {
        Intent i = new Intent(ctx, SshClientService.class);
        i.setAction(ACTION_START);
        i.putExtra(EXTRA_TITLE, title);
        ctx.startForegroundService(i);
    }

    public static void stop(Context ctx) {
        Intent i = new Intent(ctx, SshClientService.class);
        i.setAction(ACTION_STOP);
        ctx.stopService(i);
    }

    @Override
    public void onCreate() {
        super.onCreate();
        createChannel();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        // 仅显式 STOP 才停；系统重建时 intent 为 null，当作恢复而非停止以免丢保活
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            // 先断开连接，再退出前台服务
            new Thread(() -> {
                // 仅主动断开才调 disconnect()；对端断链后要留着自动重连，不能把它取消掉
                if (SshClientHolder.get().core().isConnected()
                        || SshClientHolder.get().core().isConnecting()) {
                    SshClientHolder.get().core().disconnect();
                }
                SshClientHolder.get().setSession(null, null);
                releaseKeepAliveLocks();
                stopForeground(true);
                stopSelf();
            }, "ssh-client-stop").start();
            return START_NOT_STICKY;
        }
        // 进程被杀后服务重启时连接已不存在，别留一个误导性的常驻通知
        if (!SshClientHolder.get().core().isConnected()) {
            releaseKeepAliveLocks();
            stopForeground(true);
            stopSelf();
            return START_NOT_STICKY;
        }
        String title = intent == null ? null : intent.getStringExtra(EXTRA_TITLE);
        if (TextUtils.isEmpty(title)) {
            // 重建时从持有者恢复会话标题
            title = SshClientHolder.get().getSessionName();
        }
        if (TextUtils.isEmpty(title)) {
            title = getString(R.string.ssh_client_title);
        }
        startForeground(NOTIFICATION_ID, buildNotification(title));
        acquireKeepAliveLocks();
        return START_STICKY;
    }

    /** 持有部分唤醒锁 + WiFi 高性能锁，保证 App 退到后台后 TCP 不被系统休眠切断 */
    private void acquireKeepAliveLocks() {
        try {
            if (wakeLock == null) {
                PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "device2device:ssh-client");
                wakeLock.setReferenceCounted(false);
            }
            if (!wakeLock.isHeld()) {
                wakeLock.acquire();
            }
        } catch (Exception e) {
            Log.w(TAG, "acquire wake lock failed: " + e.getMessage());
        }
        try {
            if (wifiLock == null) {
                WifiManager wm = (WifiManager) getApplicationContext()
                        .getSystemService(Context.WIFI_SERVICE);
                wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF,
                        "device2device:ssh-client");
                wifiLock.setReferenceCounted(false);
            }
            if (!wifiLock.isHeld()) {
                wifiLock.acquire();
            }
        } catch (Exception e) {
            Log.w(TAG, "acquire wifi lock failed: " + e.getMessage());
        }
    }

    private void releaseKeepAliveLocks() {
        try {
            if (wakeLock != null && wakeLock.isHeld()) {
                wakeLock.release();
            }
        } catch (Exception ignored) {
        }
        try {
            if (wifiLock != null && wifiLock.isHeld()) {
                wifiLock.release();
            }
        } catch (Exception ignored) {
        }
    }

    private Notification buildNotification(String title) {
        Intent open = new Intent(this, SshClientActivity.class);
        String sid = SshClientHolder.get().getSessionId();
        if (!TextUtils.isEmpty(sid)) {
            open.putExtra("conn_id", sid);
        }
        open.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        int piFlags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            piFlags |= PendingIntent.FLAG_IMMUTABLE;
        }
        PendingIntent pi = PendingIntent.getActivity(this, 0, open, piFlags);

        Intent stopIntent = new Intent(this, SshClientService.class).setAction(ACTION_STOP);
        PendingIntent stopPi = PendingIntent.getService(this, 1, stopIntent, piFlags);

        return new NotificationCompat.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat_notify)
                .setContentTitle(getString(R.string.ssh_notify_title))
                .setContentText(title)
                .setOngoing(true)
                .setContentIntent(pi)
                .addAction(android.R.drawable.ic_menu_close_clear_cancel,
                        getString(R.string.ssh_disconnect), stopPi)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
                .build();
    }

    private void createChannel() {
        com.tsymiar.device2device.utils.NotificationHelper.ensureChannel(
                this, CHANNEL_ID, getString(R.string.ssh_notify_channel),
                NotificationManager.IMPORTANCE_LOW, null, false);
    }

    @Override
    public void onDestroy() {
        releaseKeepAliveLocks();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
