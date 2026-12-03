package com.onesay.assistant.v2.phone;

import com.onesay.assistant.v2.util.SafeLog;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * ★ r2/fast-screen：操作第三方 App 的代理主循环（纯 Java：读屏 / 动作 / 模型 / 界面宿主都经接口注入，JVM 可测）。
 *
 * <pre>
 *   observe → 循环 {
 *     宿主要求暂停（用户点岛「接手」/ 按了返回键 / 主页键）？→ 等用户「继续」→ 重新读屏
 *     预算：模型调用 / 总时长到了 → 问用户要不要继续；无进展 / 重复动作 → 判卡住求助
 *     问模型（附精简控件树、上一批的结果和界面差异）→
 *       steps：BatchRunner 逐步执行，每步自带等待条件，代码等页面稳定，不为「还在加载」问模型；
 *              敏感步骤（付款 / 登录 / 验证 / 发送 / 删除）执行前暂停，等用户在岛上确认
 *       collect：逐屏下滑收集长列表（去重）
 *       done / ask
 *   }
 * </pre>
 * 部分移植自 Mika（Apache-2.0，Copyright 2026 wangzan101）：元素表 + 批量动作 + 代码侧等待 + 动作后带回界面变化；
 * mika-plug 插件（{@link MikaExec}）打开时，动作效果判定、守卫阶梯、风险 / 节奏、Mika 步骤写法用的是照 Mika 翻译的 Java 版
 * （com.onesay.assistant.plug.*.core，文件头有 Apache-2.0 改动声明）；插件全关时是这里原来的实现。
 */
public final class PhoneAgent {

    // ------------------------------------------------------------------ 注入接口

    /** 读屏 / 动作（Android 侧：FastScreen 常驻助手 + 防误触护罩）。所有方法阻塞、在后台线程调用。 */
    public interface Driver {
        UiTree observe(UiTree.Ids ids);

        /** 点元素（先无障碍点击，退回注入点按）。 */
        boolean tap(UiTree.El e);

        boolean longPress(UiTree.El e, int ms);

        /** 写文字（中文可）；返回读回的内容（null = 失败）。e 为 null = 当前输入焦点。 */
        String type(UiTree.El e, String text);

        /** @return 是否滚动了（false = 到头）。e 为 null = 屏幕中部。 */
        boolean scroll(UiTree.El e, int dir);

        boolean swipe(int x1, int y1, int x2, int y2, int ms);

        /** back / home / enter / search / delete。 */
        boolean key(String key);

        boolean launch(String pkg);

        /** 等界面安静 idleMs（事件驱动），最多 timeoutMs。 */
        void waitIdle(int idleMs, int timeoutMs);

        /** 树不够用时的视觉描述（没有返回 null）。 */
        String describeScreen();

        long now();

        void sleep(long ms);
    }

    /** ★ mika-plug：读屏后端额外提供的能力（FastScreenDriver 实现；JVM 假驱动可以不实现）。 */
    public interface MikaDriver extends Driver {
        /** 0–999 坐标点按（手势 → 注入）。 */
        boolean tapXY(int x999, int y999);

        /** mika.changewait：动作后等界面稳定再判变没变（事件安静 400 ms 且树变了，最多 2.5 s），返回最后读到的界面。 */
        UiTree awaitChange(UiTree before, UiTree.Ids ids);
    }

    public interface Planner {
        /** 返回模型原文（JSON）；null = 模型不可用。 */
        String next(String system, String user);
    }

    /** [exec-ground-1124] 能把截图一起发给主模型看的 planner（主模型原生看图）。 */
    public interface VisionPlanner extends Planner {
        /** jpeg = 这一屏截图；返回模型原文（JSON）；null = 模型不可用。 */
        String nextWithImage(String system, String user, byte[] jpeg);
    }

    /** [exec-ground-1124] 截图定位要的驱动能力（FastScreenDriver 实现；JVM 假驱动可以实现来测）。 */
    public interface GroundDriver extends Driver {
        /** 给模型看的截图（JPEG）；markX/markY = 上一下点的 0–999 坐标，画个圈（-1 = 不画）。拿不到 = null。 */
        byte[] groundShot(int markX999, int markY999);

        /** 画面指纹（亮度格子，见 {@link ScreenGround#frameSig}）；拿不到 = null。 */
        String frameSig();
    }

    /** 界面宿主（Android 侧：灵动岛 + 护罩 + 返回键观察）。 */
    public interface Host {
        void onStep(String shortWord, int stepNo);

        /** 敏感步骤 / 模型提问：阻塞等用户（true = 允许 / 已处理，false = 拒绝 / 停止）。answerOut[0] 收用户补充的话。 */
        boolean confirm(String title, String detail, String[] answerOut);

        /** 用户是否要求接手（点岛「接手」、按返回 / 主页键）；取后清零。 */
        String takeoverRequested();

        /** 暂停等用户「继续」：返回 RESUME / STOP，补充的话放进 supplementOut[0]。 */
        Resume awaitResume(String why, String[] supplementOut);

        boolean stopRequested();
    }

    public enum Resume { RESUME, STOP }

    public enum Status { DONE, STOPPED, FAILED }

    public static final class Result {
        public Status status;
        public String answer = "";
        public String reason = "";
        public int modelCalls;
        public int actions;
        public long ms;
        public int batches;
        /** [settings-diag-1124] 每加一条同时写进应用内日志（release 口径见 AppLogPoints.phoneTrace）。 */
        public final List<String> trace = new ArrayList<String>() {
            @Override public boolean add(String line) {
                com.onesay.assistant.v2.applog.AppLogPoints.phoneTrace(line);
                return super.add(line);
            }
        };
        /** ★ borrow-1112：每一步的结构化回执（执行了的和停下的那一步；按发生顺序）。 */
        public final List<StepReceipt> receipts = new ArrayList<StepReceipt>();
    }

    /** ★ borrow-1112：等待期间画面变化的去处（真机 = 执行时间轴的一行说明）。 */
    public interface Meanwhile {
        void onChange(String line);
    }

    // ------------------------------------------------------------------ 配置

    /** 旧行为对照（改前）：模型每次只给一步、无代码侧等待、按动作步数上限 —— 只用于改前改后的对比测试。 */
    public boolean legacyOneStep;
    public int legacyMaxSteps = 8;
    /** ★ fast-screen-v3：无人值守（定时任务等）= 8 次调用 / 3 分钟，到上限不问、直接收尾并注明「未完成」。 */
    public boolean unattended;
    /**
     * ★ fix/1123-bug2：开局就知道识屏用不了（没配识屏 Key / 看图兜底关着）。true = 从第一轮起就不给模型「要看画面」、也不截屏；
     * 以前要先白问一轮模型、白截一次屏才发现，每个任务都来一遍。false = 原行为（拿不到描述那一刻再关）。
     */
    public boolean visionKnownOff;
    public int maxElementLines = 120;
    /** ★ mika-plug：Mika 执行层插件（null 或全关 = 原行为）。 */
    public MikaExec mika;
    /**
     * ★ stable-screen：动作之后读屏前先等画面稳定（{@link StableRead}），执行一批里第一个指名元素的步骤前重读核对编号。
     * null = 关（原行为，读屏次数与改前一致）；真机入口 {@link PhoneHooks} 打开。
     */
    public StableRead.Params settle;
    /** ★ stable-screen 统计：等稳定多读的次数、超时没稳定的次数、编号失效拦下的步数、核对时发现元素挪了位置的次数。 */
    public int settleReads, settleUnstable, refStale, refMoved;
    /**
     * ★ smart-replay：成功路径回放（{@link SmartReplay}）。null = 关（原行为：不录、不放，读屏 / 模型调用与改前一致）；
     * 真机入口 {@link PhoneHooks} 按开关给。
     */
    public SmartReplay.Store replay;
    /** ★ smart-replay 统计（本次任务）：命中（整条回放完）、降级（回放失败交还模型）、作废、按计划交还（不存原文的输入 / 用户拒绝 / 接手）、新录、回放了几步。 */
    public int replayHit, replayFallback, replayVoided, replayHandoff, replayRecorded, replaySteps;
    /** ★ smart-replay：本次任务的回放 / 录制说明（phone_last.txt 用）。 */
    public String replayNote = "";
    /**
     * ★ borrow-1112：本轮任务已经读过网页、通知、短信等外部文字（调用方 AgentLoop 传下来；代理自己读到浏览器 / 短信 / 邮件 / 通知栏界面时也置位）。
     * 置位后任何发送 / 分享 / 提交类步骤一律先确认（{@link RiskLabel#taintedSendLike}）。
     */
    public boolean tainted;
    /** 第一次被什么污染的（日志 / 统计用）。 */
    public String taintedBy = "";
    /** ★ borrow-1112：发给模型前本地脱敏（null = 不脱敏，原行为）。 */
    public com.onesay.assistant.v2.privacy.Redactor redactor;
    /** ★ borrow-1112：wait_until 等待期间画面上出现 / 消失的文字送去哪里（null = 只写进结果）。 */
    public Meanwhile meanwhile;
    /** ★ borrow-1112 统计：模型自报风险让本地多问了几次、污染后发送类多问了几次。 */
    public int riskTightened, taintConfirms;

    /**
     * ★ a11y-labels：精准标签 + 动作绑定快照（默认关 = 原行为；真机宿主 PhoneHooks 打开）。开：每次读树贴标签（快照 ID、节点键、
     * 角色…），给模型看标签口径；指名控件的动作执行前重读树，包名 / Activity 变了或节点键找不到就拒绝、交回新界面，不按旧坐标点。
     */
    public boolean labels;
    /**
     * ★ app-whitelist-1116：应用白名单（null = 关 = 原行为）。前台 App 在白名单里时，除付款 / 隐私外发 / 读过隐私后外发 / 密钥类 / 读过外部内容后发送之外的
     * 确认不再弹（{@link com.onesay.assistant.v2.whitelist.PhoneWhitelistGate}）；付款最后一下照旧本人点。
     */
    public com.onesay.assistant.v2.whitelist.WhitelistState whitelist;
    /** ★ app-whitelist-1116：本次任务读到 / 输入过的隐私类别、白名单放行步数。 */
    public final com.onesay.assistant.v2.whitelist.PhoneWhitelistGate.Task wlTask = new com.onesay.assistant.v2.whitelist.PhoneWhitelistGate.Task();
    /** ★ app-whitelist-1116 统计：白名单放行了几步、白名单 App 里因支付 / 隐私等仍然问了几步。 */
    public int wlPassed, wlAsked;
    /** 快照 ID 来源（测试可换）。 */
    public com.onesay.assistant.v2.a11ylabel.A11yLabeler.Ids snapIds = com.onesay.assistant.v2.a11ylabel.A11yLabeler.DEFAULT_IDS;
    /** ★ a11y-labels 统计：绑定拒绝次数、编号变了按键改绑的次数。 */
    public int bindRefused, bindRebound;

    /** 读一次树（labels 开时顺手贴标签）。 */
    private UiTree obs() {
        UiTree u = lab(mD.observe(mIds));
        if (u != null && u.pkg != null && u.pkg.length() > 0 && RISK_GATE) {
            if (!mFirstPkgSeen) {
                // 开局用户本来就在这个 App 里：不是我们打开的，不问
                mFirstPkgSeen = true;
                if (com.onesay.assistant.v2.exec.RiskyApps.risky(u.pkg)) mRiskOk.add(u.pkg);
            } else if (mRiskDenied == null && !riskyOk(u.pkg, u.pkg)) {
                // [fix-1123-dexec B6] 点着点着进了聊天 / 短信 / 电话 / 支付类 App（没经过 launch）：先问；不允许就退回桌面、整任务停
                mD.key("home");
            }
        }
        return u;
    }

    /** [exec-ground-1124] 截图定位模式开关（测试可关；改前口径 legacyOneStep 不走）。 */
    static volatile boolean GROUND = true;
    /** [exec-ground-1124] 统计：发了几张截图给模型、连着要截图几次、退回首页几次、开局弹窗处理了几次。 */
    public int groundShots, resets, launchDialogs;
    private int mShotStreak;
    /** 上一下坐标点（0–999），下一张截图上画圈核对；-1 = 没有。 */
    private int mLastTapX = -1, mLastTapY = -1;
    /** 动作前的画面指纹（树不可用时判断画面变没变）。 */
    private String mFrameBefore;
    /** ★ exec-chain P6：浏览器里看不见时改走 Play 商店的提示只给一次。 */
    private boolean mPlayHintGiven;
    /** 这次任务要打开 / 开局所在的 App（reset_app 没写 app 时退回它）。 */
    private String mTaskPkg;

