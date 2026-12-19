package app.flux.live;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;

/**
 * 自更新完成后自动重新打开 Flux。
 * 覆盖安装自己时系统必然杀掉进程，装完停在桌面像「程序关了」；
 * 只有从后端推送安装自己时才置 relaunchAfterInstall 标记，
 * 其它途径更新不打扰。
 */
public class UpdateReceiver extends BroadcastReceiver {

    public static final String PREF = "relaunchAfterInstall";

    /** 安装完成后删掉后端推送的安装包，不在 Download 里留垃圾 */
    public static void cleanupInstallFile(Context ctx) {
        cleanupInstallFile(ctx, false);
    }

    /** onlyStale=true 时只删 10 分钟前的，避免误删正在安装的包 */
    public static void cleanupInstallFile(Context ctx, boolean onlyStale) {
        long cutoff = System.currentTimeMillis() - 10 * 60 * 1000L;
        try {
            java.io.File dir = android.os.Environment
                    .getExternalStoragePublicDirectory(
                            android.os.Environment.DIRECTORY_DOWNLOADS);
            if (dir != null) {
                java.io.File[] files = dir.listFiles();
                if (files != null) {
                    for (java.io.File f : files) {
                        String n = f.getName();
                        if (n.startsWith("flux-install") && n.endsWith(".apk")
                                && (!onlyStale || f.lastModified() < cutoff)) {
                            f.delete();
                        }
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        try {
            java.io.File f = new java.io.File(ctx.getFilesDir(), "update.apk");
            if (!onlyStale || f.lastModified() < cutoff) f.delete();
        } catch (Throwable ignored) {
        }
    }

    @Override
    public void onReceive(Context ctx, Intent intent) {
        cleanupInstallFile(ctx);
        if (intent == null) return;
        // 自更新：系统只发 MY_PACKAGE_REPLACED（无 data）给被替换的包自己，
        // PACKAGE_REPLACED 不发给自己。两者都认。
        boolean self = Intent.ACTION_MY_PACKAGE_REPLACED.equals(intent.getAction());
        if (!self) {
            if (intent.getData() == null) return;
            if (!ctx.getPackageName().equals(intent.getData().getSchemeSpecificPart())) {
                return;
            }
        }
        SharedPreferences prefs = ctx.getSharedPreferences("tvlive", Context.MODE_PRIVATE);
        long at = prefs.getLong(PREF, 0);
        prefs.edit().remove(PREF).commit();
        // 标记是 10 分钟内推送安装时置的才自动打开
        if (at <= 0 || System.currentTimeMillis() - at > 10 * 60 * 1000L) return;
        Intent open = new Intent(ctx, MainActivity.class);
        open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                | Intent.FLAG_ACTIVITY_CLEAR_TOP
                | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        try {
            ctx.startActivity(open);
        } catch (Throwable ignored) {
        }
    }
}
