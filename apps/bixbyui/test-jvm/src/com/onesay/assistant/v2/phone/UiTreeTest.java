package com.onesay.assistant.v2.phone;

import static org.junit.Assert.*;

import com.onesay.assistant.v2.fastscreen.FsTree;

import org.junit.Test;

/** ★ fast-screen-v2：精简控件树（编号稳定、名字合并、质量、差异、签名）。 */
public class UiTreeTest {

    static FakeScreens.B settings() {
        return FakeScreens.screen("com.android.settings", "com.android.settings.Settings")
                .row("连接", "WLAN、蓝牙、流量使用")
                .row("密码与安全", "锁屏、指纹")
                .toggle("飞行模式", false)
                .edit("搜索设置", "search_src_text")
                .text("纯说明文字");
    }

    @Test public void keepsNamedAndInteractiveNodesAndMergesRowLabels() {
        UiTree u = settings().ui(new UiTree.Ids());
        assertEquals("com.android.settings", u.pkg);
        // 根 FrameLayout 没字不可点 → 不留；两行条目各一个元素（子 TextView 已并进名字，不重复列）
        assertEquals(5, u.els.size());
        assertEquals("连接 · WLAN、蓝牙、流量使用", u.els.get(0).label);
        assertTrue(u.els.get(0).click);
        assertEquals("密码与安全 · 锁屏、指纹", u.els.get(1).label);
        assertTrue(u.els.get(2).check);
        assertTrue(u.els.get(3).edit);
        assertEquals("search_src_text", u.els.get(3).rid);
        assertEquals("纯说明文字", u.els.get(4).label);
    }

    @Test public void idsStableAcrossScreensWithinTask() {
        UiTree.Ids ids = new UiTree.Ids();
        UiTree a = settings().ui(ids);
        int wifiId = a.findText("连接").id;
        // 新屏：前面多了一个元素，原有元素编号不变
        UiTree b = FakeScreens.screen("com.android.settings", "x").button("新横幅")
                .row("连接", "WLAN、蓝牙、流量使用").row("密码与安全", "锁屏、指纹").ui(ids);
        assertEquals(wifiId, b.findText("连接").id);
        assertNotEquals(wifiId, b.findText("新横幅").id);
    }

    @Test public void duplicateLabelsGetDistinctIds() {
        UiTree u = FakeScreens.screen("p.k", "a").button("确定").button("确定").ui(new UiTree.Ids());
        assertEquals(2, u.els.size());
        assertNotEquals(u.els.get(0).id, u.els.get(1).id);
    }

    @Test public void renderShowsKindStateCoordsAndTruncates() {
        UiTree u = settings().ui(new UiTree.Ids());
        String r = u.render(3);
        assertTrue(r, r.startsWith("前台：com.android.settings / Settings"));
        assertTrue(r, r.contains("开关「飞行模式」 已关"));
        assertTrue(r, r.contains("@540,"));
        assertTrue(r, r.contains("还有 2 个元素"));
        String line = UiTree.line(u.els.get(3));
        assertTrue(line, line.contains("输入框") && line.contains("#search_src_text"));
    }

    @Test public void offscreenAndZeroSizeNodesDropped() {
        FakeScreens.B b = FakeScreens.screen("p.k", "a").button("看得见");
        FsTree.Node off = new FsTree.Node();
        off.parent = 0;
        off.text = "屏外";
        off.l = 0;
        off.t = 3000;
        off.r = 100;
        off.b = 3100;
        off.flags = FakeScreens.C;
        b.t.nodes.add(off);
        FsTree.Node zero = new FsTree.Node();
        zero.parent = 0;
        zero.text = "零大小";
        zero.flags = FakeScreens.C;
        b.t.nodes.add(zero);
        UiTree u = b.ui(null);
        assertEquals(1, u.els.size());
        assertFalse(u.hasText("屏外"));
    }