    /** 截图定位能不能用（驱动和模型都支持看图、识屏没关）。 */
    private boolean groundCapable(boolean visionOff) {
        return GROUND && !legacyOneStep && !visionOff && mD instanceof GroundDriver && mP instanceof VisionPlanner;
    }

    /** 这一屏要不要以截图为准。 */
    private boolean blindNow(UiTree u) {
        if (!GROUND || legacyOneStep || !(mD instanceof GroundDriver)) return false;
        if (ScreenGround.treeBlind(u)) return true;
        // ★ exec-chain P6：浏览器里 WebView 内容读不到（Chrome 那页只有 6 个元素、还是 ok 质量，treeBlind 不认）→ 也算看不见
        return isBrowserPkg(u) && u.els.size() <= ScreenGround.THIN_ELS;
    }

    /** ★ exec-chain P6：是不是浏览器（WebView 内容树里看不到）。 */
    static boolean isBrowserPkg(UiTree u) {
        if (u == null || u.pkg == null) return false;
        String p = u.pkg;
        return "com.android.chrome".equals(p) || "com.sec.android.app.sbrowser".equals(p)
                || "org.mozilla.firefox".equals(p) || "com.mozilla.firefox".equals(p)
                || "com.microsoft.emmx".equals(p) || p.contains("browser");
    }

    /** ★ exec-chain P6：任务是不是要安装 / 下载东西。 */
    static boolean installGoal(String goal) {
        if (goal == null) return false;
        String g = goal.toLowerCase(java.util.Locale.ROOT);
        return g.contains("安装") || g.contains("下载") || g.contains("install") || g.contains("download");
    }

    private String frameNow() {
        try {
            return mD instanceof GroundDriver ? ((GroundDriver) mD).frameSig() : null;
        } catch (Throwable t) {
            return null;
        }
    }

    /** 判卡住用的界面签名：树不可用时带上画面指纹（不然每一轮都是同一个空树签名，3 轮就判卡住）。 */
    private String turnSig(UiTree u) {
        String sig = u == null ? "" : u.signature();
        return blindNow(u) ? ScreenGround.withFrame(sig, frameNow()) : sig;
    }

    /** [fix-1123-dexec B40] 「开局现状」提示开关（测试可关）。 */
    static volatile boolean STATE_FIRST = true;

    /** [fix-1123-dexec B40] 驱动可选实现：上一次 launch 因为目标已在前台而没重新拉起。 */
    public interface LaunchInfo {
        boolean lastLaunchSkipped();

        /** [exec-1124 C] 上一次 launch 没打开时的大白话原因（打开后核对前台不对）；null = 没有。 */
        String lastLaunchNote();
    }

    /**
     * ★ exec-chain P5：驱动可选实现：直接跳到系统设置某一页（settings 步骤用）。不实现 = 步骤报「不支持」，
     * 模型只能去设置首页自己找——和改前一样。
     */
    public interface SettingsOpener {
        /** 直接打开设置页（wifi / bluetooth / battery / about / display / sound / notification / apps）；成功 true。 */
        boolean openSettings(String page);
    }

    /**
     * [chat-1124] 打开前核对「用户说的 App」：名字 → 包名、要打开的包和用户点名的对不对得上、前台有没有漂到别的 App。
     * null = 不核对（和改前一样）。
     */
    public interface AppGuard {
        /** 名字或包名 → 包名；找不到 null。 */
        String resolve(String app);

        /** 打开 pkg 之前：null = 可以开；否则不开的原因（大白话）。 */
        String beforeLaunch(String pkg);

        /** 前台是 fgPkg 时给模型的提醒；对得上 / 系统界面 → null。 */
        String drift(String fgPkg);
    }

    public AppGuard appGuard;
    /** ★ exec-chain P3：开局已装核对（PhoneHooks 填）：点名的应用装没装 + 哪个商店已装，拼进每一轮提示的最前面。 */
    public String installedNote = "";
    /** [exec-ground-1124] 上一次 launch 步骤解析出的包名（弹窗核对用）。 */
    private String mResolvedLaunch;

    /** [chat-1124] 打开 app（名字或包名）：解析 → 高风险确认 → 和用户点名的核对 → launch。返回 null = 打开了，否则是没打开的说法。 */
    String openApp(String app) {
        String pkg = app;
        if (appGuard != null) {
            String r = appGuard.resolve(app);
            if (r == null) {
                if (mRes != null) mRes.trace.add("launch-unresolved " + app);
                return "打不开 " + app + "：手机上没找到叫「" + app + "」的应用";
            }
            pkg = r;
        }
        if (RISK_GATE && !riskyOk(pkg, app)) return "没打开 " + app + "：用户没同意";   // [fix-1123-dexec B6]
        if (appGuard != null) {
            String why = appGuard.beforeLaunch(pkg);
            if (why != null) {
                if (mRes != null) mRes.trace.add("launch-mismatch " + pkg);
                return "打不开 " + pkg + "：" + why;
            }
        }
        mResolvedLaunch = pkg;
        if (mD.launch(pkg)) return null;
        String why = launchNote();   // [exec-1124 C] 打开后核对没到前台：如实说，不在错的页面上空转
        return why != null ? "打不开 " + pkg + "：" + why : "打不开 " + pkg;
    }

    /** [exec-1124 C] 驱动给的「没打开」原因（没有就 null）。 */
    private String launchNote() {
        return mD instanceof LaunchInfo ? ((LaunchInfo) mD).lastLaunchNote() : null;
    }

    /** [fix-1123-dexec B6] 高风险 App 打开前的确认闸（测试可关）。 */
    static volatile boolean RISK_GATE = true;

    /** ★ fix/chat-vision-1124 第 1 条：「送不了这个地址」先问用户换哪个（false = 原行为，只给对比测试用）。 */
    static volatile boolean DELIVERY_GATE = true;
    /** 送不了的状态：页面写着送不了 / 正在看地址列表。 */
    private boolean mDeliveryActive, mDeliveryList, mDeliveryEntryUsed;
    /** 用户选的地址文字、允许点的换地址入口文字、问过的情况、要附给模型的话。 */
    private String mDeliveryChosen, mDeliveryEntry, mDeliverySeen, mDeliveryNote;
    private int mDeliveryAsks;

    private void resetDelivery() {
        mDeliveryActive = false;
        mDeliveryList = false;
        mDeliveryEntryUsed = false;
        mDeliveryChosen = null;
        mDeliveryEntry = null;
        mDeliverySeen = null;
        mDeliveryNote = null;
    }
    /** 用户已允许打开的高风险包（本次任务内只问一次）。 */
    private final java.util.Set<String> mRiskOk = new java.util.HashSet<String>();
    /** 用户不允许打开的那个 App（非 null = 本次任务就此停下）。 */
    private volatile String mRiskDenied;
    /** 开局第一屏看过没有（开局就在的 App 不算「打开」）。 */
    private boolean mFirstPkgSeen;

    /** 要打开 / 已进到 pkg：不是高风险或用户点了允许 → true。 */
    boolean riskyOk(String pkg, String label) {
        String kind = com.onesay.assistant.v2.exec.RiskyApps.kind(pkg);
        if (kind == null || mRiskOk.contains(pkg)) return true;
        String[] ans = new String[1];
        boolean ok = mH.confirm(com.onesay.assistant.v2.exec.RiskyApps.confirmTitle(kind),
                com.onesay.assistant.v2.exec.RiskyApps.confirmDetail(label == null || label.equals(pkg) ? null : label, kind), ans);
        if (ok) mRiskOk.add(pkg);
        else mRiskDenied = pkg;
        if (mRes != null) mRes.trace.add("risky-app " + pkg + " " + (ok ? "allowed" : "denied"));
        return ok;
    }

    private UiTree lab(UiTree u) {
        if (labels && u != null && !u.labeled()) com.onesay.assistant.v2.a11ylabel.A11yLabeler.attach(u, snapIds.next(), mD.now());
        return u;
    }

    private final Driver mD;
    private final Planner mP;
    private final Host mH;
    private final UiTree.Ids mIds = new UiTree.Ids();

    public PhoneAgent(Driver d, Planner p, Host h) {
        mD = d;
        mP = p;
        mH = h;
    }

