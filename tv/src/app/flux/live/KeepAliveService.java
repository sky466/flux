package app.flux.live;

import android.app.Notification;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.IBinder;

/**
 * 前台保活服务：后端推送/投屏常驻时把进程重要性抬到前台，
 * 免得打开系统安装器等界面时，老电视内存紧张把 Flux 杀掉（装完发现程序关了）。
 */
public class KeepAliveService extends Service {

    public static void start(Context ctx) {
        try {
            ctx.startService(new Intent(ctx, KeepAliveService.class));
        } catch (Throwable ignored) {
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        try {
            Intent open = new Intent(this, MainActivity.class);
            open.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP
                    | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            PendingIntent pi = PendingIntent.getActivity(this, 0, open, 0);
            Notification n = new Notification.Builder(this)
                    .setSmallIcon(getResources().getIdentifier(
                            "icon", "drawable", getPackageName()))
                    .setContentTitle("Flux")
                    .setContentText("推送 / 投屏 / 影音库运行中")
                    .setContentIntent(pi)
                    .setOngoing(true)
                    .build();
            startForeground(8421, n);
        } catch (Throwable ignored) {
        }
        return START_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