    @Test public void qualityFlagsUnnamedControlsAndBlindCanvas() {
        assertEquals(UiTree.Q_UNUSABLE, new UiTree().quality());
        assertEquals(UiTree.Q_OK, settings().ui(null).quality());
        FakeScreens.B unnamed = FakeScreens.screen("p.k", "a").text("标题");
        for (int i = 0; i < 5; i++) unnamed.node("android.widget.ImageView", "", "", FakeScreens.C);
        assertEquals(UiTree.Q_PARTIAL, unnamed.ui(null).quality());
        // 大块无字区域（地图）
        FakeScreens.B map = FakeScreens.screen("com.baidu.BaiduMap", "a").button("搜索");
        FsTree.Node canvas = new FsTree.Node();
        canvas.parent = 0;
        canvas.cls = "android.view.SurfaceView";
        canvas.l = 0;
        canvas.t = 300;
        canvas.r = 1080;
        canvas.b = 2000;
        canvas.flags = FsTree.F_ENABLED;
        map.t.nodes.add(canvas);
        UiTree m = map.ui(null);
        assertTrue(m.blindArea > 0.35f);
        assertEquals(UiTree.Q_PARTIAL, m.quality());
        assertTrue(m.render(10).contains("控件树不全"));
    }

    @Test public void diffReportsAppChangeImeAndAddedGone() {
        UiTree.Ids ids = new UiTree.Ids();
        UiTree a = FakeScreens.screen("p.a", "x.Main").button("首页").button("搜索").ui(ids);
        UiTree b = FakeScreens.screen("p.a", "x.Search").button("首页").button("结果一").ui(ids);
        String d = UiTree.diff(a, b, 5);
        assertTrue(d, d.contains("换到页面 Search"));
        assertTrue(d, d.contains("新出现：结果一"));
        assertTrue(d, d.contains("消失：搜索"));
        assertEquals("界面没有变化", UiTree.diff(a, a, 5));
        UiTree c = FakeScreens.screen("p.b", "y").button("x").ui(ids);
        assertTrue(UiTree.diff(a, c, 5).contains("前台从 p.a 变成 p.b"));
        assertEquals("（动作后读不到界面）", UiTree.diff(a, null, 5));
    }

    @Test public void hasNewTextIgnoresLabelsAlreadyPresent() {
        UiTree.Ids ids = new UiTree.Ids();
        UiTree home = FakeScreens.screen("p", "a").row("连接", "Wi-Fi， 蓝牙").ui(ids);
        UiTree conn = FakeScreens.screen("p", "b").toggle("蓝牙", false).row("连接", "Wi-Fi， 蓝牙").ui(ids);
        assertFalse(home.hasNewText("蓝牙", home));
        assertTrue(conn.hasNewText("蓝牙", home));
        assertTrue(conn.hasNewText("蓝牙", null));
    }

    @Test public void signatureTracksToggleAndEditText() {
        UiTree.Ids ids = new UiTree.Ids();
        String off = FakeScreens.screen("p", "a").toggle("WLAN", false).ui(ids).signature();
        String on = FakeScreens.screen("p", "a").toggle("WLAN", true).ui(ids).signature();
        assertNotEquals(off, on);
        assertEquals(off, FakeScreens.screen("p", "a").toggle("WLAN", false).ui(ids).signature());
    }

    @Test public void fromJsonRoundTripKeepsFlags() throws Exception {
        FsTree t = settings().t;
        t.ime = true;
        FsTree back = FsTree.fromJson(t.toJson());
        UiTree u = UiTree.from(back, null, 1080, 2220);
        assertTrue(u.ime);
        assertTrue(u.render(50).contains("输入法已弹出"));
        assertEquals(5, u.els.size());
    }

    // ------------------------------------------------------------------ ★ exec-chain P1：期望检查

