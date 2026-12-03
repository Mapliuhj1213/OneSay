package com.onesay.assistant.v2.platform;

import android.content.Context;
import android.content.SharedPreferences;

import com.onesay.assistant.v2.executor.ShellExecutor;
import com.onesay.plugin.api.exec.ExecBackend;
import com.onesay.plugin.api.exec.ExecBackends;
import com.onesay.plugin.api.exec.ExecResult;
import com.onesay.plugin.exec.shizuku.ShizukuExecBackend;
import com.onesay.plugin.exec.shizuku.ShizukuWhitelist;

/**
 * 宿主侧：注册执行后端插件（libs/plugins/exec-*），读写用户在「设备能力 › 执行后端」里的选择。
 * 默认不选任何后端 —— 开源构建的特权动作因此默认置灰；选中的后端报告可用后才点亮。
 *
 * <p>[mika-route D] root 后端（执行守护 / su 直连）已删除，只剩 Shizuku 一档；
 * {@link ShellExecutor#execute} 经 {@link #delegate()} 交给选中的后端，无后端时直接拒绝（见 {@link ExecTierRouter}）。
 */
public final class ExecBackendHost {
    private ExecBackendHost() {}

    public static final String PREFS = "onesay_exec";
    public static final String KEY_BACKEND = "backend";
    /** ★ priv-llm：「Shizuku 特权」插件开关（默认关）。 */
    public static final String KEY_SHIZUKU = "shizuku_enabled";

    private static volatile ShizukuExecBackend sShizuku;
    private static volatile boolean sShizukuOn;

    private static volatile boolean sInit;
    private static volatile Context sApp;

    public static void ensureInit(Context ctx) {
        if (sInit || ctx == null) return;
        synchronized (ExecBackendHost.class) {
            if (sInit) return;
            try {
            final Context app = ctx.getApplicationContext() != null ? ctx.getApplicationContext() : ctx;
            sApp = app;
            ShizukuExecBackend shz;
            try {
                ShizukuWhitelist wl = new ShizukuWhitelist(app.getPackageName());
                wl.setSelfInfo(new ShizukuWhitelist.SelfInfo() {   // ★ a11y-1118：读屏助手 argv 的期望值从 PackageManager 现取
                    @Override public String baseApk() {
                        try {
                            return app.getPackageManager().getApplicationInfo(app.getPackageName(), 0).sourceDir;
                        } catch (Throwable t) {
                            return null;
                        }
                    }

                    @Override public int uid() {
                        try {
                            return app.getPackageManager().getApplicationInfo(app.getPackageName(), 0).uid;
                        } catch (Throwable t) {
                            return -1;
                        }
                    }

                    @Override public String helperMain() {
                        return com.onesay.assistant.v2.fastscreen.FsProtocol.MAIN_CLASS;
                    }
                });
                shz = new ShizukuExecBackend(new ShizukuBridge(), wl);
            } catch (Throwable t) {
                shz = new ShizukuExecBackend();   // 库缺失 / 包名异常：不可用，但照样登记（设置页能看到原因）
            }
            sShizuku = shz;
            ExecBackends.register(shz);
            ExecBackends.select(sp(app).getString(KEY_BACKEND, ExecBackends.NONE));
            sShizukuOn = sp(app).getBoolean(KEY_SHIZUKU, false);
            sInit = true;
            } catch (Throwable t) {
                // 宿主环境不完整（例如 JVM 单测里的假 Context）：不注册任何后端 = 特权动作保持置灰。
            }
        }
    }

    /** 设置页：选后端（"" = 不选）。 */
    public static void select(Context ctx, final String id) {
        ensureInit(ctx);
        sp(ctx).edit().putString(KEY_BACKEND, id == null ? ExecBackends.NONE : id).apply();
        ExecBackends.select(id);
    }

    /** ★ priv-llm：「Shizuku 特权」开关（默认关）。 */
    public static boolean shizukuEnabled(Context ctx) {
        ensureInit(ctx);
        return sShizukuOn;
    }

    /** 打开时：Shizuku 在跑但没授权 → 弹 Shizuku 的授权框。关掉 = 之后的命令不再经 Shizuku。 */
    public static void setShizukuEnabled(Context ctx, boolean on) {
        ensureInit(ctx);
        sp(ctx).edit().putBoolean(KEY_SHIZUKU, on).apply();
        sShizukuOn = on;
        if (on) ShizukuBridge.requestPermissionIfNeeded();
    }

    /** 控制台用：插件关 → null（不显示）；开 → Shizuku 此刻可不可用。 */
    public static Boolean shizukuReady(Context ctx) {
        ensureInit(ctx);
        ShizukuExecBackend s = sShizuku;
        if (!sShizukuOn && !ShizukuExecBackend.ID.equals(ExecBackends.selected())) return null;
        return s != null && s.available() == ExecBackend.Tri.YES;
    }

    public static ShizukuExecBackend shizuku() {
        return sShizuku;
    }

    /** ★ priv-llm：按执行档位（Shizuku 白名单 / 拒绝）决定这条命令走哪里，见 {@link ExecTierRouter}。 */
    public static ExecTierRouter.Route route(String command) {
        if (!sInit) return new ExecTierRouter.Route(ExecTierRouter.Kind.DENY, null, "NOT_INIT");
        return ExecTierRouter.route(command, ExecBackends.ready(), sShizuku, sShizukuOn);
    }

    /**
     * {@link ShellExecutor} 用：选中的后端此刻可用 → 返回它；否则 null（调用方直接拒绝）。
     */
    public static ExecBackend delegate() {
        if (!sInit) return null;
        return ExecBackends.ready();
    }

    /**
     * ★ a11y-1118：这条命令此刻是不是落在 Shizuku 档（Shizuku 开着且可用）。
     * 读屏助手据此改发精确 argv（{@link #spawnFastScreenHelper}），识屏截图据此先试外部缓存目录。
     */
    public static boolean shizukuTier(Context ctx) {
        ensureInit(ctx);
        if (!sInit) return false;
        return ExecTierRouter.isShizukuTier(ExecBackends.ready(), sShizuku, sShizukuOn);
    }

    /** ★ a11y-1118：经 Shizuku 起读屏助手（精确 argv，白名单逐项核对）。返回 null = 此刻不走 Shizuku 档。 */
    public static ExecResult spawnFastScreenHelper(Context ctx, long settleMs) {
        if (!shizukuTier(ctx)) return null;
        ShizukuExecBackend s = sShizuku;
        if (s == null) return null;
        Context app = ctx.getApplicationContext() != null ? ctx.getApplicationContext() : ctx;
        String apk;
        int uid;
        try {
            android.content.pm.ApplicationInfo ai = app.getPackageManager().getApplicationInfo(app.getPackageName(), 0);
            apk = ai.sourceDir;
            uid = ai.uid;
        } catch (Throwable t) {
            return ExecResult.down("读不到本包安装路径");
        }
        return s.spawnHelper(ShizukuWhitelist.helperArgv(app.getPackageName(), apk, uid, com.onesay.assistant.v2.fastscreen.FsProtocol.MAIN_CLASS), settleMs);
    }

    /** ★ fix/1123-bug1 B5：刚经 Shizuku 起的读屏助手的标准输入 / 输出（{@link com.onesay.assistant.v2.fastscreen.FsStdio}）；没有返回 null。 */
    public static com.onesay.assistant.v2.fastscreen.FsStdio.Pipes takeFastScreenPipes() {
        try {
            return ShizukuBridge.takeHelperPipes();
        } catch (Throwable t) {
            return null;
        }
    }

    private static SharedPreferences sp(Context ctx) {
        return ctx.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }
}