    public Result run(String goal, String startPkg) {
        mGoal = goal == null ? "" : goal;   // [fix-1123-dexec B39]
        Result res = new Result();
        mRes = res;
        resetDelivery();   // ★ fix/chat-vision-1124 第 1 条：每个任务从头算
        mDeliveryAsks = 0;
        long t0 = mD.now();
        TaskBudget budget = TaskBudget.forTask(unattended, t0);
        List<String> history = new ArrayList<String>();
        if (startPkg != null && startPkg.length() > 0) {
            mFirstPkgSeen = true;   // 开局要我们打开 App：之后进到的高风险 App 都要问（startPkg 本身下面先问）
            if (appGuard != null) {   // [chat-1124] 名字 → 包名（风险确认要看真包名）；找不到 / 和用户说的对不上 → 不开，写进开局提示
                String r = appGuard.resolve(startPkg);
                String why0 = r == null ? "手机上没找到叫「" + startPkg + "」的应用，没打开" : appGuard.beforeLaunch(r);
                if (why0 != null) {
                    res.trace.add((r == null ? "launch-unresolved " : "launch-mismatch ") + startPkg);
                    history.add("打开 " + startPkg + "：" + why0);
                    startPkg = null;
                } else {
                    startPkg = r;
                }
            }
        }
        if (startPkg != null && startPkg.length() > 0) {
            if (RISK_GATE && !riskyOk(startPkg, startPkg)) {   // [fix-1123-dexec B6] 开局就要开高风险 App：先过确认卡
                return finish(res, Status.STOPPED, "", "用户没有同意：打开 " + startPkg, budget, t0);
            }
            mH.onStep("打开应用", 0);
            boolean opened = mD.launch(startPkg);
            mD.waitIdle(400, 4000);
            String why = opened ? null : launchNote();
            if (why != null) {   // [exec-1124 C] 开局没打开：写进轨迹和开局提示，让模型从现状接着判断（不硬停，B39 的确认框处理照旧）
                res.trace.add("launch-unverified " + startPkg);
                history.add("打开 " + startPkg + "：" + why);
            }
        }
        UiTree screen = startPkg != null && startPkg.length() > 0 ? observeAfterAction("打开应用") : obs();
        mTaskPkg = startPkg != null && startPkg.length() > 0 ? startPkg : screen != null ? screen.pkg : null;
        if (startPkg != null && startPkg.length() > 0) {   // [exec-ground-1124] 打开时冒出系统弹窗：选择器选目标，别的不猜、请用户处理
            UiTree[] box = new UiTree[]{screen};
            if (!launchDialog(box, startPkg, budget)) return finish(res, Status.STOPPED, "", "打开应用时系统弹了提示，你没让我继续", budget, t0);
            screen = box[0];
        }
        String lastBatchReport = "";
        boolean wantShot = false;
        boolean visionOff = visionKnownOff;   // ★ overnight-1119：识屏用不了（第一次拿不到描述就记下）；★ fix/1123-bug2：开局已知就直接关
        if (visionOff) res.trace.add("vision off (no key)");
        // [fix-1123-dexec B40] 先看现状：开局这一屏写进每一轮提示（已满足的步骤跳过、从当前位置接着走、每步后判断完成没有）
        String stateNote = STATE_FIRST ? StateFirst.note(screen, mD instanceof LaunchInfo && ((LaunchInfo) mD).lastLaunchSkipped()) : "";
        if (installedNote != null && installedNote.length() > 0)   // ★ exec-chain P3：已装核对放最前面
            stateNote = installedNote + (stateNote.length() > 0 ? "\n" + stateNote : "");
        // [fix-1123-dexec B39] 刚打开目标 App，前台却是别的包、而且读不到内容（多半是系统的「是否打开」安全框）：
        //   能看图就让模型先看一眼；看图也用不了就请用户手动点一下，点完继续
        if (JUMP_GATE && startPkg != null && startPkg.length() > 0 && unreadableForeign(screen, startPkg) && !LaunchDialog.systemPkg(screen.pkg)) {
            if (!visionOff) {
                wantShot = true;
                res.trace.add("jump-confirm unreadable → shot");
            } else {
                res.trace.add("jump-confirm unreadable → ask user");
                String[] sup = new String[1];
                long w0 = mD.now();
                Resume r0 = mH.awaitResume(JumpConfirm.MANUAL, sup);
                budget.pausedMs += mD.now() - w0;
                if (r0 == Resume.STOP) return finish(res, Status.STOPPED, "", "用户停止", budget, t0);
                screen = obs();
            }
        }
        int shotRefused = 0;
        int stepNo = 0;
        mRec = null;
        if (replay != null) {   // ★ smart-replay：有记住的成功路径就先回放（不问模型），否则这次边做边录
            String keyPkg = startPkg != null && startPkg.length() > 0 ? startPkg : screen != null ? screen.pkg : "";
            String skip = legacyOneStep ? "改前口径" : mika != null && (mika.f.screen || mika.f.dosteps) ? "Mika 读屏 / 写法插件开着" : SmartReplay.skipReason(goal, keyPkg);
            if (skip != null) {
                replayNote = "不录不放：" + skip;
                res.trace.add("replay skip " + skip);
            } else {
                String key = SmartReplay.key(goal, keyPkg);
                SmartReplay.Path path = replay.get(key);
                if (path == null) {
                    mRec = new SmartReplay.Recorder(key, keyPkg);
                    mRec.onScreen(screen);
                } else {
                    ReplayOut ro = replayPath(path, screen, budget, stepNo, res);
                    stepNo = ro.stepNo;
                    screen = ro.screen;
                    if (ro.stopAll) return finish(res, Status.STOPPED, "", "已停止", budget, t0);
                    history.add(ro.history);
                    lastBatchReport = ro.report;
                }
            }
        }
        while (true) {
            if (mH.stopRequested()) return finish(res, Status.STOPPED, "", "已停止", budget, t0);
            if (mRiskDenied != null) return finish(res, Status.STOPPED, "", "用户没有同意：打开 " + mRiskDenied, budget, t0);   // [fix-1123-dexec B6]
            // ① 用户接手（批内 / 收集时先取走的接手请求在这里补上）
            String tk = drainReinjectedTakeover();
            if (tk == null) tk = mH.takeoverRequested();
            if (tk != null) {
                long w0 = mD.now();
                String[] sup = new String[1];
                Resume r = mH.awaitResume(tk, sup);
                budget.pausedMs += mD.now() - w0;
                if (r == Resume.STOP) return finish(res, Status.STOPPED, "", "用户停止", budget, t0);
                if (mRec != null) mRec.taint("用户接手过（中间的手动操作没记下来）");
                history.add("用户接手（" + tk + "）后点了继续" + (sup[0] != null && sup[0].length() > 0 ? "，补充：" + sup[0] : ""));
                budget.resetProgress();
                screen = obs();
                lastBatchReport = "（用户刚接手过，界面已重新读取）";
                continue;
            }
            // ② 预算
            TaskBudget.Verdict v = legacyOneStep ? legacyCheck(budget) : budget.check(mD.now());
            if (v != TaskBudget.Verdict.OK) {
                res.trace.add("budget " + v + " " + budget.reason);
                if (v == TaskBudget.Verdict.HARD_STOP || legacyOneStep) {
                    return finish(res, Status.FAILED, "", budget.reason, budget, t0);
                }
                if (budget.unattended) {   // 无人值守：没人能回答「还要继续吗」→ 收尾
                    return finish(res, Status.FAILED, "", budget.unfinishedReason(), budget, t0);
                }
                if (v == TaskBudget.Verdict.STUCK) {
                    // ★ exec-chain P2：卡住 = 连续 3 轮界面没动，问「还要继续吗」没有意义（上一轮 T2 问完继续又绕 30+ 轮）。
                    // 直接收尾：把最后一批执行报告截一段当部分结果带给用户，不再等用户接话。
                    String partial = lastBatchReport == null ? "" : lastBatchReport;
                    if (partial.length() > 300) partial = partial.substring(0, 300) + "…";
                    return finish(res, Status.FAILED, partial, budget.reason, budget, t0);
                }
                long w0 = mD.now();
                String[] sup = new String[1];
                String title = v == TaskBudget.Verdict.STUCK ? "好像卡住了：" + budget.reason : budget.reason + "，还要继续吗？";
                Resume r = mH.awaitResume(title, sup);
                budget.pausedMs += mD.now() - w0;
                if (r == Resume.STOP) return finish(res, Status.STOPPED, "", budget.reason, budget, t0);
                if (v == TaskBudget.Verdict.LIMIT) budget.extend();
                budget.resetProgress();
                history.add("（" + budget.reason + "，用户让继续" + (sup[0] != null && sup[0].length() > 0 ? "，补充：" + sup[0] : "") + "）");
                screen = obs();
                continue;
            }
            // ③ 问模型
            String desc = null;
            byte[] shot = null;
            boolean blind = blindNow(screen);
            if (blind && isBrowserPkg(screen) && installGoal(goal) && !mPlayHintGiven) {
                // ★ exec-chain P6：浏览器里看不到网页内容，别在里面找下载——改走 Play 商店搜名字安装（只提示一次）
                mPlayHintGiven = true;
                history.add("（浏览器里看不到网页内容：别在浏览器里找下载，改用 launch 打开 com.android.vending（Play 商店），在里面搜名字安装）");
            }
            if (groundCapable(visionOff) && (wantShot || blind)) {   // [exec-ground-1124] 截图模式：把截图本身发给主模型
                try {
                    shot = ((GroundDriver) mD).groundShot(mLastTapX, mLastTapY);
                } catch (Throwable t) {
                    shot = null;
                }
                if (shot != null) {
                    groundShots++;
                    if (groundShots == 1) res.trace.add("ground on: " + ScreenGround.blindWhy(screen));
                }
            }
            if (shot == null && screen != null && !visionOff && (wantShot || !UiTree.Q_OK.equals(screen.quality()))) {
                desc = mD.describeScreen();
                // ★ overnight-1119 魅族：识屏用不了（没配 Key / 截屏不可用）→ 这次任务不再截屏、不再给模型「要看图」这条路
                if (desc == null) {
                    visionOff = true;
                    res.trace.add("vision off");
                }
            }
            wantShot = false;
            noteTaint(screen, res);
            if (appGuard != null && screen != null) {   // [chat-1124] 前台漂到用户没说的 App（开屏广告跳走 / 点错）→ 这一轮提醒模型先回去
                String dn = appGuard.drift(screen.pkg);
                if (dn != null) {
                    lastBatchReport = lastBatchReport == null || lastBatchReport.length() == 0 ? dn : dn + "\n" + lastBatchReport;
                    res.trace.add("app-drift " + screen.pkg);
                }
            }
            if (DELIVERY_GATE && !legacyOneStep && screen != null) {   // ★ fix/chat-vision-1124 第 1 条：送不了这个地址 → 换哪个由用户定
                DeliveryBlock.Verdict dv = DeliveryBlock.check(screen, mDeliveryList);
                if (dv.blocked) {
                    if (!mDeliveryActive) res.trace.add("delivery blocked");
                    mDeliveryActive = true;
                    String sig = dv.signature();
                    if (mDeliveryChosen == null && !sig.equals(mDeliverySeen)) {
                        mDeliverySeen = sig;
                        if (!dv.options.isEmpty() && mDeliveryAsks < 3) {
                            mDeliveryAsks++;
                            if (mRec != null) mRec.taint("中途问过用户换地址");
                            long w0 = mD.now();
                            String[] ans = new String[1];
                            boolean ok = mH.confirm("原地址送不了", DeliveryBlock.askText(dv), ans);
                            budget.pausedMs += mD.now() - w0;
                            if (!ok) {
                                res.trace.add("delivery ask → 不换");
                                return finish(res, Status.STOPPED, "", "原地址送不了，你没让换地址，我停在这里", budget, t0);
                            }
                            int k = DeliveryBlock.pick(ans[0], dv.options.size());
                            if (k < 0) {
                                res.trace.add("delivery ask → 编号不对");
                                return finish(res, Status.STOPPED, "", "原地址送不了，没听出要换成第几个地址，我停在这里", budget, t0);
                            }
                            UiTree.El ch = dv.options.get(k);
                            mDeliveryChosen = ch.label;
                            mDeliveryNote = DeliveryBlock.changeOnlyNote(ch);
                            res.trace.add("delivery ask → " + (k + 1));
                            history.add("原地址送不了，用户同意换成「" + DeliveryBlock.clip(ch.label, 30) + "」");
                            budget.resetProgress();
                        } else if (dv.switchEntry != null && !mDeliveryList) {
                            mDeliveryList = true;
                            mDeliveryEntry = dv.switchEntry.label;
                            mDeliveryNote = DeliveryBlock.listOnlyNote(dv.switchEntry);
                            res.trace.add("delivery list-only");
                        } else {
                            res.trace.add("delivery stuck");
                            long w0 = mD.now();
                            String[] sup = new String[1];
                            Resume r = mH.awaitResume(DeliveryBlock.stuckText(dv), sup);
                            budget.pausedMs += mD.now() - w0;
                            if (r == Resume.STOP) return finish(res, Status.STOPPED, "", "原地址送不了，页面上找不到能换的地址，我停在这里", budget, t0);
                            resetDelivery();
                            mDeliveryAsks = 0;
                            history.add("原地址送不了，用户手动处理后点了继续" + (sup[0] != null && sup[0].length() > 0 ? "，补充：" + sup[0] : ""));
                            budget.resetProgress();
                            screen = obs();
                            lastBatchReport = "（用户刚手动处理过地址，界面已重新读取）";
                            continue;
                        }
                    }
                } else if (mDeliveryActive && !mDeliveryList) {
                    res.trace.add("delivery clear");
                    resetDelivery();
                }
                if (mDeliveryNote != null) lastBatchReport = lastBatchReport == null || lastBatchReport.length() == 0 ? mDeliveryNote : mDeliveryNote + "\n" + lastBatchReport;
            }
            String user = PhonePrompt.user(goal, screen, desc, history, lastBatchReport, budget.info(mD.now()), maxElementLines, stateNote);
            if (budget.calls == 0 && !legacyOneStep && GROUND)   // [exec-ground-1124] 开局先定位：在哪一页、差什么，不在起点先回首页
                user = ScreenGround.startNote(resets < ScreenGround.MAX_RESETS) + "\n" + user;
            if (shot != null) user = ScreenGround.userNote(groundShots, mLastTapX, mLastTapY, ScreenGround.blindWhy(screen)) + user;
            if (redactor != null) user = redactor.redact(user);   // ★ borrow-1112：手机号 / 身份证 / 银行卡 / 邮箱 / 验证码换成占位符再发
            budget.onModelCall();
            mH.onStep("思考", stepNo);
            String sys = legacyOneStep ? PhonePrompt.systemLegacy() : PhonePrompt.system();
            if (mika != null) sys = sys + mika.promptAddendum(labels);
            if (labels) sys = sys + PhonePrompt.labelsAddendum();   // ★ a11y-labels
            if (visionOff) sys = PhonePrompt.withoutShot(sys);        // ★ overnight-1119：识屏用不了就不给「要看画面」这条路
            if (shot != null) sys = sys + ScreenGround.addendum();   // [exec-ground-1124]
            String out = shot != null ? ((VisionPlanner) mP).nextWithImage(sys, user, shot) : mP.next(sys, user);
            if (out == null) return finish(res, Status.FAILED, "", "模型没有返回", budget, t0);
            boolean mikaSteps = mika != null && mika.f.dosteps;
            PhonePlan plan = PhonePlan.parse(out, mikaSteps, mikaSteps || shot != null || blind);
            budget.onTurn(turnSig(screen));
            if (plan.kind != PhonePlan.Kind.SHOT) mShotStreak = 0;
            res.trace.add("model#" + budget.calls + " " + plan.kind + (plan.error.length() > 0 ? " err=" + plan.error : "") + " " + clip(out, 300));
            switch (plan.kind) {
                case DONE:
                    return finish(res, Status.DONE, restore(plan.answer), "", budget, t0);
                case NOT_DONE:   // ★ mika-plug（mika.dosteps）：模型如实放弃
                    return finish(res, Status.FAILED, "", plan.answer.length() > 0 ? restore(plan.answer) : "没有完成", budget, t0);
                case ASK: {
                    if (mRec != null) mRec.taint("中途问过用户（回放会悄悄沿用当时的决定）");
                    long w0 = mD.now();
                    String[] ans = new String[1];
                    boolean ok = mH.confirm("需要你决定", restore(plan.answer), ans);
                    budget.pausedMs += mD.now() - w0;
                    if (!ok) return finish(res, Status.STOPPED, "", "用户没有同意：" + plan.answer, budget, t0);
                    history.add("问用户「" + clip(plan.answer, 40) + "」→ " + (ans[0] != null && ans[0].length() > 0 ? ans[0] : "同意"));
                    budget.resetProgress();
                    screen = obs();
                    lastBatchReport = "";
                    continue;
                }
                case SHOT:
                    if (visionOff) {
                        // 识屏用不了：不再截屏重试，告诉模型只能靠读屏结果（不够就如实说做不到或问用户）
                        shotRefused++;
                        lastBatchReport = PhonePrompt.NO_VISION;
                        history.add("（要看屏幕图像，但识屏用不了）");
                        if (shotRefused >= 2) return finish(res, Status.FAILED, "", "这台手机现在看不了屏幕图像（没配识屏 Key 或截屏不可用），读屏结果又不够判断，没法接着点", budget, t0);
                        continue;
                    }
                    // [exec-ground-1124] 真机 7 连 SHOT：给的是文字描述、模型又没有坐标可点，只好一直要。现在下一轮附的是截图本身，
                    //   连着要第 3 次起不再截、回一句别再要，第 4 次停下（不瞎点）
                    mShotStreak++;
                    if (mShotStreak >= ScreenGround.STOP_SHOT_STREAK) {
                        res.trace.add("shot streak stop " + mShotStreak);
                        return finish(res, Status.FAILED, "", ScreenGround.SHOT_STOP, budget, t0);
                    }
                    if (mShotStreak > ScreenGround.MAX_SHOT_STREAK) {
                        res.trace.add("shot refused streak=" + mShotStreak);
                        lastBatchReport = ScreenGround.shotRefused(groundCapable(visionOff));
                        history.add("（又要看画面，已经连着给过了）");
                        continue;
                    }
                    wantShot = true;
                    lastBatchReport = groundCapable(visionOff) ? "（下一轮附屏幕截图，按截图上的位置写 x/y 坐标）" : "（下一轮附屏幕的视觉描述）";
                    continue;
                case COLLECT: {
                    if (mRec != null) mRec.taint("收集列表的步骤不回放");
                    mH.onStep("收集列表", ++stepNo);
                    String got = collect(screen, plan.collectUntil, plan.collectPages, budget);
                    UiTree after = obs();
                    lastBatchReport = "收集结果（逐屏下滑，已去重）：\n" + got + "\n" + UiTree.diff(screen, after, 8);
                    history.add("collect until=" + plan.collectUntil);
                    screen = after;
                    continue;
                }
                case INVALID:
                    lastBatchReport = "上一条输出无效：" + plan.error + "。请按格式输出 JSON。";
                    history.add("无效输出：" + plan.error);
                    continue;
                default:
                    break;
            }
            if (legacyOneStep && plan.steps.size() > 1) {   // 旧行为：只执行第一步
                PhonePlan.Step first = plan.steps.get(0);
                plan.steps.clear();
                plan.steps.add(first);
            }
            // ★ exec-chain P3：模型想用现成的 App 顶替目标（T3 教训：三星计算器顶替 OpenCalc）→ 整批拒掉，逼它先核实目标装没装
            if (plan.kind == PhonePlan.Kind.STEPS && plan.note != null
                    && (plan.note.contains("顶替") || plan.note.contains("先用现有") || plan.note.contains("先用现成的") || plan.note.contains("代替"))) {
                lastBatchReport = "目标物未达成，不许用现有的顶替：先核实目标装了没有，没装就走安装链（去已装的应用商店搜名字安装），不要猜包名、不要直接用别的 App 交差。";
                history.add("（想用现成的顶替，已拒）");
                res.trace.add("substitution rejected: " + clip(plan.note, 80));
                continue;
            }
            // ④ 执行这一批
            BatchResult br = runBatch(plan, screen, budget, stepNo, res);
            stepNo = br.stepNo;
            res.batches++;
            if (br.stopAll) return finish(res, Status.STOPPED, "", mRiskDenied != null ? "用户没有同意：打开 " + mRiskDenied : br.report, budget, t0);
            if (mika != null && mika.stopReason != null) {   // ★ mika-plug：守卫阶梯叫停（StopRules）
                res.trace.add("guard stop " + mika.stopReason);
                return finish(res, Status.FAILED, "", mika.stopReason, budget, t0);
            }
            history.add("第 " + res.batches + " 批：" + br.summary);
            if (history.size() > 12) history.remove(0);
            lastBatchReport = br.report + "\n界面变化：" + UiTree.diff(screen, br.after, 10);
            screen = br.after;
        }
    }

