/*
 * Portions derived from Mika (https://github.com/wangzan101/mika), Copyright 2026 wangzan101,
 * licensed under the Apache License, Version 2.0 (see assets/LICENSE-APACHE-2.0.txt and NOTICE).
 * Modified by OneSay: translated from Kotlin (app/cap/phone/a11y/ClickFallback.kt) to Java 7; pure functions,
 * no Android classes — JVM testable. Upstream: ebb0e44.
 */
package com.onesay.assistant.plug.screen.core;

import java.util.List;

/**
 * ★ exec-chain P9/B3：坐标点按的反查（Mika ClickFallback.pickTarget 的口径）。
 *
 * <p>候选须包含 (x,y)、不是滚动容器、不是 WebView、面积 ≤35% 屏、高 ≤50% 屏高；取面积最小、中心最近的。
 * 对外 / 不可逆动作（发送/提交/付款/删除/确认、开关类关注/收藏/点赞/静音/接听…）由 {@link #mayBeOutward} 另外拦，
 * 只拦「第二条通道」（手势再点一次）——第一通道的节点点按不拦，不然坐标点的发送按钮本身就点不了了。
 */
public final class ClickFallback {
    private ClickFallback() {}

    /** 面积上限（占屏）、高度上限（占屏高）。 */
    public static final double MAX_AREA_SHARE = 0.35, MAX_HEIGHT_SHARE = 0.50;

    /** 候选节点（纯数据）：bounds、名字、资源 id、是不是滚动容器 / WebView。 */
    public static final class Cand {
        public int l, t, r, b;
        public String name = "";
        public String rid = "";
        public boolean scrollable, webView;

        public Cand(int l, int t, int r, int b) {
            this.l = l;
            this.t = t;
            this.r = r;
            this.b = b;
        }

        public long area() {
            return (long) Math.max(0, r - l) * Math.max(0, b - t);
        }

        public int cx() {
            return (l + r) / 2;
        }

        public int cy() {
            return (t + b) / 2;
        }
    }

    /**
     * 从候选里挑一个点按目标。返回下标，没有返回 -1。
     * 含 (x,y)、非滚动容器、非 WebView、面积 ≤35% 屏、高 ≤50% 屏高；面积最小、中心最近。
     * screenW/screenH ≤ 0 时不做占比上限（只比面积）。
     */
    public static int pick(List<Cand> cands, int x, int y, int screenW, int screenH) {
        if (cands == null) return -1;
        long maxArea = screenW > 0 && screenH > 0 ? (long) (MAX_AREA_SHARE * screenW * screenH) : Long.MAX_VALUE;
        int maxH = screenH > 0 ? (int) (MAX_HEIGHT_SHARE * screenH) : Integer.MAX_VALUE;
        int best = -1;
        long bestArea = Long.MAX_VALUE;
        long bestDist2 = Long.MAX_VALUE;
        for (int i = 0; i < cands.size(); i++) {
            Cand c = cands.get(i);
            if (c == null || c.scrollable || c.webView) continue;
            if (x < c.l || x > c.r || y < c.t || y > c.b) continue;
            if (c.b - c.t > maxH) continue;
            long a = c.area();
            if (a > maxArea) continue;
            long dx = (long) c.cx() - x, dy = (long) c.cy() - y;
            long d2 = dx * dx + dy * dy;
            if (a < bestArea || (a == bestArea && d2 < bestDist2)) {
                best = i;
                bestArea = a;
                bestDist2 = d2;
            }
        }
        return best;
    }

    /** 中文按包含比（简繁都列出来）：对外动作 + 开关类。 */
    static final String[] CN_OUTWARD = {
            "发送", "發送", "提交", "付款", "支付", "删除", "刪除", "确认", "確認",
            "关注", "關注", "收藏", "点赞", "點讚", "静音", "靜音", "接听", "接聽",
            "购买", "購買", "下单", "下單", "转账", "轉賬", "拨打", "撥打",
    };

    /** 英文按整串比（小写）：对外动作 + 开关类。 */
    static final String[] EN_OUTWARD = {
            "send", "submit", "pay", "payment", "delete", "confirm",
            "follow", "favorite", "favourite", "like", "mute", "answer", "call",
    };

    /**
     * 这个名字 / 资源 id 是不是对外 / 不可逆动作。
     * 中文按包含比，英文按整串比（名字整个是这个词）；资源 id 按词元比（btn_send 里的 send 算）。
     */
    public static boolean mayBeOutward(String name, String rid) {
        if (name != null) {
            for (String w : CN_OUTWARD) if (name.contains(w)) return true;
            String n = name.trim().toLowerCase(java.util.Locale.ROOT);
            for (String w : EN_OUTWARD) if (n.equals(w)) return true;
        }
        if (rid != null) {
            for (String w : CN_OUTWARD) if (rid.contains(w)) return true;
            String[] toks = rid.toLowerCase(java.util.Locale.ROOT).split("[^a-z]+");
            for (String tok : toks) for (String w : EN_OUTWARD) if (tok.equals(w)) return true;
        }
        return false;
    }
}
