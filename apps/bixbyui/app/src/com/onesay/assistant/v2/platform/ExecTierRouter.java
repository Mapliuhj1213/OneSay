package com.onesay.assistant.v2.platform;

import com.onesay.plugin.api.exec.ExecBackend;
import com.onesay.plugin.exec.shizuku.ShizukuExecBackend;
import com.onesay.plugin.exec.shizuku.ShizukuWhitelist;

/**
 * 执行档位（纯 Java，JVM 可测）：普通 → Shizuku 特权（中间档）→ 拒绝。
 *
 * <p>[mika-route D] root 档（DAEMON：su 直连 / root 执行守护）已删除。Mika 路线只剩两档：
 * <ol>
 *   <li>「Shizuku 特权」打开且 Shizuku 在跑、已授权 → 白名单里的命令交给 Shizuku；白名单外的<b>直接拒绝</b>
 *       （不悄悄退回任何通道）；</li>
 *   <li>都不是 → DENY（没有后端时拒绝执行，而不是报离线等守护）。</li>
 * </ol>
 */
public final class ExecTierRouter {
    private ExecTierRouter() {}

    public enum Kind { BACKEND, DENY }

    public static final class Route {
        public final Kind kind;
        public final ExecBackend backend;
        public final String denyReason;

        Route(Kind kind, ExecBackend backend, String denyReason) {
            this.kind = kind;
            this.backend = backend;
            this.denyReason = denyReason;
        }

        @Override public String toString() {
            return kind + (backend != null ? ":" + backend.id() : "") + (denyReason != null ? ":" + denyReason : "");
        }
    }

    /**
     * @param selectedReady   用户选中、且此刻可用的后端（{@code ExecBackends.ready()}），可空
     * @param shizuku         Shizuku 插件后端，可空
     * @param shizukuEnabled  「Shizuku 特权」开关
     */
    public static Route route(String command, ExecBackend selectedReady, ShizukuExecBackend shizuku, boolean shizukuEnabled) {
        if (selectedReady != null && !ShizukuExecBackend.ID.equals(selectedReady.id())) {
            return new Route(Kind.BACKEND, selectedReady, null);
        }
        boolean on = shizukuEnabled || (selectedReady != null && ShizukuExecBackend.ID.equals(selectedReady.id()));
        if (on && shizuku != null && shizuku.available() == ExecBackend.Tri.YES) {
            ShizukuWhitelist.Verdict v = shizuku.check(command);
            if (v != null && v.allowed) return new Route(Kind.BACKEND, shizuku, null);
            return new Route(Kind.DENY, null, "SHIZUKU_" + (v == null ? "NO_WHITELIST" : v.reason));
        }
        return new Route(Kind.DENY, null, "NO_BACKEND");
    }

    /** ★ a11y-1118：与 {@link #route} 同一套判定 —— 没有可用的后端、Shizuku 开着且可用 → true。 */
    public static boolean isShizukuTier(ExecBackend selectedReady, ShizukuExecBackend shizuku, boolean shizukuEnabled) {
        if (selectedReady != null && !ShizukuExecBackend.ID.equals(selectedReady.id())) return false;
        boolean on = shizukuEnabled || (selectedReady != null && ShizukuExecBackend.ID.equals(selectedReady.id()));
        return on && shizuku != null && shizuku.available() == ExecBackend.Tri.YES;
    }
}