    private TaskBudget.Verdict legacyCheck(TaskBudget b) {
        if (b.calls >= legacyMaxSteps) {
            b.reason = "已走满 " + legacyMaxSteps + " 步";
            return TaskBudget.Verdict.LIMIT;
        }
        return TaskBudget.Verdict.OK;
    }

    static final class BatchResult {
        UiTree after;
        String report = "";
        String summary = "";
        int stepNo;
        boolean stopAll;
        /** ★ smart-replay：执行了几步、有没有被用户拒绝、最后一步的结果说法、条件没等到。 */
        int executed;
        boolean refused, condFailed;
        String lastEffect = "";
    }

    /** 逐步执行；条件不满足 / 界面意外变化（弹窗、换了 App）/ 用户接手 → 提前停，剩下的步交回模型。 */
    BatchResult runBatch(PhonePlan plan, UiTree screen, TaskBudget budget, int stepNo, Result res) {
        BatchResult br = new BatchResult();
        StringBuilder rep = new StringBuilder();
        StringBuilder sum = new StringBuilder();
        UiTree cur = screen;
        int done = 0;
        for (int i = 0; i < plan.steps.size(); i++) {
            PhonePlan.Step s = plan.steps.get(i);
            if (mH.stopRequested() || mRiskDenied != null) {   // [fix-1123-dexec B6] 不允许开高风险 App = 剩下的步作废
                br.stopAll = true;
                br.report = "已停止";
                receipt(res, StepReceipt.Code.STOPPED);
                break;
            }
            String tk = mH.takeoverRequested();
            if (tk != null) {
                rep.append("第 ").append(i + 1).append(" 步前用户接手（").append(tk).append("），剩下的步没做。").append(receipt(res, StepReceipt.Code.USER_TAKEOVER)).append("\n");
                pendingTakeover = tk;
                break;
            }
            boolean bound = false;
            boolean xyTap = s.op.equals("tap") && s.id < 0 && s.x >= 0 && s.y >= 0;
            if (labels && !mReplaying && screen != null && screen.labeled() && (targetsRef(s) || xyTap)) {
                // ★ a11y-labels：动作绑定到模型看的那个快照（快照 ID + 节点键）。第一步前重读一次树；后面的步骤 cur 就是上一步动作后刚读的。
                UiTree fresh = i == 0 ? obs() : cur;
                com.onesay.assistant.v2.a11ylabel.SnapshotBinding.Verdict bv = xyTap
                        ? com.onesay.assistant.v2.a11ylabel.SnapshotBinding.checkPage(screen, fresh, mD.now(), 0)
                        : com.onesay.assistant.v2.a11ylabel.SnapshotBinding.check(screen, s.id, fresh, mD.now(), 0);
                if (bv.refused()) {
                    bindRefused++;
                    refStale++;
                    res.trace.add(bv.trace());
                    if (fresh != null) cur = fresh;
                    rep.append("第 ").append(i + 1).append(" 步 ").append(s).append(" 没执行：").append(StableRead.REF_STALE).append("：").append(bv.reason)
                            .append(receipt(res, StepReceipt.Code.STALE_ELEMENT)).append("\n");
                    break;
                }
                if (bv.ok()) {
                    bound = true;
                    cur = fresh;
                    if (bv.target != null && bv.target.id != s.id) {   // 同一个节点换了编号：按键改绑，不点旧编号
                        res.trace.add("bind rebind [" + s.id + "→" + bv.target.id + "] " + bv.nodeKey);
                        s.id = bv.target.id;
                        bindRebound++;
                    }
                }
            }
            if (!bound && i == 0 && !mReplaying && settle != null && settle.recheckRefs && targetsRef(s) && cur != null && cur.find(s.id) != null) {
                // ★ stable-screen：模型思考的这几秒里界面可能自己变了（加载完、弹窗、列表刷新）。执行前重读一次，
                // 编号还在就按新位置执行；不在了 / 分不清 → 明确报 REF_STALE，把新界面交回模型，不点旧坐标。
                UiTree fresh = obs();
                if (fresh != null) {
                    String stale = StableRead.checkRef(s.id, cur, fresh);
                    UiTree.El was = cur.find(s.id), now = fresh.find(s.id);
                    cur = fresh;
                    if (stale != null) {
                        refStale++;
                        res.trace.add("ref stale [" + s.id + "]");
                        rep.append("第 ").append(i + 1).append(" 步 ").append(s).append(" 没执行：").append(stale).append(receipt(res, StepReceipt.Code.STALE_ELEMENT)).append("\n");
                        break;
                    }
                    if (was != null && now != null && (was.cx() != now.cx() || was.cy() != now.cy())) {
                        refMoved++;
                        res.trace.add("ref moved [" + s.id + "] " + was.cx() + "," + was.cy() + "→" + now.cx() + "," + now.cy());
                    }
                }
            }
            String bad = PhonePlan.validate(s, cur);
            if (bad != null) {
                rep.append("第 ").append(i + 1).append(" 步 ").append(s).append(" 没执行：").append(bad).append(receipt(res, StepReceipt.ofValidate(bad))).append("\n");
                break;
            }
            // ★ P1-6：坐标点（s.id<0）也要过 DeliveryBlock —— 以前只拦 id>=0 的点，模型用坐标点另一个地址就能绕过
            //   「换哪个地址要用户定」。元素经 SensitiveGuard.target() 解析（id / 坐标都走它）。
            if (mDeliveryActive && cur != null && (s.op.equals("tap") || s.op.equals("long"))) {   // ★ fix/chat-vision-1124 第 1 条
                UiTree.El te = SensitiveGuard.target(s, cur);
                String db = DeliveryBlock.tapBlocked(te, mDeliveryChosen, mDeliveryEntryUsed ? null : mDeliveryEntry);
                if (db != null) {
                    res.trace.add("delivery tap blocked [" + s.id + "]");
                    rep.append("第 ").append(i + 1).append(" 步 ").append(s).append(" 没执行：").append(db)
                            .append("。").append(receipt(res, StepReceipt.Code.NEEDS_USER_TAP)).append("\n");
                    break;
                }
                if (te != null && mDeliveryChosen != null && mDeliveryChosen.equals(te.label)) {   // 点的就是用户选的 → 这次换地址做完
                    res.trace.add("delivery chosen tapped");
                    mDeliveryChosen = null;
                    mDeliveryNote = null;
                    mDeliverySeen = null;
                    mDeliveryList = false;
                    mDeliveryEntryUsed = true;
                } else if (te != null && mDeliveryEntry != null && mDeliveryEntry.equals(te.label)) {
                    mDeliveryEntryUsed = true;
                }
            }
            String mustTap = SensitiveGuard.userMustTap(s, cur);
            if (mustTap != null) {   // ★ approve-not-block 硬规则 ①：最终付款按钮机器人不点，批了也不点
                res.trace.add("pay_final_user_tap");
                if (mRec != null) mRec.onSensitive(mustTap);   // 含付款的任务照旧不记成可回放
                rep.append("第 ").append(i + 1).append(" 步 ").append(s).append(" 没执行：").append(mustTap)
                        .append("。我停在这里，你自己点一下就完成了（这一步批了也不会替你点）。").append(receipt(res, StepReceipt.Code.NEEDS_USER_TAP)).append("\n");
                break;
            }
            String sens = SensitiveGuard.check(s, cur);
            if (mika != null) {   // ★ mika-plug（mika.actgate）：RiskGate 补 SensitiveGuard 没拦的发送 / 提交 / 付款 / 删除，屏上有金额按付款问
                String extra = mika.consent(s, cur, sens);
                if (extra != null) sens = extra;
            }
            // ★ borrow-1112：模型自报的风险只能加严（本地判出的永远保留，模型标 none 放不松）
            String merged = RiskLabel.merge(sens, s.risk);
            if (sens == null && merged != null) {
                riskTightened++;
                res.trace.add("risk tightened by model: " + s.risk.id);
            }
            sens = merged;
            if (tainted) {   // ★ borrow-1112：读过外部文字后，发送 / 分享 / 提交类一律确认（防提示注入；记住过、标了 none 都一样）
                String ts = RiskLabel.taintedSendLike(s, cur);
                if (ts != null) {
                    taintConfirms++;
                    res.trace.add("taint confirm (" + taintedBy + ")");
                    sens = sens == null ? ts : sens + "；读过外部内容，发出去前再确认";
                }
            }
            if (sens == null && mForceSens != null) sens = mForceSens;   // ★ smart-replay：录制时判过敏感的步骤，回放时照样确认
            if (mRec != null && sens != null) mRec.onSensitive(sens);
            if (whitelist != null) {   // ★ app-whitelist-1116：白名单分层（只对前台 App 在白名单里的起作用）
                String before = sens;
                wlTask.external = tainted;   // 读过外部内容：之后的外发白名单也不放行（ActionPolicy L3e）
                sens = com.onesay.assistant.v2.whitelist.PhoneWhitelistGate.step(whitelist, wlTask, s, cur, sens);
                if (before != null && sens == null) {
                    wlPassed++;
                    res.trace.add("whitelist pass " + (cur == null ? "" : cur.pkg));
                } else if (sens != null && !sens.equals(before)) {
                    wlAsked++;
                    res.trace.add("whitelist kept confirm " + (cur == null ? "" : cur.pkg));
                    if (mRec != null && before == null) mRec.onSensitive(sens);
                }
            }
            if (sens != null) {
                long w0 = mD.now();
                String[] ans = new String[1];
                boolean ok = mH.confirm("这一步要你确认", sens, ans);
                budget.pausedMs += mD.now() - w0;
                res.trace.add("sensitive " + sens + " → " + (ok ? "允许" : "拒绝"));
                if (!ok) {
                    br.refused = true;
                    rep.append("第 ").append(i + 1).append(" 步 ").append(s).append(" 被用户拒绝（").append(sens).append("），别再尝试这一步。").append(receipt(res, StepReceipt.Code.USER_REFUSED)).append("\n");
                    break;
                }
                UiTree asked = cur;
                cur = obs();   // 用户可能动过
                String staleAfterAsk = settle != null && settle.recheckRefs && targetsRef(s) ? StableRead.checkRef(s.id, asked, cur) : null;
                if (staleAfterAsk != null) {   // ★ stable-screen：确认期间编号失效（换了位置且有同名元素）
                    refStale++;
                    res.trace.add("ref stale after confirm [" + s.id + "]");
                    rep.append("用户确认期间界面变了，第 ").append(i + 1).append(" 步没执行：").append(staleAfterAsk).append(receipt(res, StepReceipt.Code.STALE_ELEMENT)).append("\n");
                    break;
                }
                if (PhonePlan.validate(s, cur) != null) {
                    rep.append("用户确认期间界面变了，第 ").append(i + 1).append(" 步没执行。").append(receipt(res, StepReceipt.Code.STALE_ELEMENT)).append("\n");
                    break;
                }
            }
            String paceSite = mika != null ? mika.paceSite(s, cur) : null;
            if (paceSite != null) {   // ★ mika-plug（mika.pacing）：同一 App 里连着对外动作，像人一样隔一会
                long w = mika.paceWait(paceSite, mD.now());
                if (w > 0) {
                    mH.onStep("稍等", stepNo);
                    long until = mD.now() + w;
                    while (mD.now() < until && !mH.stopRequested()) mD.sleep(Math.min(500, until - mD.now()));
                    res.trace.add("pacing " + w + "ms @" + paceSite);
                }
            }
            mH.onStep(word(s, cur), ++stepNo);
            long a0 = mD.now();
            boolean blindStep = blindNow(cur);   // [exec-ground-1124] 树不可用：动作前记一下画面，之后按画面判断变没变
            mFrameBefore = blindStep ? frameNow() : null;
            String effect = exec(s, cur);
            boolean xyStep = (s.op.equals("tap") || s.op.equals("long")) && s.id < 0 && s.x >= 0 && s.y >= 0;
            mLastTapX = xyStep ? s.x : -1;
            mLastTapY = xyStep ? s.y : -1;
            if (paceSite != null) mika.paceDone(paceSite, mD.now());
            UiTree after;
            String wait;
            mLastUnstable = false;
            mFrameNoChange = false;
            if (s.isWaitUntil()) {   // ★ borrow-1112：等到条件出现 / 消失（复用稳定读屏轮询，期间画面变化记进时间轴）
                Object[] w = waitUntil(s, cur);
                after = (UiTree) w[0];
                wait = (String) w[1];
            } else if (s.hasCondition() || s.waitStable || s.op.equals("wait")) {
                Object[] w = waitFor(s, cur);
                after = (UiTree) w[0];
                wait = (String) w[1];
            } else if (mika != null && mika.f.changewait && mD instanceof MikaDriver) {   // ★ mika-plug：ChangeWait（树版）
                after = lab(((MikaDriver) mD).awaitChange(cur, mIds));
                wait = "";
            } else {
                mD.waitIdle(250, 1500);
                after = observeAfterAction(s.op);
                wait = "";
            }
            if (mLastUnstable && settle != null)
                wait = wait.length() == 0 ? "界面仍在变化（等了 " + settle.maxWaitMs + "ms 没稳定，读的是最后一次）" : wait + "，界面仍在变化";
            if (s.op.equals("launch") && after != null) {   // [exec-ground-1124] 打开后冒出系统弹窗：和开局同一套处理
                UiTree[] box = new UiTree[]{after};
                if (!launchDialog(box, mResolvedLaunch != null ? mResolvedLaunch : s.app, budget)) {
                    br.stopAll = true;
                    br.report = "打开应用时系统弹了提示，你没让我继续";
                    break;
                }
                after = box[0];
            }
            boolean changed = after != null && cur != null && !after.signature().equals(cur.signature());
            if (blindStep && mFrameBefore != null) {   // [exec-ground-1124] 树看不出变化：按画面指纹
                String fa = frameNow();
                boolean fc = ScreenGround.frameChanged(mFrameBefore, fa);
                changed = changed || fc;
                if (xyStep) effect = effect + (fc ? "（画面变了）" : "（画面没变，可能没点中）");
            }
            budget.onAction(s.sig(), changed);
            done++;
            br.lastEffect = effect;
            br.condFailed = wait.startsWith("没等到");
            if (mRec != null && com.onesay.assistant.v2.privacy.Redactor.hasPlaceholder(s.text))
                mRec.taint("输入内容里有隐藏的个人信息（占位符），不记成可回放");
            if (mRec != null) {   // ★ smart-replay：边做边录（cur = 动作前那屏）
                mRec.onExecuted(s, cur, effect, wait, sens);
                mRec.onScreen(after);
            }
            String mk = mika != null ? mika.afterStep(s, cur, after, effect) : "";   // ★ mika-plug：effect + 守卫阶梯 + 卡住建议
            noteTaint(after, res);
            boolean fgAlready = s.op.equals("launch") && effect.startsWith("已打开") && mD instanceof LaunchInfo && ((LaunchInfo) mD).lastLaunchSkipped();
            if (fgAlready) effect = effect + "（本来就在前台，没重新打开）";   // [exec-ground-1124] 已在前台的 launch 直接算成功
            String line = "第 " + (i + 1) + " 步 " + s + " → " + effect + (wait.length() > 0 ? "，" + wait : "") + "（" + (mD.now() - a0) + "ms）" + mk
                    + receipt(res, StepReceipt.ofEffect(s.op, effect, wait, changed || fgAlready));
            rep.append(line).append('\n');
            res.trace.add(line);
            if (sum.length() > 0) sum.append("；");
            sum.append(s).append(" ").append(effect);
            UiTree prev = cur;
            cur = after;
            if (mika != null && mika.stopReason != null) break;   // ★ mika-plug：守卫叫停
            if (wait.startsWith("没等到")) {
                // ★ exec-chain P4：期望文字没等到 ≠ 动作失败。动作本身成功（效果正常）、且没等到的只是文字期望（不是打开/元素类期望）时，
                // 接着做下一步，别整批断掉（T6：输入框的 tap 没等到期望就断，type 永远轮不到）。动作失败或打开类期望没满足时照旧交回模型；
                // 下一步的 unexpected() 检查还在（下一步要点的元素不见了就断）。
                if (!effectOk(effect) || !textExpectOnly(s)) break;
                // 下一步是返回键：它的意思取决于现在在哪一页——期望的页面没到，返回会走错地方，不断批
                // （真机回归：点了只收起搜索框、没等到新页面就不该按返回）。
                if (i + 1 < plan.steps.size() && isBackStep(plan.steps.get(i + 1))) break;
                rep.append("（期望文字没等到，但动作已生效，继续下一步）\n");
            }
            if (blindStep && !changed && !s.op.equals("wait") && !s.isWaitUntil() && !s.op.equals("launch") && !s.op.equals("reset_app")) {   // [exec-ground-1124] 看不见文字、画面也没变：不接着盲点
                if (i < plan.steps.size() - 1) rep.append("画面没变，剩下 ").append(plan.steps.size() - i - 1).append(" 步交回给你，先看新截图再排。\n");
                break;
            }
            boolean last = i == plan.steps.size() - 1;
            if (!last && after != null && prev != null) {
                String why = unexpected(prev, after, s, plan.steps.get(i + 1));
                if (why != null) {
                    rep.append("界面意外变化（").append(why).append("），剩下 ").append(plan.steps.size() - i - 1).append(" 步交回给你重新安排。")
                            .append(receipt(res, StepReceipt.Code.UNEXPECTED_SCREEN)).append("\n");
                    break;
                }
            }
        }
        if (pendingTakeover != null) {
            // 下一轮主循环会处理（Host.takeoverRequested 已经取走，这里放回去）
            reinjectTakeover = pendingTakeover;
            pendingTakeover = null;
        }
        br.after = cur != null ? cur : obs();
        br.executed = done;
        br.report = "执行了 " + done + "/" + plan.steps.size() + " 步" + (done < plan.steps.size() && !br.stopAll ? "（停在第 " + (done + 1) + " 步，这一批没做完）" : "") + "：\n" + rep;
        br.summary = sum.length() > 0 ? clip(sum.toString(), 160) : "没有执行";
        br.stepNo = stepNo;
        return br;
    }

