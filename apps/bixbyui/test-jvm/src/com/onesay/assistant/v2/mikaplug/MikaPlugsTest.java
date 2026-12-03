package com.onesay.assistant.v2.mikaplug;

import com.onesay.assistant.plug.api.PlugRegistry;
import com.onesay.assistant.plug.api.PlugSpec;
import com.onesay.assistant.plug.appkb.core.KnowledgeIndex;
import com.onesay.assistant.v2.executor.ShellExecutor;
import com.onesay.assistant.v2.executor.ShellRunner;
import com.onesay.assistant.v2.phone.MikaExec;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Test;

import java.util.List;

import static org.junit.Assert.*;

/** ★ mika-plug：宿主侧注册表、知识包、run_command 白名单、主循环插件适配。 */
public class MikaPlugsTest {

    @After public void tearDown() {
        MikaPlugs.clearOverrides();
    }

    @Test public void registryCoversAllPlugsAndReleaseIsAllOff() {
        PlugRegistry rel = MikaPlugs.build(false), dbg = MikaPlugs.build(true);
        assertEquals("19 个 Mika 插件 + skill-pack 2 个", 21, rel.specs().size());   // [mika-route D] mika.rootcmd 已删
        assertTrue(rel.problems().isEmpty());
        for (PlugSpec s : rel.specs()) {
            assertFalse("release 全关：" + s.id, s.defaultOn);
            assertTrue("id 规则：mika.* 插件族或顶层单词（PLUGIN-SPEC）：" + s.id, s.id.startsWith("mika.") || s.id.startsWith("skillpack"));
            assertFalse("每个插件都写了来源 / 说明：" + s.id, s.summary.length() == 0);
        }
        for (String off : new String[]{MikaPlugs.A11Y, MikaPlugs.OUTCOME, MikaPlugs.SKILL})
            assertFalse("debug 也默认关：" + off, dbg.spec(off).defaultOn);
        assertTrue(dbg.spec(MikaPlugs.SCREEN).defaultOn);
        assertEquals("JVM 用 release 口径：执行层全关 = null", null, MikaPlugs.phoneExec(null));
    }

    @Test public void overridesAndDeps() {
        MikaPlugs.override(MikaPlugs.SCREEN, true);
        MikaPlugs.override(MikaPlugs.EFFECT, true);
        MikaPlugs.override(MikaPlugs.GUARD, true);
        MikaExec.Flags f = MikaPlugs.flags(MikaPlugs.REG);
        assertTrue(f.screen && f.effect && f.guard);
        assertFalse(f.actchain);
        MikaPlugs.override(MikaPlugs.EFFECT, false);
        assertFalse("依赖 effect 关 → guard 视同关", MikaPlugs.flags(MikaPlugs.REG).guard);
        assertNotNull(MikaPlugs.phoneExec(null));
        assertTrue(MikaPlugs.status().contains("mika.guard@1 关(依赖 mika.effect 关)"));
    }

    @Test public void knowledgePacksLoadAndInject() {
        AppKb.reset(null);
        KnowledgeIndex idx = AppKb.get(null).index();
        assertEquals("15 个 App 知识包", 15, idx.packs().size());
        for (String n : new String[]{"wechat", "alipay", "amap", "baidumap", "meituan", "taobao", "jd", "qqmail", "settings", "gallery", "browser", "sms", "phone", "calendar", "clock"})
            assertNotNull(n, idx.byName(n));
        KnowledgeIndex.Injected in = AppKb.get(null).inject("用高德导航去公司，然后微信告诉老婆", 3);
        assertTrue(in.names().contains("amap"));
        assertTrue(in.names().contains("wechat"));
        assertTrue(in.packs.size() <= 3);
        assertTrue(in.block.contains("androidamap://navi"));
        assertTrue(in.allowsDeepLink("{\"uri\":\"androidamap://navi?poiname=公司\"}"));
        assertFalse("没注入百度地图知识 → 百度深链不放行", in.allowsDeepLink("{\"uri\":\"baidumap://map/direction?destination=公司\"}"));
        assertTrue("与知识无关的深链照旧放行", in.allowsDeepLink("{\"uri\":\"https://example.com\"}"));
        assertTrue(AppKb.get(null).inject("今天天气怎么样", 3).packs.isEmpty());
        KnowledgeIndex.Injected many = AppKb.get(null).inject("微信 支付宝 淘宝 京东 美团", 3);
        assertEquals(3, many.packs.size());
    }

    @Test public void rootCmdGone() throws Exception {
        // [mika-route D] mika.rootcmd 整功能已删：注册表无此插件，AgentLoop 不再挂 run_command，策略文件已删
        assertNull(MikaPlugs.build(true).spec("mika.rootcmd"));
        assertNull(MikaPlugs.build(false).spec("mika.rootcmd"));
        String al = com.onesay.assistant.v2.kernel.KernelWiring.src("app/src/com/onesay/assistant/v2/router/AgentLoop.java");
        assertFalse(al.contains("RootCmd"));
        assertFalse(new java.io.File("app/src/com/onesay/assistant/plug/rootcmd/core/CommandPolicy.java").exists());
    }

