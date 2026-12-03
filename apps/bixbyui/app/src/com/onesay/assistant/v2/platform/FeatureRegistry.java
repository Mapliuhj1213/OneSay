package com.onesay.assistant.v2.platform;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static com.onesay.assistant.v2.platform.DeviceCap.*;

/**
 * 功能注册表（纯 Java，refactor/oss 2026-11-06）：每个和设备能力有关的功能声明自己需要什么，
 * 控制台「关于 › 设备能力与功能」按这张表生成开关 / 状态行。
 *
 * <h3>约定</h3>
 * <ul>
 *   <li>只<b>登记</b>，不改任何功能的默认值和运行逻辑。有开关的项绑定到它原来的 prefs 键（JVM 测试逐项比对原 Settings 类）；</li>
 *   <li>新功能如果依赖 root / 特定系统版本，必须在这里加一项，写清所需能力和无 root 替代；</li>
 *   <li>{@link FeatureSpec.Status#NOT_BUILT} 是以前因系统限制没做或砍掉的功能，留在表里给移植 / 以后实现时对照。</li>
 * </ul>
 */
public final class FeatureRegistry {

    private FeatureRegistry() {}

    public static final String G_WAKE = "唤醒入口";
    public static final String G_EXEC = "执行与读屏";
    public static final String G_DISPLAY = "显示与提醒";
    public static final String G_NOT_BUILT = "受限未实现";

    /** 分组顺序（页面按这个顺序画）。 */
    public static final String[] GROUPS = {G_WAKE, G_EXEC, G_DISPLAY, G_NOT_BUILT};

    private static final String ALT_SCREEN = "无障碍服务读控件树 · 助手读树（FsCapture.xml）· "
            + "MediaProjection 截屏（每次需用户同意）";
    private static final String ALT_EXEC = "Shizuku（ADB 级：settings put / cmd / am / input）· 无障碍代点设置页 · 只给设置页深链";

    private static final List<FeatureSpec> ALL;

