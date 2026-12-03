package com.onesay.assistant.v2.jobs;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;
import android.util.Log;

/**
 * 省电白名单的 Android 胶水（lane-a 第 7 项）。
 *
 * <p>[mika-route D] root 执行（dumpsys deviceidle 白名单 + appops）已删：加白名单 / 还原改走系统设置页，
 * 由用户自己点。本文件只留偏好记录（原状态、自动开关）与提示文案，{@link #ensure} 不再自动加。
 * 只在 debug 变体生效：{@code com.onesay.assistant.v2.BuildVariant.IS_DEBUG} 是编译期常量。
 */
public final class PowerWhitelistHooks {

    private PowerWhitelistHooks() {}

    private static final String TAG = "PowerWL";
    static final String PREFS = "power_wl";
    static final String K_AUTO = "auto";
    static final String K_ORIGINAL = "original";

    static SharedPreferences sp(Context ctx) {
        return ctx.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    public static boolean variantSupported() {
        return com.onesay.assistant.v2.BuildVariant.IS_DEBUG;
    }

    public static boolean autoOn(Context ctx) {
        return sp(ctx).getBoolean(K_AUTO, true);
    }

    /** 服务启动时调。[mika-route D] 不再自动加白名单（无 root 执行）：直接返回，用户在控制台按提示手动去设置。 */
    public static void ensure(final Context ctx) {
        Log.i(TAG, "[POWER-WL] 自动加白名单已停用（Mika 路线无 root），请用户手动去系统设置");
    }

    /** 加白名单（控制台「加入」也走这里）。返回给人看的一句话。[mika-route D] 不再执行：只给去系统设置的提示。 */
    public static synchronized String apply(Context ctx) {
        if (!com.onesay.assistant.v2.BuildVariant.IS_DEBUG) return "release 包不改省电白名单（只在 debug 包生效）";
        Context app = ctx.getApplicationContext();
        String saved = sp(app).getString(K_ORIGINAL, "");
        PowerWhitelist.Original o = PowerWhitelist.Original.fromJson(saved);
        if (o != null && PowerWhitelist.applySteps(o).isEmpty()) return "已经在省电白名单里，没有改动（原状态已记录）";
        return "Mika 路线不再自动加白名单：到系统设置 › 电池优化里把 OneSay 设为「不进行电池优化」";
    }

    /** 一键还原：按记录的原状态撤销。[mika-route D] 不再执行：只给手动还原的提示，记录保留。 */
    public static synchronized String restore(Context ctx) {
        Context app = ctx.getApplicationContext();
        PowerWhitelist.Original o = PowerWhitelist.Original.fromJson(sp(app).getString(K_ORIGINAL, ""));
        if (o == null) {
            sp(app).edit().putBoolean(K_AUTO, false).commit();
            return "没有改动记录，不需要还原（已关闭自动加入）";
        }
        if (!o.pkg.equals(app.getPackageName())) return "记录的包名不对，没有还原";
        return "Mika 路线不再自动还原：到系统设置 › 电池优化里把 OneSay 改回原来的设置（记录保留）";
    }
}