    @Test public void loopPlugsOffIsNull() {
        assertNull(LoopPlugs.begin(null, "随便", false, null));
    }

    @Test public void loopPlugsGuardEvidenceInboxStop() throws Exception {
        MikaPlugs.override(MikaPlugs.LOOPGUARD, true);
        MikaPlugs.override(MikaPlugs.EVIDENCE, true);
        MikaPlugs.override(MikaPlugs.INBOX, true);
        MikaPlugs.override(MikaPlugs.STOPSUMMARY, true);
        LoopPlugs.Run r = LoopPlugs.begin(null, "看看电量", false, null);
        assertNotNull(r);
        assertTrue(LoopPlugs.steering());
        assertNotNull(LoopPlugs.steer("1", "顺便看下存储"));
        JSONArray msgs = new JSONArray();
        r.beforeModel(msgs);
        assertEquals(1, msgs.length());
        assertTrue(msgs.getJSONObject(0).getString("content").contains("顺便看下存储"));
        String obs = "{\"ok\":false,\"error\":\"x\"}";
        String out = obs;
        for (int i = 0; i < 4; i++) out = r.afterTool("battery.get", null, obs, false);
        assertTrue(out, out.contains("guard"));
        for (int i = 0; i < 4; i++) r.afterTool("battery.get", null, obs, false);
        assertNotNull("连续失败 8 次叫停", r.stopReason());
        LoopPlugs.steer("2", "再加一条");
        assertTrue("收尾前有插话不收", r.holdFinish(new JSONArray(), "电量 80%"));
        assertFalse(r.holdFinish(new JSONArray(), "电量 80%"));
        String said = r.end("看看电量", true, null);
        assertNotNull(said);
        assertTrue(said.contains("已经停下"));
        LoopPlugs.finished(r);
        assertFalse(LoopPlugs.steering());
        assertNull("没在跑就不接插话", LoopPlugs.steer("3", "x"));
    }

    @Test public void intentMapping() {
        assertEquals(com.onesay.assistant.v2.router.TriageDecider.Label.ASK,
                com.onesay.assistant.v2.router.UnifiedRouter.mapIntent(com.onesay.assistant.plug.intent.core.IntentGate.Intent.DISCUSS));
        assertEquals(com.onesay.assistant.v2.router.TriageDecider.Label.DO_READ,
                com.onesay.assistant.v2.router.UnifiedRouter.mapIntent(com.onesay.assistant.plug.intent.core.IntentGate.Intent.READ));
        assertEquals(com.onesay.assistant.v2.router.TriageDecider.Label.DO_ACT,
                com.onesay.assistant.v2.router.UnifiedRouter.mapIntent(com.onesay.assistant.plug.intent.core.IntentGate.Intent.ACT));
        assertNull(com.onesay.assistant.v2.router.UnifiedRouter.mapIntent(null));
    }

    @Test public void debugCommandParse() {
        PlugRegistry r = MikaPlugs.build(true);
        List<String[]> c = MikaPlugs.parseCommand(r, "list, guard=off ,mika.actgate=on,outbox=default,nope=on,guard=maybe");
        assertEquals(5, c.size());
        assertArrayEquals(new String[]{"mika.guard", "off"}, c.get(0));
        assertArrayEquals(new String[]{"mika.actgate", "on"}, c.get(1));
        assertArrayEquals(new String[]{"mika.outbox", "default"}, c.get(2));
        assertEquals("?", c.get(3)[1]);
        assertEquals("?", c.get(4)[1]);
        assertEquals(r.specs().size(), MikaPlugs.parseCommand(r, "all=off").size());
        assertEquals("不许一键全开", "?", MikaPlugs.parseCommand(r, "all=on").get(0)[1]);
        assertTrue(MikaPlugs.parseCommand(r, null).isEmpty());
    }

    private static String rd(String rel) throws Exception {
        return new String(java.nio.file.Files.readAllBytes(java.nio.file.Paths.get(System.getProperty("bixby.root", "."), rel)), "UTF-8");
    }

    @Test public void licenseFilesFlat() throws Exception {
        String n = rd("NOTICE");
        assertTrue(n.contains("Mika") && n.contains("Copyright 2026 wangzan101"));
        assertEquals("NOTICE 与 assets/NOTICE.txt 相同", n, rd("app/assets/NOTICE.txt"));
        String apl = rd("app/assets/LICENSE-APACHE-2.0.txt");
        assertTrue(apl.contains("Apache License") && apl.contains("END OF TERMS AND CONDITIONS"));
        assertEquals(apl, rd("../../licenses/Apache-2.0.txt"));
        assertFalse("assets 不建子目录", new java.io.File(System.getProperty("bixby.root", "."), "app/assets/licenses").exists());
        assertTrue(rd("app/src/com/onesay/assistant/v2/ui/console/AboutPage.java").contains("\"Mika\""));
    }
}