    static {
        List<FeatureSpec> l = new ArrayList<FeatureSpec>();
        // ---------------------------------------------------------------- 唤醒入口
        l.add(FeatureSpec.status("wake.key", "按键唤醒（双击电源键 / 长按音量键 → 语音唤起 / 识屏 / 文字面板）", G_WAKE, FeatureSpec.Status.SHIPPED,
                new DeviceCap[]{ACCESSIBILITY}, "快捷开关 / 桌面小部件",
                "托管在 OneSay 无障碍服务里：熄屏 / 亮屏广播对判定双击电源键，按键过滤判定音量键长按；入口默认关"));
        l.add(FeatureSpec.status("wake.cue", "唤醒提示音（固定方案 A 合成音）", G_WAKE, FeatureSpec.Status.SHIPPED,
                new DeviceCap[]{}, "App 自带提示音", "固定方案 A（C6→E6 合成音），不读系统通知音"));
        // ---------------------------------------------------------------- 执行与读屏
        l.add(FeatureSpec.status("exec.system", "系统设置类执行（Wi-Fi / 亮度 / 勿扰 / 清后台…）", G_EXEC, FeatureSpec.Status.SHIPPED,
                new DeviceCap[]{SHIZUKU}, ALT_EXEC, "统一执行网关 → Shizuku 白名单（不在表内直接拒绝）"));
        l.add(FeatureSpec.toggle("screen.ref", "识屏（截图 + 界面树问答）", G_EXEC, new DeviceCap[]{ACCESSIBILITY}, ALT_SCREEN,
                "助手读树（FsCapture.xml）/ 无障碍读树 / A11y 截图", "bixby_screenref", "enabled", true, "screenref.off"));
        l.add(FeatureSpec.toggle("quicknote", "记一记（读屏 → 分类 → 摘要卡）", G_EXEC, new DeviceCap[]{ACCESSIBILITY}, ALT_SCREEN,
                "读屏经无障碍 / 助手", "bixby_quicknote", "enabled", true, "quicknote.off"));
        l.add(FeatureSpec.toggle("imgsave", "保存图片（截图精准裁剪 / 取原图）", G_EXEC, new DeviceCap[]{ACCESSIBILITY},
                "MediaProjection 截屏后裁剪（拿不到原图）· 无障碍定位图片控件", "助手截图 + App 缓存原图",
                "bixby_imgsave", "enabled", true, "imgsave.off"));
        l.add(FeatureSpec.status("suggest.shot_root", "截图秒出建议（截图目录监听）", G_EXEC, FeatureSpec.Status.SHIPPED,
                new DeviceCap[]{}, "已内置：FileObserver / MediaStore 监听截图目录（自动回退，稍慢）",
                "截图目录监听，无需 root"));
        // ---------------------------------------------------------------- 显示与提醒
        l.add(FeatureSpec.toggle("island", "灵动岛", G_DISPLAY, new DeviceCap[]{OVERLAY}, "通知栏常驻通知", "TYPE_APPLICATION_OVERLAY，不用无障碍",
                "bixby_island", "enabled", true, "island.off"));
        l.add(FeatureSpec.toggle("notice", "灵动岛消息提醒", G_DISPLAY, new DeviceCap[]{OVERLAY, NOTIFICATION_LISTENER}, "无",
                "通知使用权转发到岛上", "bixby_notice", "enabled", true, "notice.off"));
        l.add(FeatureSpec.status("a11y.backend", "无障碍读屏后端（读屏 / 代点 / 按键唤醒）", G_DISPLAY, FeatureSpec.Status.SHIPPED,
                new DeviceCap[]{ACCESSIBILITY}, "助手读树（FsCapture.xml）", "用户在系统无障碍里手动打开；读屏的首选替代"));
        l.add(FeatureSpec.status("diag.settings", "设置诊断（读设置页控件树 → 报告 → 确认后代点）", G_EXEC, FeatureSpec.Status.SHIPPED,
                new DeviceCap[]{ACCESSIBILITY}, "只给出标准设置页入口，让用户自己看",
                "标准 Settings.ACTION_* 打开对应页，找不到时用设置搜索；不知道在哪就用已配置的搜索 / 大模型 key 查路径；每次操作前问你"));
        l.add(FeatureSpec.status("city.home", "家乡 / 所在城市（手动设置 · 系统定位 · 读默认天气 App 屏幕）", G_DISPLAY, FeatureSpec.Status.SHIPPED,
                new DeviceCap[]{}, "手动设置常用城市", "不读任何厂商私有数据库"));
        l.add(FeatureSpec.status("store.default", "装 App：默认应用商店（market://）", G_DISPLAY, FeatureSpec.Status.SHIPPED,
                new DeviceCap[]{}, "网页版商店链接", "market://details / market://search，由系统交给默认商店"));
        l.add(FeatureSpec.toggle("errand.browser", "浏览器跑腿：最后用默认浏览器打开", G_DISPLAY, new DeviceCap[]{},
                "无", "跑腿阶梯的最后一档（默认关）；ACTION_VIEW 交给系统默认浏览器", "bixby_errand", "browser", false, "errand.off", "errand_browser.off"));
        // ---------------------------------------------------------------- 受限未实现
        l.add(FeatureSpec.notBuilt("wake.floating", "悬浮球唤醒", new DeviceCap[]{OVERLAY},
                "复用灵动岛的 overlay 窗口加一个可拖动按钮", "无 root、无按键时最稳的入口"));
        // ★ priv-llm：Shizuku 已做成可选插件「Shizuku 特权」（默认关，开关在「执行后端」里），不再是未实现项。
        //   本身不需要任何能力即可「可用」（打开后 Shizuku 不在 / 没授权时，插件自己报原因，不置灰别的功能）。
        l.add(FeatureSpec.status("exec.shizuku", "Shizuku 特权（可选插件 · 中间档：剪贴板授权 / 通知使用权 / 按键 / 截屏）", G_EXEC,
                FeatureSpec.Status.SHIPPED, new DeviceCap[]{}, "无障碍服务",
                "默认关；在「执行后端」里打开，只执行白名单命令（libs/plugins/exec-shizuku）"));
        l.add(FeatureSpec.notBuilt("install.silent", "静默安装 App", new DeviceCap[]{},
                "PackageInstaller 弹系统确认", "用户已搁置；静默安装需 root，Mika 路线不做"));
        l.add(FeatureSpec.notBuilt("imgsave.lsposed", "进程内取原图（LSPosed）", new DeviceCap[]{},
                "MediaProjection 截屏", "用户已搁置；需 LSPosed 框架"));
        l.add(FeatureSpec.notBuilt("agent.vision_a11y", "纯视觉 + 无障碍代操作（Tapilot 式）", new DeviceCap[]{API_30, ACCESSIBILITY},
                "现有助手读屏 + 代点", "上游要求 Android 11+，Note 8（Android 8.0）跑不了"));
        ALL = Collections.unmodifiableList(l);
    }

    /** 全部功能（注册顺序）。 */
    public static List<FeatureSpec> all() {
        return ALL;
    }

    /** 按 id 找；没有返回 null。 */
    public static FeatureSpec get(String id) {
        for (FeatureSpec f : ALL) if (f.id.equals(id)) return f;
        return null;
    }

    /** 按 {@link #GROUPS} 顺序分组。 */
    public static Map<String, List<FeatureSpec>> byGroup() {
        Map<String, List<FeatureSpec>> m = new LinkedHashMap<String, List<FeatureSpec>>();
        for (String g : GROUPS) m.put(g, new ArrayList<FeatureSpec>());
        for (FeatureSpec f : ALL) {
            List<FeatureSpec> l = m.get(f.group);
            if (l == null) {
                l = new ArrayList<FeatureSpec>();
                m.put(f.group, l);
            }
            l.add(f);
        }
        return m;
    }
}
