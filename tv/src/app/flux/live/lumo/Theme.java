package app.flux.live.lumo;

import android.content.Context;
import android.content.res.Configuration;

/**
 * 影音库深浅色与 Flux 对齐：读 Flux 设置的 lightMode（prefs "tvlive"），
 * 影音库内不再单独切换。颜色走 @color 资源（values 浅色 / values-night 深色），
 * wrap 改 uiMode night 位让布局自动取对应一套。
 */
public final class Theme {

    public static final int DARK = 0;
    public static final int LIGHT = 1;

    private Theme() {
    }

    /** 把 base 包成「当前主题」的 Context（Activity.attachBaseContext 用） */
    public static Context wrap(Context base) {
        try {
            Configuration cfg = new Configuration(base.getResources().getConfiguration());
            int want = isLight(base)
                    ? Configuration.UI_MODE_NIGHT_NO
                    : Configuration.UI_MODE_NIGHT_YES;
            if ((cfg.uiMode & Configuration.UI_MODE_NIGHT_MASK) == want) return base;
            cfg.uiMode = (cfg.uiMode & ~Configuration.UI_MODE_NIGHT_MASK) | want;
            Context ctx = base.createConfigurationContext(cfg);
            // 个别老固件的 Resources 缓存不跟着刷新，再打一次补丁
            try {
                ctx.getResources().updateConfiguration(cfg, ctx.getResources().getDisplayMetrics());
            } catch (Throwable ignored) {
            }
            return ctx;
        } catch (Throwable t) {
            return base;
        }
    }

    public static boolean isLight(Context c) {
        try {
            return c.getSharedPreferences("tvlive", Context.MODE_PRIVATE)
                    .getBoolean("lightMode", false);
        } catch (Throwable t) {
            return false;
        }
    }

}
