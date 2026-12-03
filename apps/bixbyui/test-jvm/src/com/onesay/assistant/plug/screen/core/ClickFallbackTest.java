package com.onesay.assistant.plug.screen.core;

import static org.junit.Assert.*;

import com.onesay.assistant.plug.screen.core.ClickFallback.Cand;

import java.util.ArrayList;
import java.util.List;

import org.junit.Test;

/** ★ exec-chain P9/B3：坐标点按反查（面积/高度上限、滚动容器与 WebView 排除、面积最小中心最近）+ 对外动作判定。 */
public class ClickFallbackTest {

    static List<Cand> cands(Cand... cs) {
        List<Cand> l = new ArrayList<Cand>();
        for (Cand c : cs) l.add(c);
        return l;
    }

    static Cand at(int l, int t, int r, int b) {
        return new Cand(l, t, r, b);
    }

    @Test public void picksSmallestAreaNearestCentre() {
        // 屏 1080x2220：大容器 1000x2000（面积超 35%）不要；两个小候选取面积更小的
        Cand big = at(0, 0, 1000, 2000);
        Cand small = at(100, 100, 200, 200);
        Cand smaller = at(120, 120, 170, 170);
        assertEquals(2, ClickFallback.pick(cands(big, small, smaller), 150, 150, 1080, 2220));
        // 面积一样取中心更近的
        Cand a = at(100, 100, 200, 200);
        Cand b = at(130, 130, 230, 230);
        assertEquals(0, ClickFallback.pick(cands(a, b), 150, 150, 1080, 2220));
    }

    @Test public void excludesScrollContainerWebViewAndOversize() {
        Cand scroll = at(100, 100, 200, 200);
        scroll.scrollable = true;
        Cand web = at(100, 100, 200, 200);
        web.webView = true;
        Cand tall = at(100, 100, 200, 1300);   // 高 1200 > 50% 屏高（1110）
        Cand ok = at(100, 100, 200, 200);
        assertEquals(3, ClickFallback.pick(cands(scroll, web, tall, ok), 150, 150, 1080, 2220));
        assertEquals(-1, ClickFallback.pick(cands(scroll, web, tall), 150, 150, 1080, 2220));
        assertEquals(-1, ClickFallback.pick(cands(ok), 500, 500, 1080, 2220));   // 点不在候选里
    }

    @Test public void mayBeOutwardChineseSubstring() {
        assertTrue(ClickFallback.mayBeOutward("发送", null));
        assertTrue(ClickFallback.mayBeOutward("确认删除", null));
        assertTrue(ClickFallback.mayBeOutward("發送訊息", null));
        assertTrue(ClickFallback.mayBeOutward("關注", null));
        assertTrue(ClickFallback.mayBeOutward(null, "btn_confirm"));
        assertFalse(ClickFallback.mayBeOutward("返回", null));
        assertFalse(ClickFallback.mayBeOutward("设置", null));
        assertFalse(ClickFallback.mayBeOutward(null, null));
    }

    @Test public void mayBeOutwardEnglishWholeString() {
        assertTrue(ClickFallback.mayBeOutward("Send", null));
        assertTrue(ClickFallback.mayBeOutward("delete", null));
        assertTrue(ClickFallback.mayBeOutward("Like", null));
        assertTrue(ClickFallback.mayBeOutward(null, "com.app:id/btn_send"));
        assertFalse(ClickFallback.mayBeOutward("Sender", null));   // 整串比：Sender 不是 send
        assertFalse(ClickFallback.mayBeOutward("Settings", null));
        assertFalse(ClickFallback.mayBeOutward(null, "com.app:id/btn_sender"));
    }
}
