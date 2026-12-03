package com.onesay.assistant.v2.ui.console;

import android.widget.LinearLayout;

import com.onesay.assistant.v2.kernel.ConsoleHost;
import com.onesay.assistant.v2.ui.TtsSpeaker;
import com.onesay.assistant.v2.wake.WakeTuning;

/**
 * [控制台整理第二步 2026-11-05] 原「语音」页拆成两页（同一个类、两种模式，开关和 prefs 键都不变）：
 * 「语音唤醒」= 唤醒手感（短提示音 / 自适应断句）；「朗读」= 回应（语音问就语音答 / 朗读完整回答 / 打字问也读出来 / 回答后接着听 / 显示正在听）。
 * 「思考模式」搬到「模型」页（{@link AdvancedPage}），行为不变（helper 仍在本类）。
 *
 * <p>[console R12] 语音页：回应（语音回复 / 显示「正在听」）→ 唤醒手感（短提示音 / 自适应断句）。
 * 旧控制台「体验实验开关（需真机验证）」的 4 个开关都在这里，prefs 键不变。
 * [mika-route C] 声纹 / 唤醒词监听 / 唤醒提示音三选一已随 KWS 下线删除；提示音固定为方案 A。
 */
final class VoicePage extends Console.BuiltPage {

    static final int MODE_WAKE = 0, MODE_READ = 1, MODE_ALL = 2;
    /** ★ design-1118：基础设置 › 语音（提示音 · 朗读，不含唤醒手感）；高级 › 唤醒手感（只有唤醒手感）。 */
    static final int MODE_BASIC = 3, MODE_FEEL = 4;   // ★ console-align：MODE_ALL =「设置 › 语音」一页（唤醒 + 朗读）
    final int mode;

    /** 语音唤醒页（唤醒手感）。 */
    VoicePage(Console c) {
        this(c, MODE_WAKE);
    }

    VoicePage(Console c, int mode) {
        super(c, mode == MODE_READ ? "朗读" : (mode == MODE_ALL || mode == MODE_BASIC) ? "语音" : mode == MODE_FEEL ? "唤醒手感" : "语音唤醒");
        this.mode = mode;
    }

    /** ★ console-align：「设置 › 语音」一页（唤醒 + 朗读）。 */
    static VoicePage all(Console c) {
        return new VoicePage(c, MODE_ALL);
    }

    /** 朗读页。 */
    static VoicePage read(Console c) {
        return new VoicePage(c, MODE_READ);
    }

        @Override void build(LinearLayout col) {
        final ConsoleKit k = c.kit;
        if (mode == MODE_READ) {
            buildRead(col);
            return;
        }
        final WakeTuning tuning = WakeTuning.get(c.act);
        if (mode != MODE_BASIC) {
        LinearLayout gFeel = k.group(col, "唤醒手感");
        k.switchRow(gFeel, "按下即听", "短提示音 + 边缘光，唤醒那一刻就开始收音；关掉 = 原版「我在」后再说", tuning.shortChime(), new ConsoleHost.Toggle() {
            @Override public void onToggle(boolean on) {
                tuning.setFlag(WakeTuning.K_SHORT_CHIME, on);
            }
        });
        // ★ r2/sysux：「我在」长应答保留为可选项 —— 只在息屏 + 语音唤醒时说，边说边听
        k.switchRow(gFeel, "息屏唤醒时说「我在」", "只在屏幕关着、按键唤醒时说；说的同时已经在听", tuning.wakeAckVoice(), new ConsoleHost.Toggle() {
            @Override public void onToggle(boolean on) {
                tuning.setFlag(WakeTuning.K_WAKE_ACK_VOICE, on);
            }
        });
        // ★ D1（lane-d）：按键唤醒时提示音期间就开始收音（只在按下键之后，不会往前录）
        k.switchRow(gFeel, "抢话不丢字", "按键唤醒时提示音一响就开始收音（只录按键之后的声音）", tuning.keyPreRoll(), new ConsoleHost.Toggle() {
            @Override public void onToggle(boolean on) {
                tuning.setFlag(WakeTuning.K_KEY_PREROLL, on);
            }
        });
        k.switchRow(gFeel, "自适应断句", "短句停 0.7 秒、长句停 0.9 秒就算说完", tuning.adaptiveEndpoint(), new ConsoleHost.Toggle() {
            @Override public void onToggle(boolean on) {
                tuning.setFlag(WakeTuning.K_ADAPTIVE_EP, on);
            }
        });
        }
        if (mode == MODE_FEEL) {
            k.footer(col, "一般不用改：默认就是推荐值。");
            return;
        }
        if (mode == MODE_ALL || mode == MODE_BASIC) buildRead(col);   // ★ console-align：首页「语音」= 唤醒 + 朗读一页（电脑端「语音」同名）
    }

    /** 朗读页：原「语音 › 回应」五个开关原样搬来。 */
    private void buildRead(LinearLayout col) {
        final ConsoleKit k = c.kit;
        final WakeTuning tuning = WakeTuning.get(c.act);
        LinearLayout gReply = k.group(col, "朗读");   // ★ console-align：组名「回应」→「朗读」
        // ★ r2/sysux P1-3：语音问就语音答（默认开）；原「语音回复」开关改管文字发起的回合
        k.switchRow(gReply, "语音问就语音答", "用嘴问的问题，用一句短提示回应（答案在卡片上）", TtsSpeaker.isVoiceTurnReplyEnabled(c.act), new ConsoleHost.Toggle() {
            @Override public void onToggle(boolean on) {
                TtsSpeaker.setVoiceTurnReplyEnabled(c.act, on);
            }
        });
        // ★ r2/voice-templates：默认只说「好了，看屏幕」这类短句；开了才把答案整句读出来（云端音色）
        k.switchRow(gReply, "朗读完整回答", "关：只说短提示，答案看卡片；开：把答案读出来", TtsSpeaker.isFullAnswerEnabled(c.act), new ConsoleHost.Toggle() {
            @Override public void onToggle(boolean on) {
                TtsSpeaker.setFullAnswerEnabled(c.act, on);
            }
        });
        k.switchRow(gReply, "打字问也读出来", "文字输入的问题也用语音回复", TtsSpeaker.isEnabled(c.act), new ConsoleHost.Toggle() {
            @Override public void onToggle(boolean on) {
                TtsSpeaker.setEnabled(c.act, on);
            }
        });
        k.switchRow(gReply, "回答后接着听", "读完自动再听几秒，可以直接追问；说话也能打断播报", tuning.followUp(), new ConsoleHost.Toggle() {
            @Override public void onToggle(boolean on) {
                tuning.setFlag(WakeTuning.K_FOLLOWUP, on);
            }
        });
        k.switchRow(gReply, "显示「正在听 / 识别中」", "面板上实时显示收音状态", tuning.liveState(), new ConsoleHost.Toggle() {
            @Override public void onToggle(boolean on) {
                tuning.setFlag(WakeTuning.K_LIVE_STATE, on);
            }
        });

        k.footer(col, "默认只说「好了，看屏幕」这类短提示，答案在卡片上；开了「朗读完整回答」才把答案读出来。");
    }

                    /** ★ int/1102：思考模式副标题。 */
    static String thinkSub(com.onesay.assistant.v2.net.ThinkingMode.Level l) {
        switch (l) {
            case AGENT: return "多步任务先想再做，问答照旧快答；思考过程不显示、不朗读";
            case ALL: return "问答和多步任务都先想再答，首字会慢几秒；思考过程不显示、不朗读";
            default: return "关：回答最快（默认）";
        }
    }

    }
