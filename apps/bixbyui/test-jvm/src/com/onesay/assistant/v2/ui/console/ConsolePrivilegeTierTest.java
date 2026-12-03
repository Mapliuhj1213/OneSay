package com.onesay.assistant.v2.ui.console;

import org.junit.Test;

import static org.junit.Assert.*;

/** priv-llm：[mika-route F] 开源版没有特权通道只是提示；「Shizuku 特权」可用时是正常的中间档（root 档已删）。 */
public class ConsolePrivilegeTierTest {

    static ConsoleStatus.Snapshot healthy() {
        ConsoleStatus.Snapshot s = new ConsoleStatus.Snapshot();
        s.wakeRunning = true;
        s.micReady = true;
        s.llmConfigured = true;
        s.asrConfigured = true;
        s.micPermission = true;
        s.overlayOk = true;
        s.batteryWhitelisted = true;
        s.done = true;
        return s;
    }

    @Test public void ossRootIsOptional() {
        assertTrue(ConsoleStatus.ROOT_OPTIONAL);
    }

    @Test public void noRootNoShizukuIsOnlyAHint() {
        ConsoleStatus.Snapshot s = healthy();
        // [mika-route F] rootOk 字段已删：没开 Shizuku 插件（shizukuOk null）= 按原则写「未知」，不进提醒条
        ConsoleStatus.Pill p = ConsoleStatus.root(s);
        assertEquals("Shizuku 未知", p.label);
        assertEquals(ConsoleStatus.Level.UNKNOWN, p.level);
        assertTrue("不出 Root 提醒条", ConsoleStatus.allProblems(s).isEmpty());
        ConsoleStatus.Hero h = ConsoleStatus.hero(s);
        // ★ design-1118：执行通道是「权限配置」的必须项；开源版没 root 也没 Shizuku = 黄色「待配置」（不变红、不进「需要处理」）
        assertEquals(ConsoleStatus.Level.WARN, h.level);
        assertEquals("运行中", h.word);
        assertEquals("有权限待确认", h.headline);
        assertTrue(ConsoleStatus.privilegeText(s).contains("可选"));
    }

    @Test public void shizukuReadyIsMiddleTierOk() {
        ConsoleStatus.Snapshot s = healthy();
        s.shizukuOk = true;
        ConsoleStatus.Pill p = ConsoleStatus.root(s);
        assertEquals("Shizuku", p.label);
        assertEquals(ConsoleStatus.Level.OK, p.level);
        assertEquals(ConsoleStatus.Level.OK, ConsoleStatus.hero(s).level);
        assertTrue(ConsoleStatus.privilegeText(s).contains("Shizuku"));
        assertEquals("Shizuku", ConsoleStatus.root(s).label);
        assertEquals(ConsoleStatus.Level.OK, ConsoleStatus.hero(s).level);
    }

    @Test public void shizukuOnButNotReadyWarnsNotCritical() {
        ConsoleStatus.Snapshot s = healthy();
        s.shizukuOk = false;
        ConsoleStatus.Pill p = ConsoleStatus.root(s);
        assertEquals("Shizuku 未就绪", p.label);
        assertEquals(ConsoleStatus.Level.WARN, p.level);
        assertNotEquals("需要处理", ConsoleStatus.hero(s).word);
    }

    @Test public void rootWinsWhenPresent() {
        // [mika-route F] root 档已删：rootOk 字段不存在了；Shizuku 就是特权档（改名前的 rootWinsWhenPresent）
        ConsoleStatus.Snapshot s = healthy();
        s.shizukuOk = true;
        assertEquals("Shizuku", ConsoleStatus.root(s).label);
        assertEquals(ConsoleStatus.Level.OK, ConsoleStatus.root(s).level);
    }

    @Test public void pendingAndUnknownUnchanged() {
        ConsoleStatus.Snapshot s = new ConsoleStatus.Snapshot();
        assertEquals(ConsoleStatus.Level.UNKNOWN, ConsoleStatus.root(s).level);
        s.done = true;
        assertEquals("Shizuku 未知", ConsoleStatus.root(s).label); // [mika-route F] 测不到 = 未知
    }
}