    private String pendingTakeover, reinjectTakeover;

    /** 给 Android 宿主包装用：批内取走的接手请求要在主循环再生效一次。 */
    public String drainReinjectedTakeover() {
        String t = reinjectTakeover;
        reinjectTakeover = null;
        return t;
    }

    String exec(PhonePlan.Step s, UiTree cur) {
        UiTree.El e = s.id >= 0 && cur != null ? cur.find(s.id) : null;
        if (s.op.equals("tap") && e == null && s.x >= 0 && s.y >= 0 && mD instanceof MikaDriver)   // ★ mika-plug：0–999 坐标点
            return ((MikaDriver) mD).tapXY(s.x, s.y) ? "已点击坐标" : "点击失败";
        if (s.op.equals("tap")) return mD.tap(e) ? "已点击" : "点击失败";
        if (s.op.equals("long")) return mD.longPress(e, s.holdMs) ? "已长按" : "长按失败";
        if (s.op.equals("type")) {
            String real = restore(s.text);   // ★ borrow-1112：占位符在本地换回真实值再输入（报告 / 轨迹里仍是占位符）
            String got = mD.type(e, real);
            String r = got == null ? "输入失败" : got.contains(real) ? "已输入" : "输入后读回「" + clip(redactor != null ? redactor.redact(got) : got, 20) + "」";
            if (got != null && s.enter) r += mD.key("enter") ? "，已回车" : "，回车失败";
            return r;
        }
        if (s.op.equals("scroll")) return mD.scroll(e, s.dir) ? "已滚动" : "滚到头了";
        if (s.op.equals("back")) return mD.key("back") ? "已返回" : "返回失败";
        if (s.op.equals("home")) return mD.key("home") ? "已回桌面" : "失败";
        if (s.op.equals("key")) return mD.key(s.key) ? "已按 " + s.key : "按键失败";
        if (s.op.equals("launch")) {
            mResolvedLaunch = null;
            String no = openApp(s.app);   // [chat-1124] 解析名字、核对用户点名的 App（B6 风险确认、exec-1124 C 前台核对照旧）
            return no == null ? "已打开 " + s.app : no;
        }
        if (s.op.equals("swipe")) {
            int w = cur == null ? 1080 : cur.screenW, h = cur == null ? 2220 : cur.screenH;
            boolean ok = s.dir > 0 ? mD.swipe(w / 2, h * 70 / 100, w / 2, h * 30 / 100, 300) : mD.swipe(w / 2, h * 30 / 100, w / 2, h * 70 / 100, 300);
            return ok ? "已滑动" : "滑动失败";
        }
        if (s.op.equals("wait") || s.isWaitUntil()) return "等待";
        if (s.op.equals("reset_app")) return resetApp(s.app, cur);   // [exec-ground-1124]
        if (s.op.equals("settings")) {   // ★ exec-chain P5：直跳系统设置页（不用在设置首页翻找）
            if (!(mD instanceof SettingsOpener)) return "不支持：这台手机打不开设置页";
            try {
                return ((SettingsOpener) mD).openSettings(s.page) ? "已打开设置「" + s.page + "」" : "打开设置「" + s.page + "」失败";
            } catch (Throwable t) {
                return "打开设置「" + s.page + "」失败";
            }
        }
        return "不支持";
    }

