package com.onesay.assistant.v2.executor;

import com.onesay.assistant.v2.capability.Capability;
import com.onesay.assistant.v2.capability.SideEffect;

import org.json.JSONObject;
import org.junit.After;
import org.junit.Test;

import static org.junit.Assert.*;

/**
 * ★ P1-3：红卡 / 删除类能力洗不掉「始终允许」—— 写入拒收、门禁不放行（即使清单里残留旧条目）。
 * 旧版黄卡时期点过的、或文件被篡改塞进来的 DELETE 签名（如 app.uninstall），不能再把红卡降成 ALLOW。
 */
public class ConsentPolicyRedWashTest {

    @After public void clean() {
        for (String s : ConsentPolicy.alwaysAllowedList()) ConsentPolicy.revoke(s);
    }

    static Capability deleteCap(String sign, String cmd) {
        return new Capability.Builder(sign, "red-wash").domain(sign.split("\\.")[0])
                .risk(2, true).sideEffect(SideEffect.DESTRUCTIVE).cmd(cmd).build();
    }

    static Capability yellowCap(String sign) {
        return new Capability.Builder(sign, "yellow").domain(sign.split("\\.")[0])
                .risk(2, true).sideEffect(SideEffect.PERSISTENT_WRITE).cmd("echo ok").build();
    }

    @Test public void redTierSignJudgement() {
        assertTrue(ConsentPolicy.isRedTierSign("app.uninstall"));
        assertTrue(ConsentPolicy.isRedTierSign("file.delete"));
        assertTrue(ConsentPolicy.isRedTierSign("cache.clear"));
        assertTrue(ConsentPolicy.isRedTierSign("sys.wipe"));
        assertFalse(ConsentPolicy.isRedTierSign("note.create"));
        assertFalse(ConsentPolicy.isRedTierSign("sys.reboot"));
        assertFalse(ConsentPolicy.isRedTierSign(null));
        assertFalse(ConsentPolicy.isRedTierSign(""));
    }

    @Test public void allowAlwaysRefusesRedDelete() {
        Capability del = deleteCap("app.uninstall", "pm uninstall {pkg}");
        assertFalse("删除类不接受「始终允许」", ConsentPolicy.acceptsAlwaysAllow(del));
        assertEquals(ConsentPolicy.TIER_RED, ConsentPolicy.tierOf(del, false));
        ConsentPolicy.allowAlways(del);
        assertFalse(ConsentPolicy.isAlwaysAllowed("app.uninstall"));
        ConsentPolicy.allowAlways("app.uninstall");
        assertFalse(ConsentPolicy.isAlwaysAllowed("app.uninstall"));
        ConsentPolicy.allowAlways("file.delete");
        assertFalse(ConsentPolicy.isAlwaysAllowed("file.delete"));
        // 对照：黄卡能力照旧能写
        assertTrue(ConsentPolicy.acceptsAlwaysAllow(yellowCap("note.create")));
        ConsentPolicy.allowAlways(yellowCap("note.create"));
        assertTrue(ConsentPolicy.isAlwaysAllowed("note.create"));
    }

    @Test public void gateRefusesRedDeleteEvenWhenListed() throws Exception {
        // 旧版黄卡时期 / 篡改文件里残留的条目：直接种进内存清单，门禁仍不放行
        java.lang.reflect.Field f = ConsentPolicy.class.getDeclaredField("sAlwaysAllow");
        f.setAccessible(true);
        @SuppressWarnings("unchecked")
        java.util.Set<String> set = (java.util.Set<String>) f.get(null);
        Capability del = deleteCap("app.uninstall", "pm uninstall {pkg}");
        try {
            set.add("app.uninstall");
            assertTrue(ConsentPolicy.isAlwaysAllowed("app.uninstall"));
            ConsentPolicy.Outcome o = ConsentPolicy.gate(del, new JSONObject("{}"), false);
            assertNotEquals("红卡删除即使在清单里也不放行", ToolGate.Decision.ALLOW, o.decision);
            assertFalse(o.viaAlwaysAllow);
        } finally {
            set.remove("app.uninstall");
        }
    }
}
