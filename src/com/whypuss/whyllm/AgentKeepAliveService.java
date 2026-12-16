package com.whypuss.whyllm;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;

/**
 * 輕量前景保活服務：防止 vivo OriginOS / Android 後台殺進程（LMK）在切換到小紅書時把模型卸載或關掉無障礙服務。
 */
public class AgentKeepAliveService extends Service {

    private static final String CHANNEL_ID = "whyllm_agent_alive";
    private static final int NOTIF_ID = 505;
    public static final String EXTRA_STATUS = "status";

    public static void start(Context ctx, String statusText) {
        try {
            Intent i = new Intent(ctx, AgentKeepAliveService.class);
            i.putExtra(EXTRA_STATUS, statusText);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                ctx.startForegroundService(i);
            } else {
                ctx.startService(i);
            }
        } catch (Throwable ignored) {
        }
    }

    public static void stop(Context ctx) {
        try {
            ctx.stopService(new Intent(ctx, AgentKeepAliveService.class));
        } catch (Throwable ignored) {
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String text = (intent != null && intent.hasExtra(EXTRA_STATUS))
            ? intent.getStringExtra(EXTRA_STATUS)
            : "本地視覺模型待命中（防止系統後台清理）";
        Notification notif = buildNotification(text);
        try {
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
            } else {
                startForeground(NOTIF_ID, notif);
            }
        } catch (Throwable ignored) {
        }
        return START_STICKY;
    }

    private Notification buildNotification(String text) {
        int iconRes = getApplicationInfo().icon != 0 ? getApplicationInfo().icon : android.R.drawable.stat_notify_sync;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null && nm.getNotificationChannel(CHANNEL_ID) == null) {
                NotificationChannel ch = new NotificationChannel(
                    CHANNEL_ID, "whyllm 本地模型保活", NotificationManager.IMPORTANCE_LOW);
                ch.setDescription("切換至其他 App 操作時保護本地模型不被系統回收");
                nm.createNotificationChannel(ch);
            }
            return new Notification.Builder(this, CHANNEL_ID)
                .setContentTitle("whyllm 本地視覺代理")
                .setContentText(text)
                .setSmallIcon(iconRes)
                .setOngoing(true)
                .build();
        }
        return new Notification.Builder(this)
            .setContentTitle("whyllm 本地視覺代理")
            .setContentText(text)
            .setSmallIcon(iconRes)
            .setOngoing(true)
            .build();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