    /** 代码侧等待：每次界面安静后读一次屏，看条件成立没有；不是固定 sleep。返回 {after, 说明}。 */
    Object[] waitFor(PhonePlan.Step s, UiTree before) {
        // [exec-ground-1124] 树不可用：文字条件没法判，按画面指纹变没变、稳没稳来等（不当失败）
        if (blindNow(before) && (s.expect.length() > 0 || s.expectGone.length() > 0 || s.waitStable || s.op.equals("wait"))) {
            Object[] fw = waitFrame(s, before, s.op.equals("wait") ? s.timeoutMs : Math.min(s.timeoutMs, ScreenGround.FRAME_WAIT_MS + 2000));
            if (fw != null) return fw;
        }
        long end = mD.now() + s.timeoutMs;
        long w0 = mD.now();
        UiTree t = null;
        String lastSig = null;
        int stable = 0;
        // ★ fast-screen-v2（真机：设置首页的「连接」摘要里本来就有「蓝牙」，点完 223 ms 就判「条件已满足」，
        //   紧接着的返回键在新页面打开前按下去被吞掉）：条件在动作之前就已成立时，还要求界面确实变过一次
        // [exec-ground-1124] 真机 11:59:00：App 本来就在前台、launch 没重新拉起，expect_app 又是它 → 以前要求「界面变过一次」，
        //   树读不到时签名永远不变，白等 5 秒报超时。launch 的「已在前台」本身就是条件满足，不再要求变化。
        boolean preMet = before != null && !s.op.equals("wait")
                && ((s.expect.length() > 0 && before.hasText(s.expect))
                || (s.expectApp.length() > 0 && s.expectApp.equals(before.pkg) && !s.op.equals("launch")));
        String beforeSig = before == null ? null : before.signature();
        boolean changedOnce = false;
        // ★ stable-screen：条件看起来成立时，再确认画面已稳定（读到的不是转场半截），稳定后的那屏仍满足才算数；
        //   waitStable 自己就要求两次一致，wait 步骤之前没有动作，这两种不再额外确认
        boolean confirmStable = settle != null && !s.waitStable && !s.op.equals("wait");
        while (true) {
            mD.waitIdle(s.waitStable ? 500 : 250, 1500);
            t = obs();
            if (t != null && beforeSig != null && !t.signature().equals(beforeSig)) changedOnce = true;
            boolean ok = condMet(s, t, before, preMet, changedOnce);
            if (ok && confirmStable) {
                StableRead.Result<UiTree> sr = settleFrom(t, Math.max(1, end - mD.now()));
                if (sr.value != null) {
                    t = sr.value;
                    if (beforeSig != null && !t.signature().equals(beforeSig)) changedOnce = true;
                }
                ok = condMet(s, t, before, preMet, changedOnce);   // 超时没稳定也按最后一次判（已记 unstable），不拖到条件超时
            }
            if (ok && s.waitStable) {
                String sig = t.signature();
                stable = sig.equals(lastSig) ? stable + 1 : 0;
                lastSig = sig;
                ok = stable >= 1;
            }
            if (ok) return new Object[]{t, (s.hasCondition() ? "条件已满足" : "页面已稳定") + "（等了 " + (mD.now() - w0) + "ms）"};
            if (mD.now() >= end || mH.stopRequested()) break;
            mD.sleep(120);
        }
        return new Object[]{t, "没等到" + cond(s) + "（等了 " + (mD.now() - w0) + "ms）"};
    }

    /**
     * [exec-ground-1124] 按画面等：动作前的画面（{@link #mFrameBefore}，没有就现在截一次）→ 轮询指纹，变了以后再等它稳住；
     * 超时也不算失败，如实写「画面没变 / 还在动」，交给下一轮看截图。看不了画面（拿不到指纹）返回 null，走原来的树等待。
     */
    Object[] waitFrame(PhonePlan.Step s, UiTree before, long capMs) {
        long w0 = mD.now();
        long end = w0 + Math.max(500, capMs);
        String base = mFrameBefore != null ? mFrameBefore : frameNow();
        if (base == null) return null;
        boolean needChange = !s.op.equals("wait");
        String prev = null, f = null;
        boolean changed = false, stable = false;
        while (true) {
            mD.waitIdle(250, 1200);
            f = frameNow();
            if (f == null) break;
            if (ScreenGround.frameChanged(base, f)) changed = true;
            if ((changed || !needChange) && ScreenGround.frameSame(prev, f)) {
                stable = true;
                break;
            }
            prev = f;
            if (mD.now() >= end || mH.stopRequested()) break;
            mD.sleep(150);
        }
        UiTree t = obs();
        long ms = mD.now() - w0;
        if (t != null && s.expectApp.length() > 0 && !s.expectApp.equals(t.pkg) && !(s.op.equals("launch") && s.expectApp.equals(t.pkg)))
            return new Object[]{t, "没等到" + cond(s) + "（等了 " + ms + "ms）"};
        if (t != null && !ScreenGround.treeBlind(t) && (s.expect.length() > 0 || s.expectGone.length() > 0) && condMet(s, t, before, false, true))
            return new Object[]{t, "条件已满足（等了 " + ms + "ms）"};
        String how = f == null ? "看不了画面" : changed ? (stable ? "画面变了、已稳定" : "画面变了、还在动") : needChange ? "画面没变" : stable ? "画面已稳定" : "画面还在动";
        mFrameNoChange = needChange && !changed;
        return new Object[]{t, "读不到界面文字，按画面判断：" + how + "（等了 " + ms + "ms，下一轮看截图确认）"};
    }

    /** 上一次按画面等的结果是「画面没变」（这一批就此交回模型，不接着盲点）。 */
    private boolean mFrameNoChange;

    /** waitFor 的条件判断（拆出来给「稳定后再判一次」复用）。 */
    static boolean condMet(PhonePlan.Step s, UiTree t, UiTree before, boolean preMet, boolean changedOnce) {
        boolean ok = t != null;
        if (ok && preMet && !changedOnce) ok = false;
        // 条件文字本来就在屏上：要求它出现在一个「新」元素里（「连接 · Wi-Fi， 蓝牙」不算，新页面的「蓝牙」开关才算）
        if (ok && s.expect.length() > 0) ok = preMet ? t.hasNewText(s.expect, before) : t.hasText(s.expect);
        if (ok && s.expectGone.length() > 0) ok = !t.hasText(s.expectGone);
        if (ok && s.expectApp.length() > 0) ok = s.expectApp.equals(t.pkg);
        return ok;
    }

    // ------------------------------------------------------------------ ★ smart-replay

    /** 这次任务的录制器（null = 不录：开关关 / 走了回放 / 不录不放）。 */
    private SmartReplay.Recorder mRec;
    /** 正在回放：一批里第一步前不再额外重读核对编号（回放刚读过稳定画面并按特征重新定位过）。 */
    private boolean mReplaying;
    /** 回放的这一步录制时判过敏感：现判不敏感也照样确认。 */
    private String mForceSens;

    static final class ReplayOut {
        UiTree screen;
        String report = "", history = "";
        int stepNo;
        boolean stopAll;
    }

    /**
     * 逐步回放：读稳定画面（StableRead）→ 有没有弹窗 → 比回放指纹 → 按特征重新定位节点 → 走和模型步骤同一个执行口
     * （{@link #runBatch}：校验、敏感确认、代码侧等待）。任何一步不对就停，交还模型（降级）并记一次失败；
     * 按计划停下（输入内容没存原文）或用户拒绝 / 接手不算失败。
     */
    ReplayOut replayPath(SmartReplay.Path path, UiTree screen, TaskBudget budget, int stepNo, Result res) {
        ReplayOut out = new ReplayOut();
        out.stepNo = stepNo;
        UiTree cur = screen;
        boolean stable = settle != null && cur != null;   // 开局那屏：settle 开时已是稳定读到的
        int n = path.steps.size(), k = 0;
        String why = null;
        boolean planned = false, secret = false;
        String extra = "";
        StringBuilder done = new StringBuilder();
        res.trace.add("replay start " + n + " steps");
        for (; k < n; k++) {
            SmartReplay.RStep r = path.steps.get(k);
            if (mH.stopRequested()) {
                out.stopAll = true;
                replayHandoff++;
                replay.handedOff();
                replayNote = "回放中用户停止";
                return out;
            }
            if (!stable || cur == null) cur = replayRead(res);
            stable = false;
            String pop = SmartReplay.popup(r.before, cur);
            if (pop != null) {
                why = pop;
                break;
            }
            String mis = SmartReplay.mismatch(r.before, cur);
            if (mis != null) {
                why = "画面对不上：" + mis;
                break;
            }
            if (r.secret) {
                why = "这一步要输入的内容没有保存（验证码 / 密码 / 个人信息），需要你来填";
                planned = secret = true;
                break;
            }
            int id = -1;
            if (r.target != null) {
                SmartReplay.Found f = SmartReplay.locate(r.target, cur);
                if (f.el == null) {
                    why = f.error;
                    break;
                }
                id = f.el.id;
            }
            PhonePlan plan = new PhonePlan();
            plan.kind = PhonePlan.Kind.STEPS;
            plan.steps.add(r.toStep(id));
            BatchResult br;
            mReplaying = true;
            mForceSens = r.sens;
            try {
                br = runBatch(plan, cur, budget, out.stepNo, res);
            } finally {
                mReplaying = false;
                mForceSens = null;
            }
            out.stepNo = br.stepNo;
            if (br.after != null) cur = br.after;
            if (br.stopAll) {
                out.stopAll = true;
                replayHandoff++;
                replay.handedOff();
                replayNote = "回放中用户停止";
                return out;
            }
            if (reinjectTakeover != null) {
                why = "用户接手";
                planned = true;
                break;
            }
            if (br.refused) {
                why = "用户拒绝了这一步";
                extra = br.report;
                planned = true;
                break;
            }
            if (br.executed == 0 || SmartReplay.failedEffect(br.lastEffect) || br.condFailed) {
                why = "这一步没做成";
                extra = br.report;
                break;
            }
            done.append(k + 1).append(". ").append(r).append(" → ").append(br.lastEffect).append('\n');
            stable = settle != null;
        }
        replaySteps = k;
        out.screen = cur;
        if (why == null) {
            replayHit++;
            replay.succeeded(path.key, true);
            replayNote = "命中：回放了全部 " + n + " 步";
            res.trace.add("replay hit " + n);
            out.history = "按记住的成功步骤回放了全部 " + n + " 步（没有问模型）";
            out.report = "【回放】已按上次成功完成这件事的步骤做完 " + n + " 步：\n" + done
                    + "请看当前界面确认：任务已完成就输出 done（写给用户的结果）；还差什么就接着做。";
            return out;
        }
        if (planned) {
            replayHandoff++;
            if (secret) replay.succeeded(path.key, false);
            else replay.handedOff();
            replayNote = "交还模型（第 " + (k + 1) + " 步：" + why + "）";
            res.trace.add("replay handoff @" + (k + 1) + " " + why);
        } else {
            replayFallback++;
            boolean voided = replay.failed(path.key);
            if (voided) replayVoided++;
            replayNote = "降级（第 " + (k + 1) + " 步：" + why + "）" + (voided ? "，连续失败 " + SmartReplay.MAX_FAILS + " 次，路径已作废" : "");
            res.trace.add("replay fallback @" + (k + 1) + " " + why + (voided ? " voided" : ""));
        }
        out.history = "按记住的步骤回放了 " + k + " 步，第 " + (k + 1) + " 步停下（" + clip(why, 60) + "）";
        out.report = "【回放】按上次成功的步骤回放到第 " + (k + 1) + " 步停下：" + why + "。\n"
                + (k > 0 ? "已经做完的（不要重复）：\n" + done : "还没有做任何一步。\n")
                + (extra.length() > 0 ? extra + "\n" : "")
                + "请从当前界面接着完成任务。";
        return out;
    }

