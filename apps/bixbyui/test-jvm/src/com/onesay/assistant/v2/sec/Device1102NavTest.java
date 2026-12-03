package com.onesay.assistant.v2.sec;

import static org.junit.Assert.*;

import com.onesay.assistant.v2.capability.Capability;
import com.onesay.assistant.v2.executor.ShellCommand;
import com.onesay.assistant.v2.executor.ShellExecutor;
import com.onesay.assistant.v2.executor.backend.ShellBackend;
import com.onesay.assistant.v2.executor.backend.ShellPrograms;

import org.junit.Assume;
import org.junit.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * ★ device-1102 问题 1 / 5：导航被拒 + 导航前置自动开定位。
 * <ul>
 *   <li>根因复现：s2.nav.app 旧模板（if … | grep -q Error; then …; fi; true）含 shell 元字符，被执行层拒绝；</li>
 *   <li>新程序：定位关 → 自动开（location_mode=3，写不进退 providers 模板）→ geo -p 包名 → geo → 高德网页，逐级回退；</li>
 *   <li>新程序发出的每一条命令在 Shizuku 白名单判定下都 ALLOW；broadcast -p / 非法包名仍 DENY；</li>
 *   <li>拒绝话术：说清哪类动作、为什么、怎么开。</li>
 * </ul>
 * [mika-route D] Fake 从已删的 SecIntExecProtocolTest 内联到这里；守护 v4 实证测试已删（守护不存在）。
 */
public class Device1102NavTest {

    static final String OLD_NAV_APP = "if am start -a android.intent.action.VIEW -d 'geo:0,0?q={address}' -p {pkg} 2>&1 | grep -q Error; then "
            + "am start -a android.intent.action.VIEW -d 'geo:0,0?q={address}' >/dev/null 2>&1; fi; true";

    static Map<String, String> slots() {
        Map<String, String> m = new HashMap<String, String>();
        m.put("address", "北京南站");
        m.put("pkg", "com.autonavi.minimap");
        return m;
    }

    /** [mika-route D] 从已删 SecIntExecProtocolTest 内联的假执行器：按命令给预设回答，记下发过的命令。 */
    static final class Fake implements com.onesay.assistant.v2.executor.ShellRunner {
        final List<String> cmds = new ArrayList<String>();
        final java.util.Map<String, ShellExecutor.ShellResponse> ans = new java.util.HashMap<String, ShellExecutor.ShellResponse>();

        Fake on(String c, int rc, String out) {
            ans.put(c, new ShellExecutor.ShellResponse(rc, out, false, false));
            return this;
        }

        Fake deny(String c) {
            ans.put(c, ShellExecutor.ShellResponse.denied("PROG_NOT_WHITELISTED(x)"));
            return this;
        }

        @Override public ShellExecutor.ShellResponse execute(String c) {
            cmds.add(c);
            ShellExecutor.ShellResponse r = ans.get(c);
            return r != null ? r : new ShellExecutor.ShellResponse(0, "", false, false);
        }
    }

    static String geoPkg() { return ShellCommand.fill(ShellPrograms.NAV_GEO_PKG, slots()); }
    static String geo() { return ShellCommand.fill(ShellPrograms.NAV_GEO, slots()); }
    static String web() { return ShellCommand.fill(ShellPrograms.NAV_WEB, slots()); }

    @Test public void locationOffIsTurnedOnThenNavigatesWithPackage() {
        Fake f = new Fake()
                .on(ShellPrograms.LOC_MODE_GET, 0, "0\n")
                .on(geoPkg(), 0, "Starting: Intent { act=android.intent.action.VIEW }");
        ShellExecutor.ShellResponse r = ShellPrograms.forSign("s2.nav.app").run(f, slots());
        assertEquals(java.util.Arrays.asList(ShellPrograms.LOC_MODE_GET, ShellPrograms.LOC_MODE_ON, geoPkg()), f.cmds);
        assertEquals(0, r.rc);
        assertFalse(r.isDenied);
        assertTrue("回执带「定位是顺手打开的」标记: " + r.output, r.output.contains(ShellPrograms.LOC_AUTO_ON_MARK));
    }

    @Test public void locationAlreadyOnIsLeftAlone() {
        Fake f = new Fake().on(ShellPrograms.LOC_MODE_GET, 0, "3");
        ShellPrograms.forSign("s2.nav.app").run(f, slots());
        assertFalse(f.cmds.contains(ShellPrograms.LOC_MODE_ON));
        assertEquals(geoPkg(), f.cmds.get(1));
    }

    @Test public void locationModeWriteRefusedFallsBackToProvidersTemplateAndStillNavigates() {
        Fake f = new Fake()
                .on(ShellPrograms.LOC_MODE_GET, 0, "0").deny(ShellPrograms.LOC_MODE_ON).deny(ShellPrograms.LOC_PROVIDERS_ON);
        ShellExecutor.ShellResponse r = ShellPrograms.forSign("screen.nav.to").run(f, slots());
        assertTrue(f.cmds.contains(ShellPrograms.LOC_PROVIDERS_ON));
        assertTrue("开定位失败不阻断导航", f.cmds.contains(geo()));
        assertFalse(r.isDenied);
        assertFalse(r.output.contains(ShellPrograms.LOC_AUTO_ON_MARK));
    }

    @Test public void oldDaemonRefusingDashPFallsBackToPlainGeo() {
        Fake f = new Fake().deny(geoPkg());
        ShellExecutor.ShellResponse r = ShellPrograms.forSign("s2.nav.app").run(f, slots());
        assertEquals(geo(), f.cmds.get(2));
        assertFalse(r.isDenied);
        assertEquals(0, r.rc);
    }

    @Test public void everyStepDeniedSurfacesDenyAndDownStops() {
        Fake f = new Fake().deny(geoPkg()).deny(geo()).deny(web());
        ShellExecutor.ShellResponse r = ShellPrograms.forSign("s2.nav.app").run(f, slots());
        assertTrue("全被拒 → 按拒绝上抛（ShellBackend 给说明）", r.isDenied);
        Fake d = new Fake();
        d.ans.put(ShellPrograms.LOC_MODE_GET, new ShellExecutor.ShellResponse(-1, "", false, true));
        assertTrue(ShellPrograms.forSign("s2.nav.app").run(d, slots()).isDown);
        assertEquals("后端离线不再往下试", 1, d.cmds.size());
    }

    @Test public void invalidPackageSkipsDashPStep() {
        Map<String, String> s = slots();
        s.put("pkg", "x; rm -rf /");
        Fake f = new Fake();
        ShellPrograms.forSign("s2.nav.app").run(f, s);
        for (String c : f.cmds) assertFalse(c, c.contains(" -p "));
    }

    // [mika-route D] 守护 v4 判定模式实证测试已删：守护不存在，白名单判定由 ShizukuWhitelistTest 覆盖
}