    /** 三星计算器一屏：显示字段 + 实时结果 + 数字键（按键标签本身就是 2/5/0）。 */
    static UiTree calc(String display, String result) {
        FakeScreens.B b = FakeScreens.screen("com.sec.android.app.popupcalculator", "Calculator");
        FsTree.Node d = new FsTree.Node();
        d.parent = 0;
        d.cls = "android.widget.EditText";
        d.text = display;
        d.desc = "计算器输入字段";
        d.rid = "com.sec.android.app.popupcalculator:id/txtCalc";
        d.l = 0; d.t = 0; d.r = 1080; d.b = 571;
        d.flags = FakeScreens.C | FsTree.F_EDIT | FsTree.F_FOCUSABLE;
        b.t.nodes.add(d);
        FsTree.Node r = new FsTree.Node();
        r.parent = 0;
        r.cls = "android.widget.TextView";
        r.text = result;
        r.rid = "com.sec.android.app.popupcalculator:id/txtCalc_RealTimeResult";
        r.l = 0; r.t = 571; r.r = 1080; r.b = 762;
        r.flags = FsTree.F_ENABLED | FsTree.F_VISIBLE;
        b.t.nodes.add(r);
        String[][] keys = {{"2", "bt_02"}, {"5", "bt_05"}, {"0", "bt_00"}, {"+", "bt_add"}, {"=", "bt_equal"}};
        for (String[] k : keys) b.button(k[0], "com.sec.android.app.popupcalculator:id/" + k[1]);
        return b.ui(new UiTree.Ids());
    }

    @Test public void expectDigitSeenWhenDisplayChanges() {
        // T2：按 2 之前显示空，按完显示 "2"——期望 "2" 必须判出（以前撞按键标签恒 false）
        UiTree before = calc("", "");
        UiTree after2 = calc("2", "");
        assertTrue(after2.hasNewText("2", before));
        assertTrue(after2.hasText("2"));
        // 按 +、3：显示 2+、2+3 同样判出
        assertTrue(calc("2+", "").hasNewText("2+", after2));
        assertTrue(calc("2+3", "5").hasNewText("2+3", calc("2+", "")));
        // 按 =：显示 5（实时结果本来就是 5，但显示字段是新变出来的）
        assertTrue(calc("5", "").hasNewText("5", calc("2+3", "5")));
    }

    @Test public void expectZeroAfterClearStillFails() {
        // 按 C 后显示空：期望 "0" 判不出是对的（没有元素新含 "0"）；批处理不断（P4）才是出路
        UiTree before = calc("2", "");
        UiTree afterC = calc("", "");
        assertFalse(afterC.hasNewText("0", before));
        assertFalse(afterC.hasText("0") && afterC.hasNewText("0", before));
    }

    @Test public void expectMatchesNodeTextAndDescNotOnlyLabel() {
        UiTree u = calc("", "");
        // 显示字段的标签是提示语，内容描述里有字：期望按描述也能判出
        assertTrue(u.hasText("计算器输入字段"));
        // 空白不敏感：模型写 "1 +"，标签是 "1+"
        assertTrue(calc("1+", "").hasText("1 +"));
        assertTrue(calc("1+", "").hasNewText("1 +", calc("1", "")));
    }

    @Test public void settingsTileSplitsTitleAndSummary() {
        // T4：第一行 tile 标题「电池」、摘要「Wi-Fi， 蓝牙， 流量监控， 飞行模式」
        UiTree u = FakeScreens.screen("com.android.settings", "Settings")
                .row("电池", "Wi-Fi， 蓝牙， 流量监控， 飞行模式").ui(new UiTree.Ids());
        assertEquals(1, u.els.size());
        UiTree.El tile = u.els.get(0);
        assertEquals("电池", tile.title);
        assertEquals("Wi-Fi， 蓝牙， 流量监控， 飞行模式", tile.summary);
        assertEquals("电池（摘要：Wi-Fi， 蓝牙， 流量监控， 飞行模式）", UiTree.displayLabel(tile));
        assertTrue("渲染要标明哪段是摘要", u.render(5).contains("（摘要：Wi-Fi"));
        assertTrue("标题匹配", u.hasTitleText("电池"));
        assertFalse("摘要里提到 Wi-Fi 不算标题匹配", u.hasTitleText("Wi-Fi"));
        assertTrue("弱匹配仍找得到摘要词", u.hasText("Wi-Fi"));
    }
}