    /** 回放读屏一律用稳定读（settle 关时用默认参数），不稳定也用最后一次（指纹比对会兜住）。 */
    private UiTree replayRead(Result res) {
        StableRead.Params p = settle != null ? settle : StableRead.Params.defaults();
        StableRead.Result<UiTree> r = StableRead.await(mClock, mSource, p);
        if (!r.stable) res.trace.add("replay read unstable " + r.waitedMs + "ms");
        return r.value;
    }

    // ------------------------------------------------------------------ ★ stable-screen

    private Result mRes;
    /** 最近一次 observeAfterAction 超时没稳定。 */
    private boolean mLastUnstable;

    static boolean targetsRef(PhonePlan.Step s) {
        return s.id >= 0 && (s.op.equals("tap") || s.op.equals("long") || s.op.equals("type") || s.op.equals("scroll"));
    }

    private final StableRead.Clock mClock = new StableRead.Clock() {
        @Override public long now() {
            return mD.now();
        }

        @Override public void sleep(long ms) {
            if (ms > 0) mD.sleep(ms);
        }
    };

    private final StableRead.Source<UiTree> mSource = new StableRead.Source<UiTree>() {
        @Override public UiTree read() {
            return obs();
        }

        @Override public String fingerprint(UiTree t) {
            return t.settleFingerprint();
        }
    };

    /** 动作之后的读屏：settle 关 = 读一次（原行为）；开 = 等到连续两次指纹一致，最长 maxWaitMs，超时用最后一次并记 unstable。 */
    UiTree observeAfterAction(String what) {
        mLastUnstable = false;
        if (settle == null) return handleJump(obs());
        StableRead.Result<UiTree> r = StableRead.await(mClock, mSource, settle);
        noteSettle(r, what, Math.max(0, r.reads - 1));
        return handleJump(r.value);
    }

    /**
     * [exec-ground-1124] 打开 pkg 以后读到的这一屏是系统弹窗（前台是系统界面、不是目标 App）：
     * 「打开方式」选择器 → 点目标 App、再点「仅此一次」；别的框不猜 → 请用户处理后点继续（停止 = 返回 false）。
     * 跳转确认框已经由 {@link #handleJump} 处理过。box[0] 换成处理后的新界面。
     */
    boolean launchDialog(UiTree[] box, String pkg, TaskBudget budget) {
        UiTree u = box[0];
        if (!JUMP_GATE || u == null || pkg == null || pkg.length() == 0 || pkg.equals(u.pkg) || !LaunchDialog.systemPkg(u.pkg)) return true;
        String label = appLabel(pkg);
        LaunchDialog.Verdict v = LaunchDialog.classify(u, pkg, label);
        launchDialogs++;
        if (v.kind == LaunchDialog.Kind.CHOOSER) {
            if (mRes != null) mRes.trace.add("launch-dialog chooser " + u.pkg);
            mD.tap(u.find(v.targetId));
            mD.waitIdle(300, 1500);
            UiTree t = obs();
            if (t != null && v.onceId >= 0 && !pkg.equals(t.pkg)) {
                UiTree.El once = t.findText("仅此一次");
                if (once == null) once = t.find(v.onceId);
                if (once != null) mD.tap(once);
                mD.waitIdle(300, 2000);
                t = obs();
            }
            box[0] = t != null ? t : u;
            if (box[0] == null || pkg.equals(box[0].pkg) || !LaunchDialog.systemPkg(box[0].pkg)) return true;
            u = box[0];
            v = LaunchDialog.classify(u, pkg, label);
        }
        if (mRes != null) mRes.trace.add("launch-dialog ask " + u.pkg + " els=" + u.els.size());
        long w0 = mD.now();
        String[] sup = new String[1];
        Resume r = mH.awaitResume(LaunchDialog.askText(label, v.summary), sup);
        if (budget != null) budget.pausedMs += mD.now() - w0;
        if (r == Resume.STOP) return false;
        if (budget != null) budget.resetProgress();
        UiTree t = obs();
        box[0] = t != null ? t : u;
        return true;
    }

    /** 包名 → 用户说的名字（appGuard 认得就用；不认得用包名最后一截，不给模型以外的人看包名）。 */
    String appLabel(String pkg) {
        if (appLabels != null) {
            String l = appLabels.get(pkg);
            if (l != null) return l;
        }
        return "";
    }

    /** [exec-ground-1124] 包名 → 显示名（PhoneHooks 填；null = 不知道）。 */
    public java.util.Map<String, String> appLabels;

    /**
     * [exec-ground-1124] reset_app：退回 App 首页。按返回键（最多 {@link ScreenGround#RESET_BACKS} 次），离开了这个 App 就从桌面重新打开；
     * 返回键按了画面也不动就当已经在顶层。一次任务最多 {@link ScreenGround#MAX_RESETS} 次（卡住循环两次即停）。
     */
    String resetApp(String app, UiTree cur) {
        if (resets >= ScreenGround.MAX_RESETS) return "没退：这次任务已经退回首页 " + resets + " 次了，不再退，按当前画面接着做，或者问用户";
        String pkg = app != null && app.length() > 0 ? app : mTaskPkg != null ? mTaskPkg : cur != null ? cur.pkg : "";
        if (appGuard != null && pkg.length() > 0) {
            String r = appGuard.resolve(pkg);
            if (r != null) pkg = r;
        }
        if (pkg == null || pkg.length() == 0 || LaunchDialog.systemPkg(pkg)) return "没退：不知道要退回哪个 App";
        resets++;
        if (mRes != null) mRes.trace.add("reset_app " + pkg + " #" + resets);
        int backs = 0;
        UiTree t = cur != null ? cur : obs();
        while (backs < ScreenGround.RESET_BACKS && t != null && pkg.equals(t.pkg) && !mH.stopRequested()) {
            String f0 = frameNow(), s0 = t.signature();
            mD.key("back");
            backs++;
            mD.waitIdle(300, 1500);
            t = obs();
            if (t == null || !pkg.equals(t.pkg)) break;
            String f1 = frameNow();
            boolean moved = !t.signature().equals(s0) || ScreenGround.frameChanged(f0, f1);
            if (!moved && f0 != null && f1 != null) break;   // 返回键不动了 = 已经在顶层
        }
        if (t == null || !pkg.equals(t.pkg)) {
            mResolvedLaunch = pkg;
            boolean ok = mD.launch(pkg);
            mD.waitIdle(400, 4000);
            return ok ? "已退回首页（按了 " + backs + " 次返回，退到了外面，重新打开了 " + pkg + "）" : "按了 " + backs + " 次返回，重新打开 " + pkg + " 没成功";
        }
        return "已退回首页（按了 " + backs + " 次返回）";
    }

    /** [fix-1123-dexec B39] 打开 startPkg 后前台是别的包且读不到（null / 不可用）。 */
    static boolean unreadableForeign(UiTree u, String startPkg) {
        if (u == null || !UiTree.Q_UNUSABLE.equals(u.quality())) return false;   // 完全没读到（null）不算：可能只是读屏断了
        return u.pkg != null && u.pkg.length() > 0 && !u.pkg.equals(startPkg);
    }

    /** [fix-1123-dexec B39] 跳转确认框处理开关（测试可关）。 */
    static volatile boolean JUMP_GATE = true;
    private int mJumpDepth;
    private String mGoal = "";
    /** 本次任务里跳转框处理了几次（报告 / 测试用）。 */
    int jumpHandled;

    /**
     * [fix-1123-dexec B39] 动作后读到「是否打开 XX」跳转确认框：要开的是用户点名的 App → 直接点「打开 / 允许」；
     * 别的 → 先问用户（确认卡），同意才点，不同意点「取消」并停下。处理完重新读屏。
     */
    UiTree handleJump(UiTree u) {
        if (!JUMP_GATE || u == null || mJumpDepth >= 2 || mRiskDenied != null) return u;
        java.util.List<String> labels = new java.util.ArrayList<String>(u.els.size());
        for (UiTree.El e : u.els) labels.add(e.label);
        JumpConfirm.Hit h = JumpConfirm.detect(labels);
        if (h == null) return u;
        boolean mine = JumpConfirm.isUserTarget(h.target, mGoal, null);
        boolean ok = mine;
        if (!ok) {
            String[] ans = new String[1];
            ok = mH.confirm("要打开别的应用吗", JumpConfirm.askDetail(h.target), ans);
        }
        jumpHandled++;
        if (mRes != null) mRes.trace.add("jump-confirm " + h.target + " " + (mine ? "user-target" : ok ? "allowed" : "denied"));
        if (ok) {
            mD.tap(u.els.get(h.allowIdx));
        } else {
            if (h.cancelIdx >= 0) mD.tap(u.els.get(h.cancelIdx));
            else mD.key("back");
            mRiskDenied = h.target.length() > 0 ? h.target : "弹框里的应用";
        }
        mD.waitIdle(300, 2500);
        mJumpDepth++;
        try {
            return handleJump(obs());
        } finally {
            mJumpDepth--;
        }
    }

    private StableRead.Result<UiTree> settleFrom(UiTree seed, long capMs) {
        mLastUnstable = false;
        StableRead.Result<UiTree> r = StableRead.await(mClock, mSource, seed, true, settle, capMs);
        noteSettle(r, "wait", r.reads);
        return r;
    }

    private void noteSettle(StableRead.Result<UiTree> r, String what, int extraReads) {
        settleReads += extraReads;
        if (r.stable) return;
        settleUnstable++;
        mLastUnstable = true;
        String line = "settle unstable " + what + " " + r.waitedMs + "ms reads=" + r.reads;
        if (mRes != null) mRes.trace.add(line);
        try {
            SafeLog.w("PhoneAgent", "[PHONE] 读屏 unstable：" + what + " 等了 " + r.waitedMs + "ms、读了 " + r.reads
                    + " 次指纹仍不一致，用最后一次结果");
        } catch (Throwable ignored) {   // JVM 测试没有 Log 时不影响逻辑
        }
    }

    // ------------------------------------------------------------------ ★ borrow-1112：回执 / 污染 / 脱敏 / wait_until

    /** 记一条回执，返回跟在中文说明后面的那一截。 */
    private String receipt(Result res, StepReceipt.Code c) {
        return receipt(res, StepReceipt.of(c));
    }

    private String receipt(Result res, StepReceipt r) {
        if (res != null) res.receipts.add(r);
        return r.tail();
    }

    /** 读到浏览器 / 短信 / 邮件 / 通知栏的界面 = 本轮读过外部文字。 */
    private void noteTaint(UiTree t, Result res) {
        if (whitelist != null) com.onesay.assistant.v2.whitelist.PhoneWhitelistGate.noteScreen(wlTask, t);   // ★ app-whitelist-1116：只记隐私类别
        if (tainted || t == null || !RiskLabel.externalTextPkg(t.pkg)) return;
        tainted = true;
        taintedBy = t.pkg;
        if (res != null) res.trace.add("taint by screen " + t.pkg);
    }

    private String restore(String s) {
        return redactor == null ? s : redactor.restore(s);
    }

