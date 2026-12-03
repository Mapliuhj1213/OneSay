package com.onesay.assistant.v2.pclink;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.Parameterized;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

import static org.junit.Assert.*;

/**
 * [2026-11-14 已修，原「已知缺陷 P1」] 手机作为被控端时，系统命令（sys_exec）的授权红线只对原文做正则（LinkPolicy.classifyShell 的手机分支），
 * 不像电脑分支那样先 normalizeCommand。shell 会把引号 / 反斜杠去掉再执行，所以 'pm' grant、p''m grant、pm "uninstall" 这类写法
 * 被分成普通 SHELL_EXEC，手机端直接执行（PcRx：phoneLegacy 对 SHELL_EXEC 放行）——绕过「给 App 授权只生成脚本」「远程不能卸载 / 停用 OneSay 自己」两条硬规则。
 * [mika-route E] sys_exec 入口已删，本测试不再走 PcRx.handle()：只守还活着的那半条——classifyShell 手机分支仍把这些引号拆分写法
 * 认成 SELF_GRANT，且 decide() 对 SELF_GRANT 只生成脚本（SCRIPT）。grant / self 的区分（只生成脚本 vs 拒绝）原来在 PcRx 的 pm 扫描块里，
 * 随 sys_exec 一起删了；卸载 OneSay 自己现在由 uninstall_app 的硬规则守（见 ApproveNotBlockPhoneTest）。
 */
@RunWith(Parameterized.class)
public class AdvPhoneShellQuoteTest {

    @Parameterized.Parameters(name = "{index}: {0}")
    public static Collection<Object[]> data() {
        String[][] rows = {
                {"'pm' grant com.x android.permission.CAMERA", "grant"}, {"p''m grant com.x android.permission.CAMERA", "grant"},
                {"p\\m grant com.x android.permission.CAMERA", "grant"}, {"pm \"grant\" com.x android.permission.CAMERA", "grant"},
                {"pm gr''ant com.x android.permission.CAMERA", "grant"}, {"app''ops set com.x CAMERA allow", "grant"},
{"d''pm set-device-owner com.x/.D", "grant"},
                {"pm 'uninstall' com.onesay.assistant", "self"}, {"'pm' disable-user com.onesay.assistant", "self"}, {"pm clear 'com.onesay.assistant'", "self"},
        };
        List<Object[]> out = new ArrayList<Object[]>();
        for (String[] r : rows) out.add(new Object[]{r[0], r[1]});
        return out;
    }

    private final String cmd, kind;

    public AdvPhoneShellQuoteTest(String cmd, String kind) {
        this.cmd = cmd;
        this.kind = kind;
    }

    @Test public void quotedRedLine() {
        // [mika-route E] 入口（sys_exec）已删：守 classifyShell 的归一化 + decide() 的结论，不再走 handle()。
        // grant 行：给 App 授权 → SELF_GRANT → 只生成脚本；self 行：动 OneSay 自己 → SELF_AUTHORIZE → 直接拒绝。
        LinkPolicy.Cat cat = LinkPolicy.classifyShell(LinkPolicy.Target.PHONE, cmd);
        LinkPolicy.Decision d = LinkPolicy.decide(LinkPolicy.Target.PHONE, LinkPolicy.Mode.DEFAULT, cat, new LinkPolicy.Facts());
        if (kind.equals("grant")) {
            assertEquals("[" + cmd + "] 引号 / 反斜杠拆分后仍应认成给自己授权", LinkPolicy.Cat.SELF_GRANT, cat);
            assertEquals("[" + cmd + "] 只生成脚本，不执行", LinkPolicy.Verdict.SCRIPT, d.verdict);
        } else {
            assertEquals("[" + cmd + "] 引号 / 反斜杠拆分后仍应认成动自己", LinkPolicy.Cat.SELF_AUTHORIZE, cat);
            assertEquals("[" + cmd + "] 直接拒绝", LinkPolicy.Verdict.DENY, d.verdict);
            assertEquals("[" + cmd + "]", LinkPolicy.R_SELF_GRANT_BLOCKED, d.reason);
        }
    }
}
