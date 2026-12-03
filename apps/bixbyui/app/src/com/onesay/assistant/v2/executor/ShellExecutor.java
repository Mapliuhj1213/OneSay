package com.onesay.assistant.v2.executor;

import android.content.Context;
import android.util.Log;

/**
 * [mika-route D] 本地捷径 + Shizuku 分发器（原 root 守护文件 IPC 已删除）。
 *
 * 核心设计：
 * 1. 业务逻辑完全不感知特权后端的存在；
 * 2. 不需要特权的命令先走 App 内本地捷径（电量 / 媒体音量 / 默认浏览器 / 开链接）；
 * 3. 其余命令经 {@link #viaBackend} 交给选中的后端（只剩 Shizuku 白名单档），白名单外直接拒绝；
 * 4. 超时上限 12 秒（轮询类只读命令 1.5 秒）。
 */
public class ShellExecutor implements ShellRunner {

    private static final String TAG = "ShellExecutor";
    /** ★ fix-1118：BatteryManager 粘性广播读电量 / 温度 / 充电状态，输出与 dumpsys battery 同格式。读不到 = null。 */
    /** ★ meizu-1118 B8：媒体音量 App 内 AudioManager 读写（不需要特权）。失败 = null（交特权通道）。 */
    private ShellResponse localMediaVolume(int op) {
        try {
            android.media.AudioManager am = (android.media.AudioManager) mContext.getSystemService(Context.AUDIO_SERVICE);
            if (am == null) return null;
            int max = am.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC);
            if (max <= 0) return null;
            com.onesay.assistant.v2.util.MediaVolumeScale.set(max);
            if (op >= 0) {
                am.setStreamVolume(android.media.AudioManager.STREAM_MUSIC, Math.min(op, max), 0);
                Log.i(TAG, "[EXEC] 媒体音量（App 内 AudioManager，不经特权通道）");
            }
            int v = am.getStreamVolume(android.media.AudioManager.STREAM_MUSIC);
            return new ShellResponse(0, com.onesay.assistant.v2.platform.ShizukuCompat.mediaVolumeOut(v, max), false, false);
        } catch (Throwable t) {
            Log.w(TAG, "[EXEC] App 内媒体音量失败，交特权通道: " + t.getClass().getSimpleName());
            return null;
        }
    }

    private ShellResponse localBattery(String command) {
        try {
            android.content.Intent b = mContext.registerReceiver(null, new android.content.IntentFilter(android.content.Intent.ACTION_BATTERY_CHANGED));
            if (b == null) return null;
            int lv = b.getIntExtra(android.os.BatteryManager.EXTRA_LEVEL, -1), sc = b.getIntExtra(android.os.BatteryManager.EXTRA_SCALE, 100);
            int pct = lv < 0 || sc <= 0 ? -1 : Math.round(lv * 100f / sc);
            int plug = b.getIntExtra(android.os.BatteryManager.EXTRA_PLUGGED, 0);
            String out = com.onesay.assistant.v2.platform.ShizukuCompat.localBatteryDump(command, pct,
                    b.getIntExtra(android.os.BatteryManager.EXTRA_TEMPERATURE, Integer.MIN_VALUE),
                    b.getIntExtra(android.os.BatteryManager.EXTRA_STATUS, -1),
                    (plug & android.os.BatteryManager.BATTERY_PLUGGED_AC) != 0, (plug & android.os.BatteryManager.BATTERY_PLUGGED_USB) != 0);
            Log.i(TAG, "[EXEC] 电量本地读取（BatteryManager，不经特权通道）");
            return new ShellResponse(0, out, false, false);
        } catch (Throwable t) {
            return null;
        }
    }

    /** ★ fix-1118：本地查默认浏览器（VIEW http://example.com 的默认处理者）。查不到 = null（交特权通道）。 */
    private ShellResponse localResolveBrowser() {
        try {
            android.content.Intent it = new android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse("http://example.com"));
            it.addCategory(android.content.Intent.CATEGORY_BROWSABLE);
            android.content.pm.ResolveInfo ri = mContext.getPackageManager().resolveActivity(it, android.content.pm.PackageManager.MATCH_DEFAULT_ONLY);
            if (ri == null || ri.activityInfo == null) return new ShellResponse(0, "No activity found", false, false);
            Log.i(TAG, "[EXEC] 默认浏览器本地查询（PackageManager，不经特权通道）");
            return new ShellResponse(0, ri.activityInfo.packageName + "/" + ri.activityInfo.name, false, false);
        } catch (Throwable t) {
            return null;
        }
    }

    private static final long TIMEOUT_MS = 12000;
    /** 后端拒绝的 rc（与 ShizukuExecBackend.RC_DENIED 同值）。 */
    public static final int RC_DENIED = 77;
    /** 轮询类只读命令的上限（≤1.5 s）。 */
    public static final long POLL_TIMEOUT_MS = 1500;

    /** 拒绝原因 → 给人看的说明（原 ExecProtocol.describeDeny，守护文案已改）。 */
    public static String describeDeny(String reason) {
        String r = reason == null ? "" : reason;
        // ★ fix-1118：Shizuku 拒的不是 root 守护（真机 c07：没 root 的手机上提示「root 守护拒绝执行」）
        if (r.startsWith("SHIZUKU_")) return "Shizuku 没有执行（这条命令不在 OneSay 给 Shizuku 的固定命令清单里：" + r + "）";
        if (r.startsWith("NO_BACKEND") || r.startsWith("NOT_INIT")) return "没有可用的执行后端（Shizuku 未打开或未授权）";
        return "执行被拒绝（命令不在安全白名单内：" + r + "）";
    }

    private final Context mContext;

    public static class ShellResponse {
        public final int rc;
        public final String output;
        public final boolean isTimeout;
        public final boolean isDown;
        /** B-2：轮询命令拿不到 IPC 锁、本轮被跳过（命令根本没发出去）。 */
        public final boolean isBusy;
        /**
         * 被后端拒绝（rc=77 + {@code DENY <原因>}）——命令根本没执行，不是「命令失败」。
         * {@link #output} 是给人看的说明（见 {@link ShellExecutor#describeDeny}）。
         */
        public final boolean isDenied;
        /** 后端给的拒绝原因（如 {@code PROG_NOT_WHITELISTED(sh)}）；没被拒为空串。 */
        public final String denyReason;

        public ShellResponse(int rc, String output, boolean isTimeout, boolean isDown) {
            this(rc, output, isTimeout, isDown, false);
        }

        public ShellResponse(int rc, String output, boolean isTimeout, boolean isDown, boolean isBusy) {
            this(rc, output, isTimeout, isDown, isBusy, null);
        }

        /** @param denyReason 非 null = 被守护拒绝（rc 应为 77）。 */
        public ShellResponse(int rc, String output, boolean isTimeout, boolean isDown, boolean isBusy, String denyReason) {
            this.rc = rc;
            this.output = output != null ? output : "";
            this.isTimeout = isTimeout;
            this.isDown = isDown;
            this.isBusy = isBusy;
            this.isDenied = denyReason != null;
            this.denyReason = denyReason != null ? denyReason : "";
        }

        /** 后端拒绝的响应。 */
        public static ShellResponse denied(String reason) {
            String r = reason == null ? "" : reason;
            return new ShellResponse(RC_DENIED, describeDeny(r), false, false, false, r);
        }

        /** 「通道正忙，本轮跳过」的响应（rc=-2）。 */
        public static ShellResponse busy() {
            return new ShellResponse(-2, "通道正忙，跳过本轮", false, false, true);
        }

        public boolean isSuccess() {
            return rc == 0 && !isTimeout && !isDown;
        }
    }

    public ShellExecutor(Context context) {
        this.mContext = context.getApplicationContext();
        com.onesay.assistant.v2.platform.ExecBackendHost.ensureInit(this.mContext);
    }

    /** 用户选了执行后端（只剩 Shizuku）且可用时，命令交给它；否则直接拒绝（见 ExecTierRouter）。 */
    private static ShellResponse viaBackend(String command, long timeoutMs) {
        // ★ priv-llm：执行档位 Shizuku 特权（白名单）/ 拒绝，见 ExecTierRouter
        com.onesay.assistant.v2.platform.ExecTierRouter.Route rt = com.onesay.assistant.v2.platform.ExecBackendHost.route(command);
        String grep = null;
        if (rt.kind == com.onesay.assistant.v2.platform.ExecTierRouter.Kind.DENY && rt.denyReason != null && rt.denyReason.startsWith("SHIZUKU_")) {
            // ★ fix-1118：模板旧写法（service call bluetooth_manager / dumpsys battery | grep）换成白名单里的等价命令再判一次，不放宽白名单
            com.onesay.assistant.v2.platform.ShizukuCompat.Rewrite w = com.onesay.assistant.v2.platform.ShizukuCompat.rewrite(command);
            if (w != null) {
                com.onesay.assistant.v2.platform.ExecTierRouter.Route r2 = com.onesay.assistant.v2.platform.ExecBackendHost.route(w.command);
                if (r2.kind == com.onesay.assistant.v2.platform.ExecTierRouter.Kind.BACKEND) {
                    rt = r2;
                    command = w.command;
                    grep = w.grep;
                }
            }
        }
        if (rt.kind == com.onesay.assistant.v2.platform.ExecTierRouter.Kind.DENY) return ShellResponse.denied(rt.denyReason);
        com.onesay.plugin.api.exec.ExecResult r = rt.backend.run(command, timeoutMs);
        if (r.rc == RC_DENIED && r.output.startsWith("DENY ")) return ShellResponse.denied(r.output.substring(5).trim());
        return new ShellResponse(r.rc, com.onesay.assistant.v2.platform.ShizukuCompat.filter(r.output, grep), r.timedOut, r.backendDown);
    }

    /**
     * 执行指定 shell 指令：先走本地捷径，再经 Shizuku 白名单后端；白名单外直接拒绝。
     *
     * @param command shell 指令行
     * @return 结构化 Shell 响应
     */
    @Override
    public ShellResponse execute(String command) {
        if (command == null || command.trim().length() == 0) {
            return new ShellResponse(0, "", false, false);
        }
        // ★ fix-1118：电量不需要任何特权 —— 「dumpsys battery | grep level」直接用 BatteryManager 本地答（没 root / 没 Shizuku 也能用）
        if (com.onesay.assistant.v2.platform.ShizukuCompat.isBatteryRead(command) && !"dumpsys battery".equals(command.trim())) {
            ShellResponse lb = localBattery(command);
            if (lb != null) return lb;
        }
        // ★ fix-1118「默认浏览器是什么」：resolve-activity 不在 Shizuku 白名单里 → App 自己 PackageManager.resolveActivity（targetSdk 28，无包可见性限制），
        //   输出与 cmd package resolve-activity --brief 末行同格式（包名/类名），ShellPrograms.BROWSER_CHECK 照常解析
        if (com.onesay.assistant.v2.executor.backend.ShellPrograms.RESOLVE_BROWSER.equals(command.trim())) {
            ShellResponse lr = localResolveBrowser();
            if (lr != null) return lr;
        }
        int mv = com.onesay.assistant.v2.platform.ShizukuCompat.mediaVolume(command);   // ★ meizu-1118 B8
        if (mv != -1) {
            ShellResponse lv = localMediaVolume(mv);
            if (lv != null) return lv;
        }
        // ★ fix-1118 B19 真机：只打开一个应用商店 / 网页链接 → App 自己 startActivity（Shizuku 白名单不放带引号的 am start）
        String viewUri = com.onesay.assistant.v2.platform.ShizukuCompat.viewUri(command);
        if (viewUri != null) {
            try {
                android.content.Intent it = new android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(viewUri));
                it.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
                mContext.startActivity(it);
                Log.i(TAG, "[EXEC] 打开链接（App 内 startActivity，不经特权通道）");
                return new ShellResponse(0, "Starting: Intent { act=android.intent.action.VIEW }", false, false);
            } catch (Throwable t) {
                Log.w(TAG, "[EXEC] App 内打开链接失败，交特权通道: " + t.getClass().getSimpleName());
            }
        }
        ShellResponse viaB = viaBackend(command, TIMEOUT_MS);
        if (!viaB.isSuccess() && com.onesay.assistant.v2.platform.ShizukuCompat.isBatteryRead(command)) {
            ShellResponse lb = localBattery(command);
            if (lb != null) return lb;
        }
        return viaB;
    }

    /**
     * 轮询类只读命令（例如灵动岛全屏检测的 dumpsys）。[mika-route D] 守护 IPC 锁已随守护删除：
     * 不再排队，永远经 {@link #viaBackend} 一次判定（白名单内跑，白名单外直接拒绝）。
     * {@link ShellResponse#busy()} 语义随 IPC 锁一起死（保留工厂方法供旧调用方编译，永不返回）。
     */
    public ShellResponse executePoll(String command) {
        if (command == null || command.trim().length() == 0) {
            return new ShellResponse(0, "", false, false);
        }
        return viaBackend(command, POLL_TIMEOUT_MS);
    }

}