    /** wait_until：轮询读屏（每次等画面稳定，复用 {@link StableRead}），直到条件成立或超时（上限 {@link PhonePlan#UNTIL_MAX_MS}）。 */
    Object[] waitUntil(PhonePlan.Step s, UiTree before) {
        if (blindNow(before)) {   // [exec-ground-1124] 树不可用：按画面等，不硬等文字
            Object[] fw = waitFrame(s, before, Math.min(Math.max(500, s.timeoutMs), PhonePlan.UNTIL_MAX_MS));
            if (fw != null) return fw;
        }
        long w0 = mD.now();
        long end = w0 + Math.min(Math.max(500, s.timeoutMs), PhonePlan.UNTIL_MAX_MS);
        StableRead.Params p = settle != null ? settle : StableRead.Params.defaults();
        UiTree prev = before, t = before;
        Set<String> appeared = new LinkedHashSet<String>(), gone = new LinkedHashSet<String>();
        String stopWhy = null;
        while (true) {
            long left = end - mD.now();
            if (left <= 0) break;
            StableRead.Result<UiTree> r = StableRead.await(mClock, mSource, null, false, p, left);
            settleReads += Math.max(0, r.reads - 1);
            if (r.value != null) {
                t = r.value;
                String ch = meanwhileDiff(prev, t, appeared, gone);
                if (ch != null && meanwhile != null) {
                    try {
                        meanwhile.onChange(ch);   // 本机时间轴给用户看，用真实内容（不发给模型）
                    } catch (Throwable ignored) {
                    }
                }
                prev = t;
            }
            if (untilMet(s, t)) return new Object[]{t, "条件已满足（等了 " + (mD.now() - w0) + "ms）" + meanwhileText(appeared, gone)};
            if (mH.stopRequested()) {
                stopWhy = "已停止";
                break;
            }
            String tk = mH.takeoverRequested();
            if (tk != null) {
                pendingTakeover = tk;
                stopWhy = "用户接手";
                break;
            }
            if (mD.now() >= end) break;
            mD.sleep(Math.min(250, Math.max(1, end - mD.now())));
        }
        return new Object[]{t, "没等到" + untilDesc(s) + "（" + (stopWhy != null ? stopWhy + "，" : "") + "等了 " + (mD.now() - w0) + "ms）" + meanwhileText(appeared, gone)};
    }

    static boolean untilMet(PhonePlan.Step s, UiTree t) {
        if (t == null) return false;
        if (s.untilText.length() > 0 && !hasTextAliased(t, s.untilText)) return false;
        if (s.untilGone.length() > 0 && hasTextAliased(t, s.untilGone)) return false;
        if (s.untilEl.length() > 0 && !hasEl(t, s.untilEl)) return false;
        if (s.untilElGone.length() > 0 && hasEl(t, s.untilElGone)) return false;
        return true;
    }

    /** ★ exec-chain P5：文字条件也走设置别名展开（和 untilEl 一样）——等「关于手机」时「我的手机」出现也算。 */
    static boolean hasTextAliased(UiTree t, String w) {
        for (String n : SettingsAlias.namesFor(w)) if (t.hasText(n)) return true;
        return false;
    }

    /** 名字或资源 id（不分大小写）含这个词的元素。 */
    static boolean hasEl(UiTree t, String w) {
        for (String n : SettingsAlias.namesFor(w)) if (hasEl1(t, n)) return true;   // ★ 1123-dui B3：「关于手机」也认「我的手机」等
        return false;
    }

    static boolean hasEl1(UiTree t, String w) {
        String k = w.toLowerCase(java.util.Locale.ROOT);
        for (UiTree.El e : t.els) {
            if (e.label.toLowerCase(java.util.Locale.ROOT).contains(k)) return true;
            if (e.rid != null && e.rid.toLowerCase(java.util.Locale.ROOT).contains(k)) return true;
        }
        return false;
    }

    static String untilDesc(PhonePlan.Step s) {
        StringBuilder b = new StringBuilder();
        if (s.untilText.length() > 0) b.append("「").append(s.untilText).append("」出现");
        if (s.untilGone.length() > 0) b.append(b.length() > 0 ? "、" : "").append("「").append(s.untilGone).append("」消失");
        if (s.untilEl.length() > 0) b.append(b.length() > 0 ? "、" : "").append("元素「").append(s.untilEl).append("」出现");
        if (s.untilElGone.length() > 0) b.append(b.length() > 0 ? "、" : "").append("元素「").append(s.untilElGone).append("」消失");
        return b.toString();
    }

    /** 两屏之间出现 / 消失的文字（记进 appeared / gone，各最多 {@link #MEANWHILE_MAX} 条）；有变化返回一句话，否则 null。 */
    static String meanwhileDiff(UiTree prev, UiTree cur, Set<String> appeared, Set<String> gone) {
        if (prev == null || cur == null) return null;
        Set<String> a = labels(prev), b = labels(cur);
        List<String> in = new ArrayList<String>(), out = new ArrayList<String>();
        for (String x : b) if (!a.contains(x)) in.add(x);
        for (String x : a) if (!b.contains(x)) out.add(x);
        if (in.isEmpty() && out.isEmpty()) return null;
        for (String x : in) if (appeared.size() < MEANWHILE_MAX) appeared.add(x);
        for (String x : out) if (gone.size() < MEANWHILE_MAX) gone.add(x);
        StringBuilder sb = new StringBuilder("等待中画面变化：");
        if (!in.isEmpty()) sb.append("出现").append(quoteList(in, 3));
        if (!out.isEmpty()) sb.append(in.isEmpty() ? "" : "，").append("消失").append(quoteList(out, 3));
        return sb.toString();
    }

    static final int MEANWHILE_MAX = 8;

    static Set<String> labels(UiTree t) {
        Set<String> s = new LinkedHashSet<String>();
        for (UiTree.El e : t.els) if (e.label.length() > 0 && e.label.length() <= 40) s.add(e.label);
        return s;
    }

    static String quoteList(List<String> l, int max) {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < l.size() && i < max; i++) b.append("「").append(clip(l.get(i), 16)).append("」");
        if (l.size() > max) b.append("等 ").append(l.size()).append(" 处");
        return b.toString();
    }

    static String meanwhileText(Set<String> appeared, Set<String> gone) {
        if (appeared.isEmpty() && gone.isEmpty()) return "";
        StringBuilder b = new StringBuilder("；期间画面");
        if (!appeared.isEmpty()) b.append("出现过").append(quoteList(new ArrayList<String>(appeared), MEANWHILE_MAX));
        if (!gone.isEmpty()) b.append(appeared.isEmpty() ? "" : "，").append("消失过").append(quoteList(new ArrayList<String>(gone), MEANWHILE_MAX));
        return b.toString();
    }

    static String cond(PhonePlan.Step s) {
        if (s.expect.length() > 0) return "「" + s.expect + "」出现";
        if (s.expectGone.length() > 0) return "「" + s.expectGone + "」消失";
        if (s.expectApp.length() > 0) return "切到 " + s.expectApp;
        return "页面稳定";
    }

    /** ★ exec-chain P4：这一步的动作效果算不算成功（失败词出现 = 没成功）。 */
    static boolean effectOk(String effect) {
        if (effect == null) return false;
        return effect.indexOf("失败") < 0 && effect.indexOf("打不开") < 0 && effect.indexOf("没打开") < 0
                && effect.indexOf("不支持") < 0 && effect.indexOf("没退") < 0 && effect.indexOf("读回") < 0;
    }

    /** ★ exec-chain P4：没等到的条件是不是纯文字期望（expect / expect_gone / until 文本）。打开类（expect_app）或元素类（untilEl）期望没满足时不算。 */
    static boolean textExpectOnly(PhonePlan.Step s) {
        if (s.expectApp.length() > 0) return false;
        if (s.untilEl.length() > 0 || s.untilElGone.length() > 0) return false;
        return s.expect.length() > 0 || s.expectGone.length() > 0 || s.untilText.length() > 0 || s.untilGone.length() > 0;
    }

    /** ★ exec-chain P4：这一步是不是按返回（op back，或 key back）——意思取决于当前页，期望页面没到时不能接着按。 */
    static boolean isBackStep(PhonePlan.Step s) {
        return s.op.equals("back") || (s.op.equals("key") && "back".equals(s.key));
    }

    /** 下一步之前界面意外变化：换了 App（这一步不是 launch/back/home、下一步也没写 expect_app）或冒出了对话框。 */
    static String unexpected(UiTree prev, UiTree after, PhonePlan.Step s, PhonePlan.Step next) {
        boolean nav = s.op.equals("launch") || s.op.equals("back") || s.op.equals("home") || s.expectApp.length() > 0;
        if (!nav && !prev.pkg.equals(after.pkg) && after.pkg.length() > 0) return "前台换成了 " + after.pkg;
        if (next.id >= 0 && after.find(next.id) == null && !next.op.equals("type")) return "下一步要点的 [" + next.id + "] 不见了";
        for (UiTree.El e : after.els) {
            if (prev.findText(e.label) != null || e.label.length() == 0) continue;
            String l = e.label;
            if (l.equals("允许") || l.equals("拒绝") || l.equals("始终允许") || l.equals("仅在使用中允许") || l.equals("取消") && after.els.size() < 12)
                return "弹出了「" + l + "」对话框";
        }
        return null;
    }

    /** 长列表：逐屏下滑收集新出现的文字（去重），直到看到 until、到底，或页数用完。 */
    String collect(UiTree start, String until, int pages, TaskBudget budget) {
        Set<String> seen = new LinkedHashSet<String>();
        UiTree t = start;
        int p = 0;
        boolean hit = false;
        String why = "页数用完";
        while (t != null) {
            for (UiTree.El e : t.els) if (e.label.length() > 0) seen.add(e.label);
            if (until.length() > 0 && t.hasText(until)) {
                hit = true;
                why = "看到了「" + until + "」";
                break;
            }
            if (p >= pages || mH.stopRequested()) break;
            String tk = mH.takeoverRequested();
            if (tk != null) {
                reinjectTakeover = tk;
                why = "用户接手";
                break;
            }
            String before = t.signature();
            UiTree.El list = null;
            for (UiTree.El e : t.els) if (e.scroll && (list == null || area(e) > area(list))) list = e;
            boolean moved = mD.scroll(list, 1);
            budget.onAction("collect:scroll", true);
            mD.waitIdle(300, 1500);
            t = observeAfterAction("collect");
            p++;
            if (!moved || t == null || t.signature().equals(before)) {
                why = "到底了";
                break;
            }
        }
        StringBuilder b = new StringBuilder();
        b.append("（翻了 ").append(p).append(" 屏，").append(why).append("，共 ").append(seen.size()).append(" 条）\n");
        int k = 0;
        for (String s : seen) {
            if (k++ >= 200) {
                b.append("…\n");
                break;
            }
            b.append("- ").append(clip(s, 50)).append('\n');
        }
        return b.toString();
    }

    static int area(UiTree.El e) {
        return (e.r - e.l) * (e.b - e.t);
    }

    static String word(PhonePlan.Step s, UiTree cur) {
        UiTree.El e = s.id >= 0 && cur != null ? cur.find(s.id) : null;
        String n = e == null ? "" : clip(e.label, 6);
        if (n.length() == 0 && s.x >= 0 && s.target != null && s.target.length() > 0) n = clip(s.target, 6);   // [exec-ground-1124] 坐标点用 target
        if (s.op.equals("reset_app")) return "回首页";
        if (s.op.equals("settings")) return "打开设置";
        if (s.op.equals("tap")) return n.length() > 0 ? "点" + n : "点击";
        if (s.op.equals("type")) return "输入";
        if (s.op.equals("scroll")) return "滚动";
        if (s.op.equals("back")) return "返回";
        if (s.op.equals("launch")) return "打开应用";
        if (s.op.equals("wait")) return "等待";
        return s.op;
    }

    private Result finish(Result r, Status st, String answer, String reason, TaskBudget b, long t0) {
        if (mRec != null && replay != null) {   // ★ smart-replay：成功才存；不能存的写明原因
            if (st == Status.DONE) {
                SmartReplay.Path p = mRec.finish(mD.now());
                if (p != null) {
                    replay.put(p);
                    replayRecorded++;
                    replayNote = "已记下 " + p.steps.size() + " 步";
                    r.trace.add("replay recorded " + p.steps.size() + " steps");
                } else {
                    replayNote = "没记：" + mRec.taint;
                    r.trace.add("replay not recorded: " + mRec.taint);
                }
            } else replayNote = "没记：任务没成功";
            mRec = null;
        }
        r.status = st;
        r.answer = answer == null ? "" : answer;
        r.reason = reason == null ? "" : reason;
        r.modelCalls = b.calls;
        r.actions = b.actions;
        r.ms = mD.now() - t0;
        return r;
    }

    static String clip(String s, int n) {
        if (s == null) return "";
        return s.length() > n ? s.substring(0, n) + "…" : s;
    }
}
