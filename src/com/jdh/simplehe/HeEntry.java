package com.jdh.simplehe;

import android.graphics.Typeface;
import android.view.ViewConfiguration;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * 简单鹤音形挂载 3.8-log11。
 *
 * <p>策略：<b>该码下简单鹤的全部候选排在最前，豆包自己的候选原样接在后面</b>，
 * 一个都不删。空格按简单鹤首选上屏。
 *
 * <p>点击对齐：{@code onCandidateBarItemButtonUp} 是 native 方法，
 * 上屏由 libkeyboard.so 按它自己的候选 ID 完成，改 Java 侧的字符串不参与取词。
 * 所以不走"改标签"，而是在上屏边界把结果换成用户按下时看到的那一格：
 *
 * <ul>
 *   <li>候选快照时记录整屏 {@code shown[]}（我们画的）及豆包原生首选；</li>
 *   <li>触摸抬起时读第 2 个参数（实测是被点格子的索引），
 *       目标词 = {@code shown[index]}，同时记下豆包准备上屏的那个词；</li>
 *   <li>在 {@code DoCommit} 和 {@code InputConnectionWrapper.commitText}
 *       两个边界上做替换，前者管 Java 记账，后者管真正落到输入框的文本。</li>
 * </ul>
 *
 * <p>2.7 优化：扁平无对象词库（int[] 编码索引 + 单一 byte[] 池）、精确下标对齐辅助串、
 * 精确 Hook 5 参 DoCommit、跨码清理残留状态、仅放行主进程。
 */
public final class HeEntry implements IXposedHookLoadPackage {
    private static final String TARGET = "com.bytedance.android.doubaoime";
    private static final String KEYBOARD_JNI = TARGET + ".KeyboardJni";
    private static final String IC_WRAPPER = "com.bytedance.android.input.editor.InputConnectionWrapper";
    private static final String MODULE_PKG = "com.jdh.simplehe";
    private static final String DICT_ASSET = "assets/jdh_dict_multi.txt";

    private static final String CONFIG_FILE = "/sdcard/Download/jdh_config";
    private static final String SWITCH_FILE = "/sdcard/Download/jdh_enable";
    private static final String MODE_FILE = "/sdcard/Download/jdh_mode";

    private static final int ARG_WORDS = 2;
    private static final int ARG_AUX_1 = 3;
    private static final int ARG_AUX_2 = 4;
    /** args[5]=originalText 数组（表情包入口点击时 showEmojiView 用的搜索词）。 */
    private static final int ARG_AUX_3 = 5;
    private static final int ARG_CODE = 6;
    /** 渲染类型数组：决定每格渲染成哪种 View（9=手写找字图标+文字），此前一直漏同步。 */
    private static final int ARG_RENDER_TYPE = 7;
    private static final int ARG_IDS = 8;
    private static final int ARG_TYPES = 10;
    private static final int ARG_OFFSETS = 18;
    private static final int ARG_MODE = 27;

    private static final int MODE_DOUBLE_SPELL = 3;
    private static final int FN_KEY_SPACE = 0x03;
    private static final int FN_KEY_STOP = 0x21;

    // ---- 配置 ----
    private static volatile boolean cfgEnabled = true;
    private static volatile boolean cfgMergeAll = true;
    private static volatile boolean cfgMergePrefix = false;
    private static volatile boolean cfgClickFix = true;
    private static volatile boolean cfgSpaceOverride = true;
    private static volatile boolean cfgDebug = true; // 日志版默认开启
    /** 词辅：5 码（4 码双字词 + 第二字 1 个形码字母）时把匹配的词筛到前面；默认开，jdh_config 写 aux5=0 可关。 */
    private static volatile boolean cfgAux5 = true;
    /** 飞键（音节级别名重映射）：打飞键编码（如 qo）时，用标准编码（qia）查词库候选注入，豆包原生候选顺延。默认关，存 jdh_alias_on。 */
    private static volatile boolean cfgAlias = false;
    private static volatile int cfgMinExactLen = 1;
    private static volatile int cfgMaxTotal = 24;
    private static volatile long cfgSpaceTtlMs = 1500L;
    private static volatile long cfgClickTtlMs = 2500L;
    private static volatile boolean cfgTypefaceCache = true;

    // ---- MIUI 字体回退缓存 ----
    /*
     * 背景（实测字节码）：miui.util.TypefaceHelper.checkFallbackFont(Typeface) 是
     * public static synchronized，内部拿 sFontMap.get(weight) 与**入参**比较，
     * 存进去的却是它自己新建的字体对象，两者永不相等，于是每次调用都重新执行
     * createTypeface() -> FontCollection::init()，并且全程持类锁。
     * 豆包键盘滑动时每帧都会走这条路径，帧就被卡住。
     * 这里按「入参实例 + 字重/样式」补一层真正有效的缓存，只让第一次真正构建。
     */
    private static final class TfCacheEntry {
        final WeakReference<Object> in;
        final Object out;
        TfCacheEntry(Object in, Object out) {
            this.in = new WeakReference<>(in);
            this.out = out;
        }
        boolean matches(Object candidate) {
            return candidate != null && in.get() == candidate;
        }
    }

    private static final Map<String, TfCacheEntry> TF_CACHE = new HashMap<>();
    private static int tfCacheHits;
    private static int tfCacheMiss;

    // ---- 扁平词库（仅 3 个基本类型数组，避免 50 万常驻堆对象拖慢 GC） ----
    private static final class FlatDict {
        final int[] keys;     // 升序排列的编码打包值（每字母 5 bit，支持 1~6 码）
        final long[] meta;    // 高 44 bit: pool 起始偏移；低 20 bit: 字节长度
        final byte[] pool;    // 连续 UTF-8 词串池（词间单空格分隔）
        final int maxCodeLen;

        FlatDict(int[] keys, long[] meta, byte[] pool, int maxCodeLen) {
            this.keys = keys;
            this.meta = meta;
            this.pool = pool;
            this.maxCodeLen = maxCodeLen;
        }

        int size() {
            return keys.length;
        }

        String[] get(String code) {
            int key = packCode(code);
            if (key < 0) return null;
            int idx = Arrays.binarySearch(keys, key);
            if (idx < 0) return null;
            long m = meta[idx];
            int start = (int) (m >>> 20);
            int len = (int) (m & 0xFFFFFL);
            if (len <= 0) return null;
            String raw = new String(pool, start, len, StandardCharsets.UTF_8);
            return splitBySpace(raw);
        }

        String[] getPrefix(String code) {
            for (int len = code.length() - 1; len >= 1; len--) {
                String[] value = get(code.substring(0, len));
                if (value != null) return value;
            }
            return null;
        }
    }

    private static volatile FlatDict dict;

    // ---- 单帧缓存：豆包常对同一编码反复重发快照，避免每次重新解串/分配 ----
    private static volatile FlatDict cacheDict;
    private static volatile String cacheCode = "";
    private static volatile String[] cacheMine;
    private static volatile boolean cacheExact;

    /** 一帧画面：原子保存当前编码、简单鹤合并列表及豆包原生首选。 */
    private static final class Paint {
        final String code;
        final String[] shown;
        final int own;
        /** 简单鹤候选在 shown 里的起始下标（四码单字让位时为 1）。 */
        final int ownStart;
        final String engineFirst;
        /** 合并格下标 -> 豆包原生候选下标（-1=该格是模块注入的简单鹤词，原生无对应候选）。 */
        final int[] origIdx;

        Paint(String code, String[] shown, int own, int ownStart, String engineFirst, int[] origIdx) {
            this.code = code;
            this.shown = shown;
            this.own = own;
            this.ownStart = ownStart;
            this.engineFirst = engineFirst;
            this.origIdx = origIdx;
        }

        String first() {
            return shown[0];
        }
    }

    /** 词辅：上一帧 4 码快照的豆包候选（豆包 5 码候选常会丢掉一些 4 码里有的词，如 wjmw 的「碗妹」） */
    private static volatile String auxBaseCode = "";
    private static volatile String[] auxBaseWords;
    /** 4 码时豆包 mode=0 大列表（27格）的候选，也作为 5 码词辅的补充来源（如 李昱）。 */
    private static volatile String[] auxBaseExtra;
    /** 最近一次 mode=0 大列表快照的编码/候选（如 5 码时才有大列表：liyuv 27格里的「李昱」）。 */
    private static volatile String auxBigCode;
    private static volatile String[] auxBigWords;
    private static volatile int[] auxBaseRt;
    private static volatile Paint lastPaint;
    /** 豆包切到 mode=0 的「大列表」快照后：这段时间点击直接交还豆包原生处理（按它自己的列表上屏）。 */
    private static volatile boolean auxNativeClick;
    private static volatile int paintMode = -1;

    /** 本次点击待对齐：豆包会给出的词 → 用户看到的那一格。 */
    private static volatile String clickOrigin = "";
    private static volatile String clickTarget = "";
    private static volatile long clickAt;
    /** 覆盖键/劫持重放期间强制指定的对齐词（null/空=用当前格显示词）。 */
    private static volatile String forcedClickTarget = "";
    private static volatile boolean spaceArmed;
    private static volatile long spaceAt;
    private static volatile int lastMode = -1;

    // ---- 快照新鲜度：防止"打完新码、候选栏还没刷新就按空格"上屏上一码的词 ----
    /** 最近一次 setComposingText 写入的编码串（豆包实际接受的输入）。 */
    private static volatile String lastComposing = "";
    private static volatile long composingAt;
    /** 最近一帧快照的时间，用于诊断"空格时快照有多旧"。 */
    private static volatile long snapshotAt;
    /** 最近一次点候选的时间（任何点击，含点豆包自带格），用于区分"点击上屏"和"空格上屏"。 */
    private static volatile long lastTapAt;
    /** 最近一次 armSpace 请求时间（任何空格/回车外触发都记，用于兜底确认"确实按过空格键"）。 */
    private static volatile long lastArmAt;
    /** 保护窗口：输入变化后多久内认为快照可能落后；0 表示关闭该保护。 */
    private static volatile long cfgStaleGuardMs = 100L;

    // ---- 点击判定打点（排查"单击被当成长按"） ----
    /** 按下时刻（onCandidateBarItemButtonDown 捕获），0 表示没捕获到 DOWN。 */
    private static volatile long lastDownAt;
    private static volatile Method downMethodRef;
    /** 最近一次键盘区触摸（用于识别回车键：右下角）。 */
    private static volatile long lastKbTouchAt;
    private static volatile float lastKbTouchX, lastKbTouchY;
    private static volatile int lastKbTouchW, lastKbTouchH;
    /** 系统长按阈值，来自 ViewConfiguration，受过无障碍"按住延迟"等设置影响。 */
    private static volatile int longPressTimeout = -1;
    /** 本帧候选的 ID / 类型数组（与豆包实际收到的那份一致），用于日志。 */
    private static volatile int[] lastIds;
    private static volatile int[] lastTypes;

    // ---- [feat] 候选覆盖键（逗号键上盖「2」，中英键上盖「3」） ----
    private static volatile java.lang.ref.WeakReference<android.view.View> kbViewRef;
    private static volatile Class<?> keyboardClassRef;
    private static volatile Method candUpMethodRef;
    /** 最近一次真实点候选时的 12 个参数，作为调用 onCandidateBarItemButtonUp 的模板。 */
    private static volatile Object[] candUpTemplate;
    private static android.view.View overlayBtn2;
    private static android.view.View overlayBtn3;
    private static volatile int overlayShownCount = -1;
    /** 豆包功能菜单（ToolboxKeyboardView）是否显示中：显示期间强制隐藏/压制覆盖键 2/3。 */
    private static volatile boolean toolboxPanelVisible = false;
    private static android.os.Handler uiHandler;
    /** 候选栏最近一次快照的原始编码/原始候选（含模块未注入的长编码状态）。 */
    private static volatile String barCode = "";
    private static volatile String[] barWords;
    private static volatile int[] barOrigIdx;
    /** 最近一次快照的豆包原生候选词（merge 前的 args[2]），用于判断某格是否被模块改写过。 */
    private static volatile String[] origWords;
    /** 覆盖键/劫持点击自己调用 onCandidateBarItemButtonUp 时置位，避免 onCandidateUp 递归劫持。 */
    private static volatile boolean selfInvokingCandidate;
    /** 劫持点击时让回灌的 args[1]/args[2] 用 id=0（普通词候选分支），避开某些 id 被 native 当特殊候选不直接上屏。 */
    private static volatile boolean hijackUseZeroId;
    /** 最近一次真实 executeCommit 的参数模板（含 schema 等对象），用于劫持点击直接提交。 */
    private static volatile Object[] execCommitTemplate;
    private static volatile Method playKeyClickMethod;
    private static volatile Method getCurrentKbdTypeMethod;
    private static volatile Method getKeyboardJniMethod;
    private static volatile Method hasPreeditMethod;
    /** 覆盖键当前配色（跟豆包 skin 深浅色）。 */
    private static volatile int overlayBgColor = 0xFFFFFFFF;
    private static volatile int overlayPressedColor = 0xFFBDC2C8;
    private static volatile int overlayTextColor = 0xFF000000;
    private static volatile android.graphics.Typeface overlayTypeface;

    /** 分段选词态：点击候选后若未上屏且剩余编码缩短，说明豆包正处于长句/分段选词，后续尾段交还豆包。 */
    private static volatile int lastSnapshotCodeLen;
    private static volatile boolean pendingPartialClick;
    private static volatile int clickedCodeLen;
    private static volatile boolean inPartialSelection;

    private static final Set<String> longSamples = new HashSet<>();
    private static Field asrFlag;

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lp) {
        if (lp == null || !TARGET.equals(lp.packageName)) return;
        // 主进程挂全部 Hook；设置页是独立进程 com...:Setting，只挂「关于」页的 23 互换开关
        boolean mainProc = lp.processName == null || TARGET.equals(lp.processName);
        boolean settingProc = lp.processName != null && lp.processName.endsWith(":Setting");
        if (!mainProc && !settingProc) return;
        if (settingProc) {
            HeLog.initAndReport("INIT");
            HeLog.f("INIT", "设置进程(:Setting) 挂载关于页开关");
            hookAboutSwapSetting(lp.classLoader);
            return;
        }

        HeLog.initAndReport("INIT");
        loadConfig();
        HeLog.f("INIT", "豆包自定义词库 4.0 | 进程=" + lp.processName
                + " 开关=" + (cfgEnabled ? "ON" : "OFF")
                + " 全塞=" + (cfgMergeAll ? "ON" : "OFF")
                + " 上限=" + cfgMaxTotal
                + " 点击对齐=" + (cfgClickFix ? "ON" : "OFF")
                + " 空格替换=" + (cfgSpaceOverride ? "ON" : "OFF"));

        try {
            longPressTimeout = ViewConfiguration.getLongPressTimeout();
            HeLog.f("INIT", "系统长按阈值=" + longPressTimeout + "ms（无障碍「按住延迟」等设置会影响它）");
        } catch (Throwable t) {
            HeLog.f("ERR", "读取长按阈值失败: " + t);
        }

        if (!cfgEnabled) {
            HeLog.f("INIT", "总开关关闭，未安装任何 Hook");
            return;
        }

        // [常用语接口版] 候选数据改由 native 常用语接口提供（CpNative 虚拟常用语注入，libshell lookup hook）。
        // 原版内置词库合并注入（startDictLoader -> notifyCandidateBarSnapshot merge）停用：
        // dict 保持 null，onSnapshot 仍按原版记录快照，其余原版 Hook（点击/空格/回车/覆盖键等）全部保留。
        // startDictLoader();

        try {
            Class<?> keyboard = Class.forName(KEYBOARD_JNI, false, lp.classLoader);
            keyboardClassRef = keyboard;
            try {
                candUpMethodRef = keyboard.getDeclaredMethod("onCandidateBarItemButtonUp",
                        int.class, int.class, int.class, String.class, String.class, String.class,
                        String.class, int.class, int.class, boolean.class, boolean.class, Runnable.class);
                candUpMethodRef.setAccessible(true);
            } catch (Throwable t) {
                HeLog.f("ERR", "定位 onCandidateBarItemButtonUp 失败: " + t);
            }
            hookCandidateBar(keyboard);
            hookKeyEvents(keyboard);
            hookKeyboardSwitch(keyboard);
            hookUpdateComposition(keyboard);
            hookMoreCandidatePanel(keyboard);
            hookSpaceKey(keyboard);
            hookDoCommit(keyboard);
            hookCandidateTouch(keyboard);
            hookEmojiView(keyboard);
            initAsrFlag(keyboard);
            HeLog.f("INIT", "Hook 安装完成");
        } catch (Throwable t) {
            HeLog.f("ERR", "定位 KeyboardJni 失败: " + t);
        }

        hookCommitText(lp.classLoader);
        hookKeyboardTouch(lp.classLoader);
        hookToolboxPanel();
        hookImeLifecycle(lp.classLoader);
        installTypefaceCache(lp.classLoader);
        hookLoginForceSms(lp.classLoader);
        hookAboutSwapSetting(lp.classLoader);
    }

    private static volatile boolean overlaySwapApplied = false;
    private static volatile boolean overlaySwapAppliedInit = false;

    private static android.content.Context appCtx() {
        try {
            Class<?> at = Class.forName("android.app.ActivityThread");
            Object app = at.getMethod("currentApplication").invoke(null);
            if (app instanceof android.content.Context) return (android.content.Context) app;
            Object thread = at.getMethod("currentActivityThread").invoke(null);
            if (thread != null) {
                Object a2 = at.getField("mInitialApplication").get(thread);
                if (a2 instanceof android.content.Context) return (android.content.Context) a2;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static volatile boolean swap23Cached = false;
    private static volatile long swap23Mtime = -1;
    private static volatile boolean overlayOnCached = false;
    private static volatile long overlayOnMtime = -1;

    /** 覆盖键 2/3 总开关（默认关闭），存应用 files 目录 jdh_overlay_on（跨 :Setting/主进程）。 */
    private static boolean isOverlayEnabled() {
        try {
            android.content.Context c = appCtx();
            if (c == null) return overlayOnCached;
            java.io.File f = new java.io.File(c.getFilesDir(), "jdh_overlay_on");
            long mt = f.exists() ? f.lastModified() : 0L;
            if (mt != overlayOnMtime) {
                overlayOnMtime = mt;
                if (mt == 0L) { overlayOnCached = false; return false; }
                byte[] b = new byte[4];
                int n;
                try (java.io.FileInputStream in = new java.io.FileInputStream(f)) { n = in.read(b); }
                overlayOnCached = n > 0 && b[0] == '1';
            }
            return overlayOnCached;
        } catch (Throwable ignored) {
            return overlayOnCached;
        }
    }

    private static void setOverlayEnabled(android.content.Context ctx, boolean v) {
        try {
            if (ctx == null) ctx = appCtx();
            if (ctx == null) return;
            java.io.File f = new java.io.File(ctx.getFilesDir(), "jdh_overlay_on");
            try (java.io.FileOutputStream out = new java.io.FileOutputStream(f)) {
                out.write(v ? '1' : '0');
            }
            overlayOnCached = v;
            overlayOnMtime = f.lastModified();
        } catch (Throwable ignored) {
        }
    }

    /** 覆盖键 23 互换（默认 false：左2右3；true：左3右2），存应用 files 目录 jdh_swap23（跨 :Setting/主进程）。 */
    private static boolean isSwap23Enabled() {
        try {
            android.content.Context c = appCtx();
            if (c == null) return swap23Cached;
            java.io.File f = new java.io.File(c.getFilesDir(), "jdh_swap23");
            long mt = f.exists() ? f.lastModified() : 0L;
            if (mt != swap23Mtime) {
                swap23Mtime = mt;
                if (mt == 0L) { swap23Cached = false; return false; }
                byte[] b = new byte[4];
                int n;
                try (java.io.FileInputStream in = new java.io.FileInputStream(f)) { n = in.read(b); }
                swap23Cached = n > 0 && b[0] == '1';
            }
            return swap23Cached;
        } catch (Throwable ignored) {
            return swap23Cached;
        }
    }

    private static void setSwap23Enabled(android.content.Context ctx, boolean v) {
        try {
            if (ctx == null) ctx = appCtx();
            if (ctx == null) return;
            java.io.File f = new java.io.File(ctx.getFilesDir(), "jdh_swap23");
            try (java.io.FileOutputStream out = new java.io.FileOutputStream(f)) {
                out.write(v ? '1' : '0');
            }
            swap23Cached = v;
            swap23Mtime = f.lastModified();
        } catch (Throwable ignored) {
        }
    }

    private static volatile boolean aux5OnCached = true;
    private static volatile long aux5OnMtime = -1;

    /** 词辅开关（默认开），存应用 files 目录 jdh_aux5_on（跨 :Setting/主进程）。 */
    private static boolean isAux5On() {
        try {
            android.content.Context c = appCtx();
            if (c == null) return aux5OnCached;
            java.io.File f = new java.io.File(c.getFilesDir(), "jdh_aux5_on");
            long mt = f.exists() ? f.lastModified() : 0L;
            if (mt != aux5OnMtime) {
                aux5OnMtime = mt;
                if (mt == 0L) { aux5OnCached = true; return true; }
                byte[] b = new byte[4];
                int n;
                try (java.io.FileInputStream in = new java.io.FileInputStream(f)) { n = in.read(b); }
                aux5OnCached = n > 0 && b[0] == '1';
            }
            return aux5OnCached;
        } catch (Throwable ignored) {
            return aux5OnCached;
        }
    }

    /** 飞键开关（默认关），存应用 files 目录 jdh_alias_on（跨 :Setting/主进程）。 */
    private static volatile boolean aliasOnCached = false;
    private static volatile long aliasOnMtime = -1;

    private static boolean isAliasEnabled() {
        try {
            android.content.Context c = appCtx();
            if (c == null) return aliasOnCached;
            java.io.File f = new java.io.File(c.getFilesDir(), "jdh_alias_on");
            long mt = f.exists() ? f.lastModified() : 0L;
            if (mt != aliasOnMtime) {
                aliasOnMtime = mt;
                if (mt == 0L) { aliasOnCached = false; return false; }
                byte[] b = new byte[4];
                int n;
                try (java.io.FileInputStream in = new java.io.FileInputStream(f)) { n = in.read(b); }
                aliasOnCached = n > 0 && b[0] == '1';
            }
            return aliasOnCached;
        } catch (Throwable ignored) {
            return aliasOnCached;
        }
    }

    private static void setAliasEnabled(android.content.Context ctx, boolean v) {
        try {
            if (ctx == null) ctx = appCtx();
            if (ctx == null) return;
            java.io.File f = new java.io.File(ctx.getFilesDir(), "jdh_alias_on");
            try (java.io.FileOutputStream out = new java.io.FileOutputStream(f)) {
                out.write(v ? '1' : '0');
            }
            aliasOnCached = v;
            aliasOnMtime = f.lastModified();
        } catch (Throwable ignored) {
        }
    }

    /** 飞键映射表文件名。 */
    private static final String ALIAS_FILE = "jdh_alias.txt";

    /** 飞键映射表缓存。格式：每行 飞键编码=标准编码，如 qo=qia。空表返回空 Map。 */
    private static volatile java.util.HashMap<String, String> aliasMap;
    private static volatile long aliasMapMtime = -1;

    /** 查询飞键映射：飞键编码 -> 标准编码。未命中返回 null。 */
    private static String aliasStdCode(android.content.Context ctx, String aliasCode) {
        try {
            if (ctx == null) return null;
            if (!isAliasEnabled()) return null;
            java.io.File f = new java.io.File(ctx.getFilesDir(), ALIAS_FILE);
            long mt = f.exists() ? f.lastModified() : 0L;
            if (mt != aliasMapMtime) {
                aliasMapMtime = mt;
                aliasMap = loadAliasMap(f);
            }
            if (aliasMap == null) return null;
            String std = aliasMap.get(aliasCode);
            return (std != null && !std.isEmpty()) ? std : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    /**
     * 飞键整串合成：当 code 的每 2 字母都是一个飞键音节时，逐音节查词库首选并拼接成句子候选。
     * 例：qoqoqo -> 恰恰恰。任一音节非飞键或词库查不到则返回 null（不介入）。
     */
    private static String composeAliasSentence(String code) {
        try {
            if (code == null || code.length() < 4 || (code.length() & 1) != 0) return null;
            android.content.Context ctx = appCtx();
            if (ctx == null) return null;
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < code.length(); i += 2) {
                String syl = code.substring(i, i + 2);
                if (aliasStdCode(ctx, syl) == null) return null;
                String[] cands = DictManager.lookupBin(ctx, syl);
                if (cands == null || cands.length == 0) return null;
                String w = cands[0];
                if (w == null || w.isEmpty()) return null;
                sb.append(w);
            }
            return sb.toString();
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static java.util.HashMap<String, String> loadAliasMap(java.io.File f) {
        java.util.HashMap<String, String> m = new java.util.HashMap<>();
        try {
            if (!f.exists() || f.length() == 0) return m;
            byte[] b;
            try (java.io.FileInputStream in = new java.io.FileInputStream(f)) {
                b = readAllBytes(in);
            }
            if (b == null) return m;
            String txt = new String(b, java.nio.charset.StandardCharsets.UTF_8);
            for (String line : txt.split("\n")) {
                line = line.trim();
                if (line.isEmpty() || line.startsWith("#") || line.startsWith(";")) continue;
                int eq = line.indexOf('=');
                if (eq <= 0 || eq + 1 >= line.length()) continue;
                String alias = line.substring(0, eq).trim().toLowerCase();
                String std = line.substring(eq + 1).trim().toLowerCase();
                if (alias.isEmpty() || std.isEmpty()) continue;
                // 只接受纯字母/数字/单引号/空格的编码
                if (!isTypingCode(alias) || !isTypingCode(std)) continue;
                m.put(alias, std);
            }
        } catch (Throwable ignored) {
        }
        return m;
    }

    private static byte[] readAllBytes(java.io.InputStream in) {
        try {
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            return bos.toByteArray();
        } catch (Throwable t) {
            return null;
        }
    }

    /** 写入飞键映射表（每行 飞键编码=标准编码）。 */
    public static void setAliasMap(android.content.Context ctx, java.util.List<String[]> pairs) {
        try {
            if (ctx == null) ctx = appCtx();
            if (ctx == null || pairs == null) return;
            java.io.File f = new java.io.File(ctx.getFilesDir(), ALIAS_FILE);
            StringBuilder sb = new StringBuilder();
            for (String[] pair : pairs) {
                if (pair == null || pair.length < 2) continue;
                sb.append(pair[0].trim().toLowerCase()).append('=').append(pair[1].trim().toLowerCase()).append('\n');
            }
            try (java.io.FileOutputStream out = new java.io.FileOutputStream(f)) {
                out.write(sb.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
            }
            aliasMapMtime = -1;
        } catch (Throwable ignored) {
        }
    }

    /** 读取飞键映射表（供设置页展示）。 */
    public static java.util.List<String[]> getAliasMap(android.content.Context ctx) {
        java.util.List<String[]> list = new java.util.ArrayList<>();
        try {
            if (ctx == null) ctx = appCtx();
            if (ctx == null) return list;
            java.io.File f = new java.io.File(ctx.getFilesDir(), ALIAS_FILE);
            if (!f.exists() || f.length() == 0) return list;
            byte[] b;
            try (java.io.FileInputStream in = new java.io.FileInputStream(f)) {
                b = readAllBytes(in);
            }
            if (b == null) return list;
            String txt = new String(b, java.nio.charset.StandardCharsets.UTF_8);
            for (String line : txt.split("\n")) {
                line = line.trim();
                if (line.isEmpty() || line.startsWith("#") || line.startsWith(";")) continue;
                int eq = line.indexOf('=');
                if (eq <= 0 || eq + 1 >= line.length()) continue;
                list.add(new String[]{line.substring(0, eq).trim(), line.substring(eq + 1).trim()});
            }
        } catch (Throwable ignored) {
        }
        return list;
    }

    private static void setAux5On(android.content.Context ctx, boolean v) {
        try {
            if (ctx == null) ctx = appCtx();
            if (ctx == null) return;
            java.io.File f = new java.io.File(ctx.getFilesDir(), "jdh_aux5_on");
            try (java.io.FileOutputStream out = new java.io.FileOutputStream(f)) {
                out.write(v ? '1' : '0');
            }
            aux5OnCached = v;
            aux5OnMtime = f.lastModified();
        } catch (Throwable ignored) {
        }
    }

    private static android.widget.TextView makeOverlayPill(android.content.Context ctx, boolean dark,
                                                           String text, float d) {
        android.widget.TextView tv = new android.widget.TextView(ctx);
        tv.setText(text);
        tv.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 12);
        tv.setGravity(android.view.Gravity.CENTER);
        int ph = Math.round(12f * d), pv = Math.round(5f * d);
        tv.setPadding(ph, pv, ph, pv);
        tv.setClickable(true);
        return tv;
    }

    private static void applyOverlayPillState(android.widget.TextView tv, boolean selected, boolean dark) {
        if (tv == null) return;
        float d = tv.getResources().getDisplayMetrics().density;
        android.graphics.drawable.GradientDrawable bg = new android.graphics.drawable.GradientDrawable();
        bg.setCornerRadius(8f * d);
        if (selected) {
            bg.setColor(dark ? 0xFF6F89F8 : 0xFF4D6DF6);
            tv.setTextColor(0xFFFFFFFF);
            tv.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        } else {
            bg.setColor(dark ? 0xFF2C2C2E : 0xFFF0F0F2);
            tv.setTextColor(dark ? 0xFFAEAEB2 : 0xFF666666);
            tv.setTypeface(android.graphics.Typeface.DEFAULT);
        }
        tv.setBackground(bg);
    }

    private static android.view.View findVersionItem(android.view.View v) {
        try {
            if (v.getClass().getName().contains("OListItem")) return v;
            if (v instanceof android.view.ViewGroup) {
                android.view.ViewGroup g = (android.view.ViewGroup) v;
                for (int i = 0; i < g.getChildCount(); i++) {
                    android.view.View r = findVersionItem(g.getChildAt(i));
                    if (r != null) return r;
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    /** 在豆包输入法「设置-关于」版本项下面插入一张原生卡片样式的「覆盖键 23 互换」开关。 */
    /** 把关于页标题栏下面的内容 LinearLayout 包进 ScrollView，让插入卡片后可上下滑。 */
    private static void ensureAboutScrollable(final android.view.View root,
                                              final android.content.Context ctx) {
        try {
            if (!(root instanceof android.view.ViewGroup)) return;
            android.view.ViewGroup rg = (android.view.ViewGroup) root;
            if (rg.getChildCount() < 2) return;
            android.view.View child1 = rg.getChildAt(1);
            if (child1 instanceof android.widget.ScrollView) return;
            if (!(child1 instanceof android.view.ViewGroup)) return;
            android.widget.ScrollView sv = new android.widget.ScrollView(ctx);
            sv.setTag("jdh_about_scroll");
            sv.setFillViewport(true);
            sv.setClipToPadding(false);
            android.view.ViewGroup.LayoutParams olp = child1.getLayoutParams();
            if (olp instanceof android.widget.LinearLayout.LayoutParams) {
                olp.height = android.view.ViewGroup.LayoutParams.WRAP_CONTENT;
            }
            rg.removeViewAt(1);
            sv.addView(child1, new android.widget.FrameLayout.LayoutParams(
                    android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                    android.view.ViewGroup.LayoutParams.WRAP_CONTENT));
            android.widget.LinearLayout.LayoutParams slp = new android.widget.LinearLayout.LayoutParams(
                    android.view.ViewGroup.LayoutParams.MATCH_PARENT, 0);
            slp.weight = 1f;
            rg.addView(sv, 1, slp);
            HeLog.f("ABOUT", "已给关于页内容包上 ScrollView");
        } catch (Throwable t) {
            HeLog.f("ERR", "关于页包 ScrollView 失败: " + t);
        }
    }

    private static void hookAboutSwapSetting(final ClassLoader loader) {
        try {
            Class<?> af = Class.forName("com.bytedance.android.input.fragment.settings.AboutFragment", false, loader);
            HeLog.f("INIT", "关于页 Hook(AboutFragment) 已挂载");
            XposedBridge.hookAllMethods(af, "onCreateView", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        Object r = param.getResult();
                        if (!(r instanceof android.view.View)) return;
                        final android.view.View root = (android.view.View) r;
                        final android.content.Context ctx = root.getContext();
                        // 关于页根布局是 match_parent 的垂直 LinearLayout（无 ScrollView），
                        // 插入卡片后内容超出屏幕无法滚动、底部按钮被裁切/挤压。
                        // 把标题栏下面的内容容器包进 ScrollView。
                        ensureAboutScrollable(root, ctx);
                        android.view.View anchor = root.findViewById(2131362542);
                        if (anchor == null) anchor = findVersionItem(root);
                        if (anchor == null || !(anchor.getParent() instanceof android.view.ViewGroup)) return;
                        final android.view.ViewGroup parent = (android.view.ViewGroup) anchor.getParent();
                        if (parent.findViewWithTag("jdh_swap_row") != null) return;

                        float d = ctx.getResources().getDisplayMetrics().density;
                        boolean dark = (ctx.getResources().getConfiguration().uiMode
                                & android.content.res.Configuration.UI_MODE_NIGHT_MASK)
                                == android.content.res.Configuration.UI_MODE_NIGHT_YES;

                        android.widget.LinearLayout card = new android.widget.LinearLayout(ctx);
                        card.setOrientation(android.widget.LinearLayout.VERTICAL);
                        card.setTag("jdh_swap_row");
                        android.graphics.drawable.GradientDrawable bg = new android.graphics.drawable.GradientDrawable();
                        bg.setColor(dark ? 0xFF1F1F1F : 0xFFFFFFFF);
                        bg.setCornerRadius(16f * d);
                        card.setBackground(bg);
                        int padH = Math.round(20f * d), padV = Math.round(14f * d);
                        card.setPadding(padH, padV, padH, padV);

                        android.widget.LinearLayout row1 = new android.widget.LinearLayout(ctx);
                        row1.setOrientation(android.widget.LinearLayout.HORIZONTAL);
                        row1.setGravity(android.view.Gravity.CENTER_VERTICAL);
                        android.widget.LinearLayout col = new android.widget.LinearLayout(ctx);
                        col.setOrientation(android.widget.LinearLayout.VERTICAL);
                        android.widget.TextView title = new android.widget.TextView(ctx);
                        title.setText("快捷候选键 2/3");
                        title.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 16);
                        title.setTextColor(dark ? 0xFFEDEDED : 0xFF1A1A1A);
                        col.addView(title);
                        android.widget.TextView sub = new android.widget.TextView(ctx);
                        sub.setText("输入时在底排显示「2」「3」快捷选词。");
                        sub.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 13);
                        sub.setTextColor(dark ? 0xFF8E8E93 : 0xFF8A8A8A);
                        sub.setPadding(0, Math.round(3f * d), 0, 0);
                        col.addView(sub);
                        row1.addView(col, new android.widget.LinearLayout.LayoutParams(0,
                                android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

                        final android.widget.LinearLayout optRow = new android.widget.LinearLayout(ctx);
                        optRow.setOrientation(android.widget.LinearLayout.HORIZONTAL);
                        optRow.setGravity(android.view.Gravity.CENTER_VERTICAL);
                        optRow.setPadding(0, Math.round(10f * d), 0, 0);
                        android.widget.TextView optLabel = new android.widget.TextView(ctx);
                        optLabel.setText("左右布局");
                        optLabel.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 13);
                        optLabel.setTextColor(dark ? 0xFF8E8E93 : 0xFF8A8A8A);
                        optRow.addView(optLabel);

                        final android.widget.TextView pillL23 = makeOverlayPill(ctx, dark, "左2右3", d);
                        final android.widget.TextView pillL32 = makeOverlayPill(ctx, dark, "左3右2", d);
                        android.widget.LinearLayout.LayoutParams plp1 = new android.widget.LinearLayout.LayoutParams(
                                android.widget.LinearLayout.LayoutParams.WRAP_CONTENT,
                                android.widget.LinearLayout.LayoutParams.WRAP_CONTENT);
                        plp1.leftMargin = Math.round(12f * d);
                        optRow.addView(pillL23, plp1);
                        android.widget.LinearLayout.LayoutParams plp2 = new android.widget.LinearLayout.LayoutParams(
                                android.widget.LinearLayout.LayoutParams.WRAP_CONTENT,
                                android.widget.LinearLayout.LayoutParams.WRAP_CONTENT);
                        plp2.leftMargin = Math.round(8f * d);
                        optRow.addView(pillL32, plp2);

                        final Runnable refreshPills = new Runnable() {
                            @Override
                            public void run() {
                                boolean sw = isSwap23Enabled();
                                applyOverlayPillState(pillL23, !sw, dark);
                                applyOverlayPillState(pillL32, sw, dark);
                            }
                        };
                        pillL23.setOnClickListener(new android.view.View.OnClickListener() {
                            @Override
                            public void onClick(android.view.View v) {
                                setSwap23Enabled(ctx, false);
                                overlaySwapApplied = true;
                                refreshPills.run();
                                try { requestOverlayUpdate(desiredOverlayCount()); } catch (Throwable ignored) {}
                            }
                        });
                        pillL32.setOnClickListener(new android.view.View.OnClickListener() {
                            @Override
                            public void onClick(android.view.View v) {
                                setSwap23Enabled(ctx, true);
                                overlaySwapApplied = false;
                                refreshPills.run();
                                try { requestOverlayUpdate(desiredOverlayCount()); } catch (Throwable ignored) {}
                            }
                        });
                        refreshPills.run();
                        optRow.setVisibility(isOverlayEnabled()
                                ? android.view.View.VISIBLE : android.view.View.GONE);

                        final android.view.View masterSw = DictUi.makeToggleSwitch(ctx, isOverlayEnabled(), dark,
                                new DictUi.OnToggle() {
                                    @Override
                                    public void onToggle(boolean isChecked) {
                                        setOverlayEnabled(ctx, isChecked);
                                        optRow.setVisibility(isChecked
                                                ? android.view.View.VISIBLE : android.view.View.GONE);
                                        try { requestOverlayUpdate(desiredOverlayCount()); } catch (Throwable ignored) {}
                                    }
                                });
                        android.widget.LinearLayout.LayoutParams swlp =
                                new android.widget.LinearLayout.LayoutParams(
                                        android.widget.LinearLayout.LayoutParams.WRAP_CONTENT,
                                        android.widget.LinearLayout.LayoutParams.WRAP_CONTENT);
                        swlp.leftMargin = Math.round(8f * d);
                        row1.addView(masterSw, swlp);
                        card.addView(row1, new android.widget.LinearLayout.LayoutParams(
                                android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
                                android.widget.LinearLayout.LayoutParams.WRAP_CONTENT));
                        card.addView(optRow, new android.widget.LinearLayout.LayoutParams(
                                android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
                                android.widget.LinearLayout.LayoutParams.WRAP_CONTENT));

                        // 词辅开关行（4 码词 + 第 2 字 1 个形码 → 把匹配词筛到前面）
                        android.widget.LinearLayout auxRow = new android.widget.LinearLayout(ctx);
                        auxRow.setOrientation(android.widget.LinearLayout.HORIZONTAL);
                        auxRow.setGravity(android.view.Gravity.CENTER_VERTICAL);
                        auxRow.setPadding(0, Math.round(10f * d), 0, 0);
                        android.widget.LinearLayout auxCol = new android.widget.LinearLayout(ctx);
                        auxCol.setOrientation(android.widget.LinearLayout.VERTICAL);
                        android.widget.TextView auxTitle = new android.widget.TextView(ctx);
                        auxTitle.setText("词辅");
                        auxTitle.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 16);
                        auxTitle.setTextColor(dark ? 0xFFEDEDED : 0xFF1A1A1A);
                        auxCol.addView(auxTitle);
                        android.widget.TextView auxSub = new android.widget.TextView(ctx);
                        auxSub.setText("第 5 码补第二字一个形码，把匹配的词筛到前面。");
                        auxSub.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 13);
                        auxSub.setTextColor(dark ? 0xFF8E8E93 : 0xFF8A8A8A);
                        auxSub.setPadding(0, Math.round(3f * d), 0, 0);
                        auxCol.addView(auxSub);
                        auxRow.addView(auxCol, new android.widget.LinearLayout.LayoutParams(0,
                                android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
                        final android.view.View auxSw = DictUi.makeToggleSwitch(ctx, isAux5On(), dark,
                                new DictUi.OnToggle() {
                                    @Override
                                    public void onToggle(boolean isChecked) {
                                        setAux5On(ctx, isChecked);
                                    }
                                });
                        android.widget.LinearLayout.LayoutParams auxLp =
                                new android.widget.LinearLayout.LayoutParams(
                                        android.widget.LinearLayout.LayoutParams.WRAP_CONTENT,
                                        android.widget.LinearLayout.LayoutParams.WRAP_CONTENT);
                        auxLp.leftMargin = Math.round(8f * d);
                        auxRow.addView(auxSw, auxLp);
                        card.addView(auxRow, new android.widget.LinearLayout.LayoutParams(
                                android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
                                android.widget.LinearLayout.LayoutParams.WRAP_CONTENT));

                        // 飞键开关行 + 编辑映射表
                        android.widget.LinearLayout aliasRow = new android.widget.LinearLayout(ctx);
                        aliasRow.setOrientation(android.widget.LinearLayout.HORIZONTAL);
                        aliasRow.setGravity(android.view.Gravity.CENTER_VERTICAL);
                        aliasRow.setPadding(0, Math.round(10f * d), 0, 0);
                        android.widget.LinearLayout aliasCol = new android.widget.LinearLayout(ctx);
                        aliasCol.setOrientation(android.widget.LinearLayout.VERTICAL);
                        android.widget.TextView aliasTitle = new android.widget.TextView(ctx);
                        aliasTitle.setText("飞键");
                        aliasTitle.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 16);
                        aliasTitle.setTextColor(dark ? 0xFFEDEDED : 0xFF1A1A1A);
                        aliasCol.addView(aliasTitle);
                        android.widget.TextView aliasSub = new android.widget.TextView(ctx);
                        aliasSub.setText("给音节加等价编码，两种打法都出同一个字。");
                        aliasSub.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 13);
                        aliasSub.setTextColor(dark ? 0xFF8E8E93 : 0xFF8A8A8A);
                        aliasSub.setPadding(0, Math.round(3f * d), 0, 0);
                        aliasCol.addView(aliasSub);
                        aliasRow.addView(aliasCol, new android.widget.LinearLayout.LayoutParams(0,
                                android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
                        final android.view.View aliasSw = DictUi.makeToggleSwitch(ctx, isAliasEnabled(), dark,
                                new DictUi.OnToggle() {
                                    @Override
                                    public void onToggle(boolean isChecked) {
                                        setAliasEnabled(ctx, isChecked);
                                    }
                                });
                        android.widget.LinearLayout.LayoutParams aliasSwLp =
                                new android.widget.LinearLayout.LayoutParams(
                                        android.widget.LinearLayout.LayoutParams.WRAP_CONTENT,
                                        android.widget.LinearLayout.LayoutParams.WRAP_CONTENT);
                        aliasSwLp.leftMargin = Math.round(8f * d);
                        aliasRow.addView(aliasSw, aliasSwLp);
                        card.addView(aliasRow, new android.widget.LinearLayout.LayoutParams(
                                android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
                                android.widget.LinearLayout.LayoutParams.WRAP_CONTENT));

                        // 飞键映射表编辑行
                        android.widget.LinearLayout aliasEditRow = new android.widget.LinearLayout(ctx);
                        aliasEditRow.setOrientation(android.widget.LinearLayout.HORIZONTAL);
                        aliasEditRow.setGravity(android.view.Gravity.CENTER_VERTICAL);
                        aliasEditRow.setPadding(0, Math.round(6f * d), 0, 0);
                        android.widget.TextView aliasEditLabel = new android.widget.TextView(ctx);
                        aliasEditLabel.setText("编辑映射：");
                        aliasEditLabel.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 12);
                        aliasEditLabel.setTextColor(dark ? 0xFF8E8E93 : 0xFF8A8A8A);
                        aliasEditRow.addView(aliasEditLabel);
                        android.widget.TextView aliasEditBtn = new android.widget.TextView(ctx);
                        aliasEditBtn.setText("飞键映射表");
                        aliasEditBtn.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 13);
                        aliasEditBtn.setTextColor(dark ? 0xFF6F89F8 : 0xFF4D6DF6);
                        aliasEditBtn.setClickable(true);
                        aliasEditBtn.setPadding(Math.round(10f * d), Math.round(6f * d), Math.round(10f * d), Math.round(6f * d));
                        android.graphics.drawable.GradientDrawable aliasEditBg = new android.graphics.drawable.GradientDrawable();
                        aliasEditBg.setCornerRadius(8f * d);
                        aliasEditBg.setColor(dark ? 0xFF2C2C2E : 0xFFF0F0F2);
                        aliasEditBtn.setBackground(aliasEditBg);
                        aliasEditBtn.setOnClickListener(new android.view.View.OnClickListener() {
                            @Override
                            public void onClick(android.view.View v) {
                                DictUi.showAliasEditor(ctx, getAliasMap(ctx), new DictUi.AliasEditorListener() {
                                    @Override
                                    public void onSave(java.util.List<String[]> pairs) {
                                        setAliasMap(ctx, pairs);
                                        HeLog.f("INIT", "飞键映射表已保存 " + (pairs == null ? 0 : pairs.size()) + " 条");
                                    }
                                });
                            }
                        });
                        aliasEditRow.addView(aliasEditBtn, new android.widget.LinearLayout.LayoutParams(
                                android.widget.LinearLayout.LayoutParams.WRAP_CONTENT,
                                android.widget.LinearLayout.LayoutParams.WRAP_CONTENT));
                        card.addView(aliasEditRow, new android.widget.LinearLayout.LayoutParams(
                                android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
                                android.widget.LinearLayout.LayoutParams.WRAP_CONTENT));

                        int idx = parent.indexOfChild(anchor);
                        android.view.ViewGroup.LayoutParams alp = anchor.getLayoutParams();
                        if (parent instanceof android.widget.LinearLayout && alp instanceof android.widget.LinearLayout.LayoutParams) {
                            android.widget.LinearLayout.LayoutParams lp = new android.widget.LinearLayout.LayoutParams(
                                    android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
                                    android.widget.LinearLayout.LayoutParams.WRAP_CONTENT);
                            lp.leftMargin = ((android.widget.LinearLayout.LayoutParams) alp).leftMargin;
                            lp.rightMargin = ((android.widget.LinearLayout.LayoutParams) alp).rightMargin;
                            lp.topMargin = Math.round(6f * d);
                            lp.bottomMargin = ((android.widget.LinearLayout.LayoutParams) alp).bottomMargin;
                            parent.addView(card, idx + 1, lp);
                        } else {
                            parent.addView(card, idx + 1);
                        }
                        HeLog.f("ABOUT", "已插入 23 互换卡片 parent=" + parent.getClass().getName());
                        try {
                            DictUi.attachCard(ctx, parent, card);
                        } catch (Throwable t) {
                            HeLog.f("ERR", "附加自定义词库卡片失败: " + t);
                        }
                    } catch (Throwable t) {
                        HeLog.f("ERR", "关于页插入 23 互换开关失败: " + t);
                    }
                }
            });
        } catch (Throwable t) {
            HeLog.f("ERR", "挂 AboutFragment 失败: " + t);
        }
    }

    /**
     * 登录兜底：让豆包输入法检测不到手机里装了豆包 App → 不提示「豆包账号一键登录」，
     * 只走手机号验证码登录（H5 flow-account）。仅作用于豆包输入法进程。
     */
    private static void hookLoginForceSms(ClassLoader loader) {
        // ① 包管理器检测：DefaultAccountLoginEntryUiService 用
        //    getActivityInfo(ComponentName("com.larus.nova","com.larus.nova.auth.AccountGroupAuthActivity"))
        //    判断豆包 App 是否可一键登录；这里对该组件抛 NameNotFoundException（=没装）。
        try {
            Class<?> apm = Class.forName("android.app.ApplicationPackageManager", false, loader);
            final java.util.List<Method> ms = new java.util.ArrayList<>();
            for (Method mm : apm.getDeclaredMethods()) {
                if ("getActivityInfo".equals(mm.getName())
                        && mm.getParameterTypes().length >= 1
                        && mm.getParameterTypes()[0] == android.content.ComponentName.class) {
                    ms.add(mm);
                }
            }
            if (!ms.isEmpty()) {
                XC_MethodHook h = new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        try {
                            Object a0 = param.args.length > 0 ? param.args[0] : null;
                            if (a0 instanceof android.content.ComponentName) {
                                String cls = ((android.content.ComponentName) a0).getClassName();
                                if (cls != null && cls.endsWith(".auth.AccountGroupAuthActivity")) {
                                    param.setThrowable(new android.content.pm.PackageManager.NameNotFoundException(cls));
                                }
                            }
                        } catch (Throwable ignored) {
                        }
                    }
                };
                for (Method mm : ms) {
                    try { mm.setAccessible(true); XposedBridge.hookMethod(mm, h); } catch (Throwable ignored) {}
                }
                HeLog.f("INIT", "登录钩子: 隐藏豆包账号一键登录组件(" + ms.size() + " 个 getActivityInfo 重载)");
            } else {
                HeLog.f("ERR", "登录钩子: 未找到 ApplicationPackageManager.getActivityInfo");
            }
        } catch (Throwable t) {
            HeLog.f("ERR", "登录钩子(PM)失败: " + t);
        }
        // ② 兜底：强制 xi0.f 的 isGroupAuthAvailable=false（登录入口 UI 的另外几条分支）。
        try {
            Class<?> fcls = Class.forName("xi0.f", false, loader);
            int n = 0;
            for (Method mm : fcls.getDeclaredMethods()) {
                if ("a".equals(mm.getName()) && mm.getParameterTypes().length == 5) {
                    XposedBridge.hookMethod(mm, new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            try {
                                Object[] a = param.args;
                                if (a != null && a.length > 2 && a[2] instanceof Boolean) a[2] = Boolean.FALSE;
                            } catch (Throwable ignored) {
                            }
                        }
                    });
                    n++;
                }
            }
            if (n > 0) HeLog.f("INIT", "登录钩子: 已强制 isGroupAuthAvailable=false");
        } catch (Throwable t) {
            HeLog.f("ERR", "登录钩子(f)失败: " + t);
        }
    }

    // =====================================================================
    // 配置
    // =====================================================================

    private static void loadConfig() {
        Map<String, String> conf = new HashMap<>();
        for (String line : readAllLines(CONFIG_FILE)) {
            int eq = line.indexOf('=');
            if (eq <= 0) continue;
            conf.put(line.substring(0, eq).trim().toLowerCase(),
                    line.substring(eq + 1).trim().toLowerCase());
        }

        String legacySwitch = firstLine(SWITCH_FILE);
        if (legacySwitch != null && "0".equals(legacySwitch)) cfgEnabled = false;
        if ("0".equals(conf.get("enable"))) cfgEnabled = false;
        if ("1".equals(conf.get("enable"))) cfgEnabled = true;

        String legacyMode = firstLine(MODE_FILE);
        if (legacyMode != null) {
            HeLog.f("INIT", "检测到 jdh_mode=" + legacyMode + "（以快照输入模式为准，此处仅记录）");
        }

        cfgMergeAll = bool(conf.get("merge_all"), cfgMergeAll);
        cfgMergePrefix = bool(conf.get("merge_prefix"), cfgMergePrefix);
        cfgClickFix = bool(conf.get("click_fix"), cfgClickFix);
        cfgSpaceOverride = bool(conf.get("space_override"), cfgSpaceOverride);
        cfgDebug = true; // 日志版固定开启，忽略 jdh_config 的 debug=0
        cfgMinExactLen = clampInt(conf.get("min_exact_len"), cfgMinExactLen, 1, 4);
        cfgMaxTotal = clampInt(conf.get("max_total"), cfgMaxTotal, 9, 60);
        cfgSpaceTtlMs = clampLong(conf.get("space_ttl_ms"), cfgSpaceTtlMs, 200, 5000);
        cfgClickTtlMs = clampLong(conf.get("click_ttl_ms"), cfgClickTtlMs, 200, 5000);
        cfgStaleGuardMs = clampLong(conf.get("stale_guard_ms"), cfgStaleGuardMs, 0, 5000);
        cfgTypefaceCache = bool(conf.get("typeface_cache"), cfgTypefaceCache);
        cfgAux5 = bool(conf.get("aux5"), cfgAux5);
    }

    private static boolean bool(String value, boolean fallback) {
        if (value == null) return fallback;
        return "1".equals(value) || "true".equals(value) || "on".equals(value);
    }

    private static int clampInt(String value, int fallback, int min, int max) {
        if (value == null) return fallback;
        try {
            int parsed = Integer.parseInt(value);
            return Math.max(min, Math.min(max, parsed));
        } catch (Throwable ignored) {
            return fallback;
        }
    }

    private static long clampLong(String value, long fallback, long min, long max) {
        if (value == null) return fallback;
        try {
            long parsed = Long.parseLong(value);
            return Math.max(min, Math.min(max, parsed));
        } catch (Throwable ignored) {
            return fallback;
        }
    }

    // =====================================================================
    // 扁平词库加载
    // =====================================================================

    private static void startDictLoader() {
        Thread loader = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    long t0 = System.currentTimeMillis();
                    InputStream input = openDict();
                    if (input == null) {
                        HeLog.f("ERR", "词库打开失败，全程放行");
                        return;
                    }
                    FlatDict loaded = parseFlat(input);
                    dict = loaded;
                    long cost = System.currentTimeMillis() - t0;
                    HeLog.f("INIT", "词库就绪 " + loaded.size() + " 码，最大码长=" + loaded.maxCodeLen
                            + "，池=" + (loaded.pool.length / 1024) + "KB，耗时=" + cost + "ms");
                } catch (Throwable t) {
                    HeLog.f("ERR", "词库加载异常: " + t);
                }
            }
        }, "jdh-dict");
        loader.setDaemon(true);
        loader.setPriority(Thread.MIN_PRIORITY);
        loader.start();
    }

    /**
     * 是否是汉字单字（不含多字词、不含符号）。
     * 四码时只要简单鹤首选是单字，不论常用还是生僻，一律让位到第 2 位：
     * 手机上四码打单词远多于单个字，固定位次比"猜它常不常用"更省心。
     */
    private static boolean isHanChar(String w) {
        // 必须按 code point 判断：扩展 B 区及以上的汉字（如 𫵷 U+2BD77）
        // 在 Java 里一个字符占 2 个 char，String.length() 会是 2。
        // 早先写成 length()!=1 直接 return false，导致这类字的码永远不触发让位。
        if (w == null || w.isEmpty()) return false;
        if (w.codePointCount(0, w.length()) != 1) return false;
        int c = w.codePointAt(0);
        return (c >= 0x3400 && c <= 0x4DBF)      // 扩展 A
                || (c >= 0x4E00 && c <= 0x9FFF)  // 基本区
                || (c >= 0xF900 && c <= 0xFAFF)  // 兼容汉字
                || (c >= 0x20000 && c <= 0x323AF); // 扩展 B–H
    }

    static InputStream openAsset(String asset) {
        try {
            ClassLoader cl = HeEntry.class.getClassLoader();
            if (cl != null) {
                InputStream in = cl.getResourceAsStream(asset);
                if (in != null) return in;
            }
        } catch (Throwable ignored) {
        }
        try {
            java.security.ProtectionDomain domain = HeEntry.class.getProtectionDomain();
            java.security.CodeSource source = domain != null ? domain.getCodeSource() : null;
            if (source != null && source.getLocation() != null) {
                File apk = new File(source.getLocation().toURI());
                if (apk.isFile()) {
                    java.util.zip.ZipFile zip = new java.util.zip.ZipFile(apk);
                    java.util.zip.ZipEntry e = zip.getEntry(asset);
                    if (e != null) {
                        final java.util.zip.ZipFile z = zip;
                        return new java.io.FilterInputStream(zip.getInputStream(e)) {
                            @Override
                            public void close() throws java.io.IOException {
                                try { super.close(); } finally { z.close(); }
                            }
                        };
                    }
                    zip.close();
                }
            }
        } catch (Throwable ignored) {
        }
        String[] dirs = {"/data/app", "/data/app-lib", "/mnt/asec"};
        for (String dir : dirs) {
            File[] apps = new File(dir).listFiles();
            if (apps == null) continue;
            for (File app : apps) {
                if (!app.getName().contains(MODULE_PKG)) continue;
                File apk = app.isDirectory() ? new File(app, "base.apk") : app;
                if (!apk.isFile()) continue;
                try {
                    java.util.zip.ZipFile zip = new java.util.zip.ZipFile(apk);
                    java.util.zip.ZipEntry e = zip.getEntry(asset);
                    if (e != null) {
                        final java.util.zip.ZipFile z = zip;
                        return new java.io.FilterInputStream(zip.getInputStream(e)) {
                            @Override
                            public void close() throws java.io.IOException {
                                try { super.close(); } finally { z.close(); }
                            }
                        };
                    }
                    zip.close();
                } catch (Throwable ignored) {
                }
            }
        }
        return null;
    }

    private static InputStream openDict() {
        try {
            ClassLoader cl = HeEntry.class.getClassLoader();
            if (cl != null) {
                InputStream input = cl.getResourceAsStream(DICT_ASSET);
                if (input != null) {
                    HeLog.f("INIT", "词库来源=classpath");
                    return input;
                }
            }
        } catch (Throwable ignored) {
        }

        try {
            java.security.ProtectionDomain domain = HeEntry.class.getProtectionDomain();
            java.security.CodeSource source = domain != null ? domain.getCodeSource() : null;
            if (source != null && source.getLocation() != null) {
                File apk = new File(source.getLocation().toURI());
                if (apk.isFile()) {
                    InputStream stream = openEntryFromApk(apk);
                    if (stream != null) return stream;
                }
            }
        } catch (Throwable t) {
            HeLog.f("ERR", "读取模块 APK 失败: " + t);
        }

        String[] directories = {"/data/app", "/data/app-lib", "/mnt/asec"};
        for (String directory : directories) {
            File[] apps = new File(directory).listFiles();
            if (apps == null) continue;
            for (File app : apps) {
                if (!app.getName().contains(MODULE_PKG)) continue;
                File apk = app.isDirectory() ? new File(app, "base.apk") : app;
                if (!apk.isFile()) continue;
                try {
                    InputStream stream = openEntryFromApk(apk);
                    if (stream != null) return stream;
                } catch (Throwable t) {
                    HeLog.f("ERR", "读取 " + apk.getName() + " 失败: " + t);
                }
            }
        }
        return null;
    }

    private static InputStream openEntryFromApk(File apk) throws IOException {
        final ZipFile zip = new ZipFile(apk);
        ZipEntry entry = zip.getEntry(DICT_ASSET);
        if (entry == null) {
            zip.close();
            return null;
        }
        HeLog.f("INIT", "词库来源=" + apk.getAbsolutePath());
        return new FilterInputStream(zip.getInputStream(entry)) {
            @Override
            public void close() throws IOException {
                try {
                    super.close();
                } finally {
                    zip.close();
                }
            }
        };
    }

    /**
     * 将 1~6 位小写字母编码无损压入 30-bit 正整数（每字符 5 bit: 'a'->1..'z'->26）。
     * 不同长度高位不全相同，绝不碰撞。
     */
    private static int packCode(String code) {
        int len = code.length();
        if (len <= 0 || len > 6) return -1;
        int pack = 0;
        for (int i = 0; i < len; i++) {
            char c = code.charAt(i);
            if (c < 'a' || c > 'z') return -1;
            pack = (pack << 5) | (c - 'a' + 1);
        }
        return pack;
    }

    private static FlatDict parseFlat(InputStream input) throws Exception {
        int cap = 140000;
        long[] keyIdx = new long[cap]; // 高 32 bit: packKey, 低 32 bit: 原始行序号
        long[] rawMeta = new long[cap];
        int count = 0;
        int maxLen = 4;

        ByteArrayOutputStream poolOut = new ByteArrayOutputStream(2000000);
        StringBuilder filtered = new StringBuilder(64);

        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(input, StandardCharsets.UTF_8), 32768)) {
            String line;
            while ((line = reader.readLine()) != null) {
                int tab = line.indexOf('\t');
                if (tab <= 0 || tab + 1 >= line.length()) continue;
                int key = packCodeRange(line, 0, tab);
                if (key < 0) continue;
                if (tab > maxLen) maxLen = tab;

                String value = cleanWords(line, tab + 1, filtered);
                if (value == null) continue;

                byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
                if (bytes.length == 0 || bytes.length > 0xFFFFF) continue;

                int start = poolOut.size();
                poolOut.write(bytes);

                if (count == cap) {
                    cap = cap + (cap >>> 1);
                    keyIdx = Arrays.copyOf(keyIdx, cap);
                    rawMeta = Arrays.copyOf(rawMeta, cap);
                }
                keyIdx[count] = (((long) key) << 32) | (count & 0xFFFFFFFFL);
                rawMeta[count] = (((long) start) << 20) | (bytes.length & 0xFFFFFL);
                count++;
            }
        }

        Arrays.sort(keyIdx, 0, count);

        int[] keys = new int[count];
        long[] meta = new long[count];
        int unique = 0;
        for (int i = 0; i < count; i++) {
            int k = (int) (keyIdx[i] >>> 32);
            int orig = (int) keyIdx[i];
            if (unique > 0 && keys[unique - 1] == k) {
                // 重复编码保留后出现的（因低 32 bit 序号递增，靠后即文件后行）
                meta[unique - 1] = rawMeta[orig];
            } else {
                keys[unique] = k;
                meta[unique] = rawMeta[orig];
                unique++;
            }
        }

        if (unique < count) {
            keys = Arrays.copyOf(keys, unique);
            meta = Arrays.copyOf(meta, unique);
        }
        return new FlatDict(keys, meta, poolOut.toByteArray(), maxLen);
    }

    private static int packCodeRange(String line, int start, int end) {
        int len = end - start;
        if (len <= 0 || len > 6) return -1;
        int pack = 0;
        for (int i = start; i < end; i++) {
            char c = line.charAt(i);
            if (c < 'a' || c > 'z') return -1;
            pack = (pack << 5) | (c - 'a' + 1);
        }
        return pack;
    }

    private static String cleanWords(String line, int start, StringBuilder sb) {
        int len = line.length();
        if (start >= len) return null;
        // 快路径：不含特殊占位词且无连续空格时直接截取
        if (line.indexOf("手写找字", start) < 0 && line.indexOf("  ", start) < 0
                && line.charAt(start) != ' ' && line.charAt(len - 1) != ' ') {
            return line.substring(start);
        }
        sb.setLength(0);
        int pos = start;
        while (pos < len) {
            int sp = line.indexOf(' ', pos);
            int end = sp >= 0 ? sp : len;
            if (end > pos) {
                String word = line.substring(pos, end);
                if (!"手写找字".equals(word)) {
                    if (sb.length() > 0) sb.append(' ');
                    sb.append(word);
                }
            }
            if (sp < 0) break;
            pos = sp + 1;
        }
        return sb.length() == 0 ? null : sb.toString();
    }

    private static String[] splitBySpace(String raw) {
        int firstSp = raw.indexOf(' ');
        if (firstSp < 0) {
            return new String[]{raw};
        }
        int count = 2;
        int pos = firstSp + 1;
        while ((pos = raw.indexOf(' ', pos)) >= 0) {
            count++;
            pos++;
        }
        String[] out = new String[count];
        int idx = 0;
        int start = 0;
        while (idx < count - 1) {
            int sp = raw.indexOf(' ', start);
            out[idx++] = raw.substring(start, sp);
            start = sp + 1;
        }
        out[idx] = raw.substring(start);
        return out;
    }

    // =====================================================================
    // 候选栏：全塞
    // =====================================================================

    private static void hookCandidateBar(Class<?> keyboard) {
        try {
            XposedBridge.hookAllMethods(keyboard, "notifyCandidateBarSnapshot", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    try {
                        onSnapshot(param.args);
                    } catch (Throwable t) {
                        HeLog.f("ERR", "候选栏处理异常: " + t);
                    }
                }
            });
            HeLog.f("INIT", "候选栏 Hook 已安装");
        } catch (Throwable t) {
            HeLog.f("ERR", "候选栏 Hook 失败: " + t);
        }
    }

    private static void onSnapshot(Object[] args) {
        snapshotAt = System.currentTimeMillis();
        // 新候选快照代表真实状态：解除上一次提交/清空时的抑制，
        // 否则点过覆盖键选词后剩余编码(分段选词)的首个快照会被 suppressed 吞掉，
        // 导致剩余候选栏在、2/3 却消失。
        overlaySuppressed = false;
        barCode = "";
        barWords = null;
        barOrigIdx = null;
        origWords = null;
        if (args == null || args.length <= ARG_MODE) {
            resetPartialSelection();
            clearExact();
            return;
        }

        Object modeObj = args[ARG_MODE];
        if (!(modeObj instanceof Integer)) {
            resetPartialSelection();
            clearExact();
            return;
        }
        lastMode = (Integer) modeObj;

        String code = args[ARG_CODE] instanceof CharSequence ? args[ARG_CODE].toString() : "";
        // 豆包会在双拼(3)快照之后对同一编码再发一帧 mode=0 的「大列表」快照（~27 格），
        // 主候选栏/显示改由这帧决定，点击也用这帧的索引。这帧我们不合并、不覆盖状态，
        // 只把后续点击交还豆包原生处理（避免我们按旧 10 格表取显示词而错位：点「俚语」上屏「手写找字」）。
        if (lastMode != MODE_DOUBLE_SPELL && paintMode == MODE_DOUBLE_SPELL
                && lastPaint != null && code.equals(lastPaint.code)) {
            if (args[ARG_WORDS] instanceof String[]) {
                String[] bw = (String[]) args[ARG_WORDS];
                auxBigCode = code;
                auxBigWords = bw.clone();
                if (code.length() == 4) auxBaseExtra = bw.clone();
            }
            auxNativeClick = true;
            hideOverlay();
            if (cfgDebug) HeLog.throttled("SKIPMODE", "同码 mode=" + lastMode + " 快照，点击交还豆包 编码=" + code);
            return;
        }
        auxNativeClick = false;
        String[] words = args[ARG_WORDS] instanceof String[] ? (String[]) args[ARG_WORDS] : null;
        if (code.isEmpty() || words == null || words.length == 0) {
            resetPartialSelection();
            clearExact();
            return;
        }
        // 九键/英文/手写/笔画等不支持自定义词库的模式：把 native 常用语接口注入的
        // 常用语格（renderType=8）从快照里剔除，避免词库候选串到不支持的模式。
        boolean dictMode = isSupportedInputMode(lastMode);
        if (!dictMode) {
            try {
                words = stripCommonPhraseCells(args, words);
            } catch (Throwable ignored) {
            }
        }
        if (words == null || words.length == 0) {
            resetPartialSelection();
            clearExact();
            return;
        }
        // 无论是否词库模式（全拼/九键/英文/五笔/长编码/纯豆包候选），
        // 都先记住候选栏真实内容，供覆盖键「2/3」选第 2/第 3 个。
        barCode = code;
        barWords = words.clone();
        barOrigIdx = new int[words.length];
        for (int _i = 0; _i < words.length; _i++) barOrigIdx[_i] = _i;
        origWords = words.clone();

        if (!dictMode) {
            resetPartialSelection();
            clearExact();
            return;
        }
        if (!isTypingCode(code)) {
            resetPartialSelection();
            clearExact();
            return;
        }

        String[] mine = null;
        int[] mineIdx = null;
        boolean aliasApplied = false;

        // 点击候选后若未触发上屏且编码变短，判定为分段选词（如长句选完前半段后的剩余尾段），全程交还豆包
        if (pendingPartialClick) {
            if (code.length() < clickedCodeLen) {
                inPartialSelection = true;
                pendingPartialClick = false;
                if (cfgDebug) {
                    HeLog.throttled("PARTIAL", "进入分段选词，剩余编码=" + code + "，交还豆包");
                }
            } else if (code.length() > clickedCodeLen) {
                pendingPartialClick = false;
            }
        }
        lastSnapshotCodeLen = code.length();

        if (inPartialSelection) {
            clearExact();
            return;
        }

        // [常用语接口] 候选来源替换：不再查内置词库 dict；简单鹤候选改由 native 常用语接口提供
        // （CpNative / libjdhcp.so 在 libshell CommonPhraseDict lookup 注入的虚拟常用语），
        // 它们已经出现在快照 words 中（渲染类型数组 args[ARG_RENDER_TYPE] == 8 的格）。
        // 把这些格按原顺序取出作为原版的 mine，之后 merge 的置顶/让位/去重/数组同步、
        // 空格与点击等全部沿用原版单字次选版（single-only）逻辑。
        int[] renderType = args.length > ARG_RENDER_TYPE && args[ARG_RENDER_TYPE] instanceof int[]
                ? (int[]) args[ARG_RENDER_TYPE] : null;
        if (code.length() == 4) {
            auxBaseCode = code;
            auxBaseWords = words.clone();
            auxBaseRt = renderType == null ? null : renderType.clone();
            auxBaseExtra = null;
        }
        Object[] cp = extractCommonPhraseCandidates(words, renderType);
        mine = cp == null ? null : (String[]) cp[0];
        mineIdx = cp == null ? null : (int[]) cp[1];
        // [补全] 原生候选快照最多带回 10 格，常用语候选多时末尾会被截断
        // （如 ofyu 的 ①..⑩ 只剩 ①..⑧）。用生成的词库 bin 补全该码完整候选：
        // 快照里有的格保留原下标，缺失格 origIdx=-1（点击走原版注入格借槽位+对齐）。
        if (mine != null && mine.length > 0) {
            try {
                String[] full = DictManager.lookupBin(appCtx(), code);
                if (full != null && full.length >= mine.length) {
                    // 快照内候选可能被豆包常用语接口按字的 Unicode 重排（如 fhi: 㕍<婎<好
                    // 变成 㕍,婎,好，而词表原序是 好,婎,㕍,𨾖）。快照没截断时也要按词库 bin
                    // 的原序（导入词表行序/位次）重排；等长同序则不动。
                    boolean sameOrder = (full.length == mine.length);
                    if (sameOrder) {
                        for (int fi = 0; fi < full.length; fi++) {
                            if (mine[fi] == null || !mine[fi].equals(full[fi])) {
                                sameOrder = false;
                                break;
                            }
                        }
                    }
                    if (!sameOrder) {
                        int[] newIdx = new int[full.length];
                        Arrays.fill(newIdx, -1);
                        boolean[] used = new boolean[mine.length];
                        for (int fi = 0; fi < full.length; fi++) {
                            for (int mi = 0; mi < mine.length; mi++) {
                                if (!used[mi] && mine[mi] != null && mine[mi].equals(full[fi])) {
                                    newIdx[fi] = (mineIdx != null && mi < mineIdx.length) ? mineIdx[mi] : -1;
                                    used[mi] = true;
                                    break;
                                }
                            }
                        }
                        if (cfgDebug) {
                            HeLog.throttled("CPFILL", "码=" + code + " 快照" + mine.length + "→词库" + full.length
                                    + (full.length == mine.length ? "（按词库原序重排）" : ""));
                        }
                        mine = full;
                        mineIdx = newIdx;
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        // 词辅（只做 5 码：4 码双字词 + 第二字第 1 个形码字母；6 码及以上交给豆包/整句，不碰）。
        // 语句里同样可能 4 码词+1 字母，但只把命中第二字形码的两字词提到前面，不改豆包其余候选。
        if (cfgAux5 && code.length() == 5 && isAux5On()) {
            String aux = code.substring(4);
            ensureAuxShape();
            java.util.ArrayList<String> ex = new java.util.ArrayList<>();
            java.util.ArrayList<Integer> exI = new java.util.ArrayList<>();
            for (int i = 0; i < words.length; i++) {
                int rt = (renderType != null && i < renderType.length) ? renderType[i] : 0;
                if (rt == RENDER_TYPE_COMMON_PHRASE || rt == 9) continue;
                String w = words[i];
                if (!auxShapeMatch(w, aux)) continue;
                if (mine != null && containsWord(mine, mine.length, w)) continue;
                if (ex.contains(w)) continue;
                ex.add(w); exI.add(i);
            }
            // 豆包在 5 码快照里会丢掉 4 码候选中的一部分词（如 wjmw 的「碗妹」→ wjmwy 豆包没有了），
            // 把上一帧 4 码的豆包候选也拿来按形码筛一遍（新增格 origIdx=-1，点击走上屏词对齐）。
            try {
                String bc = auxBaseCode;
                String[] bw = auxBaseWords;
                int[] br = auxBaseRt;
                String[] bx = (bc != null && bc.length() == 4 && code.startsWith(bc)) ? auxBaseExtra : null;
                if (bc != null && bc.length() == 4 && code.startsWith(bc) && bw != null) {
                    for (int i = 0; i < bw.length; i++) {
                        int rt = (br != null && i < br.length) ? br[i] : 0;
                        if (rt == RENDER_TYPE_COMMON_PHRASE || rt == 9) continue;
                        String w = bw[i];
                        if (w == null || w.isEmpty() || !auxShapeMatch(w, aux)) continue;
                        if (mine != null && containsWord(mine, mine.length, w)) continue;
                        if (ex.contains(w)) continue;
                        ex.add(w); exI.add(-1);
                    }
                }
                if (bx != null) {
                    for (int i = 0; i < bx.length; i++) {
                        String w = bx[i];
                        if (w == null || w.isEmpty() || !auxShapeMatch(w, aux)) continue;
                        if (mine != null && containsWord(mine, mine.length, w)) continue;
                        if (ex.contains(w)) continue;
                        ex.add(w); exI.add(-1);
                    }
                }
                // 5 码时才来的 mode=0 大列表（liyuv 的 27 格里有「李昱」）：同样纳入词辅筛选
                String bgc = auxBigCode;
                String[] bgw = auxBigWords;
                if (bgc != null && bgw != null && bgc.startsWith(code.substring(0, 4))) {
                    for (int i = 0; i < bgw.length; i++) {
                        String w = bgw[i];
                        if (w == null || w.isEmpty() || !auxShapeMatch(w, aux)) continue;
                        if (mine != null && containsWord(mine, mine.length, w)) continue;
                        if (ex.contains(w)) continue;
                        ex.add(w); exI.add(-1);
                    }
                }
            } catch (Throwable ignored) {
            }
            if (!ex.isEmpty()) {
                int base = mine == null ? 0 : mine.length;
                String[] nm = new String[base + ex.size()];
                int[] nidx = new int[base + ex.size()];
                if (base > 0) {
                    System.arraycopy(mine, 0, nm, 0, base);
                    System.arraycopy(mineIdx, 0, nidx, 0, base);
                }
                for (int j = 0; j < ex.size(); j++) {
                    nm[base + j] = ex.get(j);
                    nidx[base + j] = exI.get(j);
                }
                if (cfgDebug) HeLog.f("AUXF", "编码=" + code + " 词辅" + (base > 0 ? "补" : "")
                        + "豆包命中 " + ex.size() + " 个: " + joinList(nm, 8));
                mine = nm;
                mineIdx = nidx;
            }
        }
        // 飞键整串合成：整串都是飞键音节（如 qoqoqo）时，按音节取词库首选拼成句子候选。
        // 词库只到 4 码，6 码以上 豆包 双拼不认识飞键、会交还豆包出怪候选。
        if ((mine == null || mine.length == 0) && dictMode && lastMode == MODE_DOUBLE_SPELL) {
            String composed = composeAliasSentence(code);
            if (composed != null) {
                mine = new String[]{composed};
                mineIdx = new int[]{-1};
                aliasApplied = true;
                if (cfgDebug) HeLog.f("ALIAS", "飞键合成 " + code + " -> " + composed);
            }
        }
        if (mine == null || mine.length == 0) {
            clearExact();
            if (cfgDebug) probeLong(code);
            return;
        }
        if (code.length() < cfgMinExactLen) {
            clearExact();
            return;
        }
        if (cfgDebug) {
            HeLog.throttled("CPMINE", "码=" + code + " 常用语" + mine.length + "格=" + joinList(mine, 8)
                    + " 原下标=" + joinInts(mineIdx, 8));
        }

        int[] ids = args[ARG_IDS] instanceof int[] ? (int[]) args[ARG_IDS] : null;
        int[] types = args[ARG_TYPES] instanceof int[] ? (int[]) args[ARG_TYPES] : null;

        merge(args, code, words, mine, mineIdx, ids, types, true);
    }

    /** 常用语候选的渲染类型值（CandidateItemCommonPhraseView，native args[ARG_RENDER_TYPE]==8）。 */
    private static final int RENDER_TYPE_COMMON_PHRASE = 8;

    // ---- 词辅（5/6 码辅助）：字 → 形码 表（assets/jdh_shape.tsv，来自简单鹤单字 4 码后两位） ----
    private static volatile HashMap<Integer, String[]> auxShapeMap;
    private static volatile boolean auxShapeTried;

    private static void ensureAuxShape() {
        if (auxShapeMap != null || auxShapeTried) return;
        synchronized (HeEntry.class) {
            if (auxShapeMap != null || auxShapeTried) return;
            auxShapeTried = true;
            HashMap<Integer, String[]> m = new HashMap<>(32768);
            InputStream in = null;
            try {
                in = openAsset("assets/jdh_shape.tsv");
                if (in != null) {
                    BufferedReader r = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8), 16384);
                    String line;
                    int n = 0;
                    while ((line = r.readLine()) != null) {
                        int tab = line.indexOf('\t');
                        if (tab <= 0 || tab + 1 >= line.length()) continue;
                        String k = line.substring(0, tab);
                        if (k.isEmpty()) continue;
                        m.put(k.codePointAt(0), line.substring(tab + 1).split(","));
                        n++;
                    }
                    if (cfgDebug) HeLog.f("INIT", "词辅字形码表已加载 " + n + " 字");
                }
            } catch (Throwable t) {
                if (cfgDebug) HeLog.f("ERR", "词辅字形码表加载失败: " + t);
            } finally {
                try { if (in != null) in.close(); } catch (Throwable ignored) {}
            }
            auxShapeMap = m;
        }
    }

    /** 两字词的第二个字，其形码是否以 aux 开头（aux=第5~6码的 1~2 个字母）。 */
    private static boolean auxShapeMatch(String word, String aux) {
        if (word == null || aux == null || aux.isEmpty()) return false;
        if (word.codePointCount(0, word.length()) != 2) return false;
        HashMap<Integer, String[]> m = auxShapeMap;
        if (m == null) return false;
        int c1 = word.codePointAt(0);
        int cp2 = word.codePointAt(Character.charCount(c1));
        String[] ss = m.get(cp2);
        if (ss == null) return false;
        for (String sh : ss) {
            if (sh != null && sh.startsWith(aux)) return true;
        }
        return false;
    }

    /**
     * [常用语接口] 从候选快照中挑出 native 常用语接口注入的虚拟常用语候选（渲染类型 8 的格），
     * 按它们在 words 中出现的原顺序提取，返回 {String[] 词, int[] 在 words 中的原下标}；
     * 等价于原版 dict.get(code) 的 mine 列表 + 原下标（用于 origIdx 映射，保留原生元数据）。
     * 返回 null 表示本编码没有常用语候选。
     */
    private static Object[] extractCommonPhraseCandidates(String[] words, int[] renderType) {
        if (words == null || renderType == null) return null;
        int n = Math.min(words.length, renderType.length);
        String[] tmp = new String[n];
        int[] idx = new int[n];
        int cnt = 0;
        for (int i = 0; i < n; i++) {
            if (renderType[i] != RENDER_TYPE_COMMON_PHRASE) continue;
            String w = words[i];
            if (w == null || w.isEmpty()) continue;
            tmp[cnt] = w;
            idx[cnt] = i;
            cnt++;
        }
        if (cnt == 0) return null;
        String[] mine = cnt == tmp.length ? tmp : Arrays.copyOf(tmp, cnt);
        int[] mineIdx = cnt == idx.length ? idx : Arrays.copyOf(idx, cnt);
        return new Object[]{mine, mineIdx};
    }

    private static String joinInts(int[] a, int n) {
        if (a == null) return "[]";
        StringBuilder sb = new StringBuilder("[");
        int m = Math.min(a.length, n);
        for (int i = 0; i < m; i++) { if (i > 0) sb.append('|'); sb.append(a[i]); }
        if (a.length > m) sb.append("|…+").append(a.length - m);
        return sb.append(']').toString();
    }

    /**
     * 不支持自定义词库的输入模式（九键/英文/手写/笔画等）：剔除快照里 native 常用语接口注入的
     * 常用语格（renderType=8），同步 words/ids/types/aux/renderType/首格标志等数组长度。
     */
    private static String[] stripCommonPhraseCells(Object[] args, String[] words) {
        if (args == null || words == null || words.length == 0) return words;
        int[] rt = args.length > ARG_RENDER_TYPE && args[ARG_RENDER_TYPE] instanceof int[]
                ? (int[]) args[ARG_RENDER_TYPE] : null;
        if (rt == null) return words;
        int n = Math.min(words.length, rt.length);
        int drop = 0;
        for (int i = 0; i < n; i++) {
            if (rt[i] == RENDER_TYPE_COMMON_PHRASE) drop++;
        }
        if (drop == 0) return words;
        int keepN = 0;
        int[] keep = new int[words.length];
        for (int i = 0; i < words.length; i++) {
            if (i < n && rt[i] == RENDER_TYPE_COMMON_PHRASE) continue;
            keep[keepN++] = i;
        }
        if (keepN == 0) {
            // 全部都是词库候选：清空快照候选
            args[ARG_WORDS] = new String[0];
            if (args.length > ARG_IDS) args[ARG_IDS] = new int[0];
            if (args.length > ARG_TYPES) args[ARG_TYPES] = new int[0];
            if (args.length > ARG_RENDER_TYPE) args[ARG_RENDER_TYPE] = new int[0];
            if (args.length > ARG_AUX_1) args[ARG_AUX_1] = new String[0];
            if (args.length > ARG_AUX_2) args[ARG_AUX_2] = new String[0];
            if (args.length > ARG_AUX_3) args[ARG_AUX_3] = new String[0];
            return new String[0];
        }
        String[] kept = new String[keepN];
        int[] origIdx = new int[keepN];
        for (int k = 0; k < keepN; k++) {
            origIdx[k] = keep[k];
            kept[k] = words[keep[k]];
        }
        int[] ids = args[ARG_IDS] instanceof int[] ? (int[]) args[ARG_IDS] : null;
        int[] types = args[ARG_TYPES] instanceof int[] ? (int[]) args[ARG_TYPES] : null;
        int seed = 0;
        if (types != null) {
            for (int i = 0; i < Math.min(types.length, words.length); i++) {
                if (types[i] == 1) { seed = i; break; }
            }
        }
        if (ids != null && types != null) {
            resizeArrays(args, kept, words.length, ids, types, seed);
        } else {
            for (int i = 0; i < words.length; i++) {
                words[i] = i < keepN ? kept[i] : "";
            }
        }
        syncAuxArray(args, ARG_AUX_1, origIdx, keepN);
        syncAuxArray(args, ARG_AUX_2, origIdx, keepN);
        syncAuxArray(args, ARG_AUX_3, origIdx, keepN);
        syncRenderType(args, rt, origIdx, keepN);
        syncFirstFlag(args, origIdx, keepN);
        return kept;
    }

    private static void merge(Object[] args, String code, String[] words, String[] mine,
                              int[] mineIdx, int[] ids, int[] types, boolean exact) {
        int[] inRenderType = args.length > ARG_RENDER_TYPE && args[ARG_RENDER_TYPE] instanceof int[]
                ? ((int[]) args[ARG_RENDER_TYPE]).clone() : null;
        int maxTotal = cfgMaxTotal;
        int own = Math.min(mine.length, maxTotal);
        if (own == 0) {
            clearExact();
            return;
        }

        // 编码切换时清掉上一帧残留的点击与空格状态，避免 TTL 内跨码串味
        Paint prev = lastPaint;
        if (prev == null || !code.equals(prev.code)) {
            clickOrigin = "";
            clickTarget = "";
            spaceArmed = false;
        }

        // 四码单字让位：简单鹤首选是汉字单字时，豆包首选占第 1 位，该字固定排第 2。
        // 不分常用/生僻——位置统一，不必再判断它常不常用。词与符号仍然占第 1 位。
        boolean demote = false;
        String mineFirst = mine[0];
        if (code.length() == 4 && isHanChar(mineFirst)
                && words.length > 0 && words[0] != null && !words[0].isEmpty()
                && !words[0].equals(mineFirst)
                && DictManager.isSingleSecond(appCtx())) {
            // 仅「单字次选」词库（手心挂接整理）让位；小鹤音形/通用词表等完整首选不入此分支
            demote = true;
        }

        int cap = Math.min(maxTotal, own + words.length);
        String[] buf = new String[cap];
        int[] origIdx = new int[cap];
        int total = 0;
        int wordFrom = 0;
        if (demote) {
            buf[total] = words[0];
            origIdx[total] = 0;
            total++;
            wordFrom = 1;
        }
        System.arraycopy(mine, 0, buf, total, own);
        // [常用语接口] 常用语候选本来就在原生快照 words 里，origIdx 记录它们在 words 中的原下标
        // （原版内置词库注入格是 -1 借槽位）。保留原下标后：renderType/aux/types 等数组按原生
        // 元数据搬家（角标自然保留），点击可直连原生常用语格，无需 forcedClickTarget 文本对齐。
        for (int _i = 0; _i < own; _i++) {
            origIdx[total + _i] = (mineIdx != null && _i < mineIdx.length) ? mineIdx[_i] : -1;
        }
        int ownStart = total;
        total += own;

        for (int j = wordFrom; j < words.length; j++) {
            if (total >= cap) break;
            String word = words[j];
            if (word == null || word.isEmpty()) continue;
            // 只跟“简单鹤自己那几格”去重；豆包自己的重复项（如 表情图「😊mua」与普通「mua」文字相同、
            // kind 不同）必须保留，否则 kind=2 的表情包入口会被当重复词删掉（3.8-log11 单版复现消失的原因）。
            if (containsRange(buf, ownStart, ownStart + own, word)) continue;
            buf[total] = word;
            origIdx[total] = j;
            total++;
        }

        String engineFirst = words[0] != null ? words[0] : "";
        String engineSnap = joinList(words, 8);
        String[] shown = total == buf.length ? buf : Arrays.copyOf(buf, total);

        // 注入格借用哪个候选的 ID/类型：优先"第一个词类型候选"，而不是末位。
        // 末位可能是推荐图标表情、用户词或工具项，借来会让豆包把这一格当成"操作项"而不是可上屏的词。
        int seed = 0;
        if (ids != null && types != null) {
            int limit = Math.min(types.length, words.length);
            seed = -1;
            for (int i = 0; i < limit; i++) {
                if (types[i] == 1) {
                    seed = i;
                    break;
                }
            }
            if (seed < 0) seed = 0;
        }

        if (cfgMergeAll && shown.length != words.length && ids != null && types != null) {
            resizeArrays(args, shown, words.length, ids, types, seed);
        } else {
            for (int i = 0; i < words.length; i++) {
                words[i] = i < shown.length ? shown[i] : "";
            }
        }
        // 【实验】把简单鹤自己注入的前 own 格统一标成 type=1（和原生候选0同型），
        // 避免某些 id（如 ofyu 第10格）被 native 当特殊候选不直接上屏。
        try {
            if (cfgMergeAll && (shown.length != words.length) && args[ARG_TYPES] instanceof int[]) {
                int[] tt = (int[]) args[ARG_TYPES];
                for (int ii = 0; ii < own && ii < tt.length; ii++) tt[ii] = 1;
            }
        } catch (Throwable ignored) {
        }
        syncAuxArray(args, ARG_AUX_1, origIdx, shown.length);
        syncAuxArray(args, ARG_AUX_2, origIdx, shown.length);
        syncAuxArray(args, ARG_AUX_3, origIdx, shown.length);
        // args[7] 是渲染类型数组（9=手写找字 View），决定每格画成什么控件。
        // 必须和文字/辅助串一样按 origIdx 搬家，否则功能格的 type=9 留在旧物理格位，
        // 与搬到新位置的"手写找字"文字脱钩 → 手图标粘到简单鹤词上。
        syncRenderType(args, inRenderType, origIdx, shown.length);
        // args[10] 是白框/首选高亮标志。resizeArrays 里它按物理位置复制、没跟文字搬家，
        // 导致功能键(手写找字)的白框滞留在旧格位、落到别的词(窘)上。
        // 按 origIdx 同步：功能格的白框跟着功能键文字走，注入格不高亮。
        syncFirstFlag(args, origIdx, shown.length);

        lastIds = args[ARG_IDS] instanceof int[] ? (int[]) args[ARG_IDS] : null;
        lastTypes = args[ARG_TYPES] instanceof int[] ? (int[]) args[ARG_TYPES] : null;
        lastPaint = new Paint(code, shown, own, ownStart, engineFirst, origIdx);
        paintMode = lastMode;
        barCode = code;
        barWords = shown.clone();
        barOrigIdx = origIdx.clone();
        syncOverlayState();
        if (cfgDebug) {
            HeLog.f("DIAG", "编码=" + code + " 来源kind=" + joinInt(args, ARG_RENDER_TYPE, 14)
                    + " 来源id=" + joinInt(args, ARG_IDS, 14)
                    + " 来源overall=" + joinInt(args, 9, 14)
                    + " 来源flag=" + joinInt(args, ARG_TYPES, 14)
                    + " 原词=" + joinList(words, 14)
                    + " aux3=" + joinText(args, ARG_AUX_1, 12)
                    + " aux4=" + joinText(args, ARG_AUX_2, 12)
                    + " aux5=" + joinText(args, ARG_AUX_3, 12)
                    + " 显示=" + joinList(shown, 14));
            HeLog.f("SNAP", "编码=" + code + " 精确=" + exact + " 模式=" + lastMode
                    + " 简单鹤" + own + "格=" + joinList(mine, 8)
                    + " 豆包" + words.length + "格首=" + engineSnap
                    + " 合并=" + joinList(shown, 12) + " 种子=格" + seed + " 让位=" + demote);
        }

        if (cfgDebug && exact) {
            if (demote) HeLog.throttled("DEMOTE", "编码=" + code + " 单字[" + mineFirst + "]让位，豆包首选[" + words[0] + "]在前");
            HeLog.throttled("EXACT", "[全塞]编码=" + code + " 简单鹤" + own + "格 + 豆包"
                    + (shown.length - own) + "格 = " + shown.length
                    + " 注入格种子=格" + seed);
        }
    }

    /**
     * 同步渲染类型数组 args[7]（决定每格画成哪种 View，9=手写找字）。
     * 与文字/辅助串用同一 origIdx 映射：注入格取首个普通词类型，豆包格按原下标搬家。
     * 这样功能格的渲染类型(9)始终跟着它的文字走，图标不再错位。
     */
    private static void syncRenderType(Object[] args, int[] src, int[] origIdx, int total) {
        if (args.length <= ARG_RENDER_TYPE || !(args[ARG_RENDER_TYPE] instanceof int[])) return;
        if (src == null) return;
        int normal = 0;
        for (int v : src) { if (v != 9) { normal = v; break; } }
        int[] copy = new int[total];
        for (int i = 0; i < total; i++) {
            int j = origIdx[i];
            if (j >= 0 && j < src.length) {
                copy[i] = src[j];
            } else {
                // 补全/注入格（快照里没有对应原格）按普通候选渲染；原版即用 normal。
                // 若设成 8（常用语 View）会与引擎原生常用语列表冲突/重复渲染。
                copy[i] = normal;
            }
        }
        args[ARG_RENDER_TYPE] = copy;
    }

    /**
     * args[10]（白框/首选高亮标志）：让高亮落在简单鹤置顶首选(第 0 格)上。
     * 原生第 0 格=1(首选)，但 resizeArrays 按物理位置复制，注入后高亮滞留在旧格位。
     * 这里直接指定：第 0 格(简单鹤置顶词)高亮，其余格(含豆包词、功能键)不高亮；
     * 功能键的白框由它自己的 View 绘制，不依赖此标志。
     */
    private static void syncFirstFlag(Object[] args, int[] origIdx, int total) {
        if (args.length <= ARG_TYPES || !(args[ARG_TYPES] instanceof int[])) return;
        int[] copy = new int[total];
        if (total > 0) copy[0] = 1;   // 简单鹤置顶首选高亮
        args[ARG_TYPES] = copy;
    }

    /** 调试：把 args[idx] 里的 int[] 前 n 项拼成字符串。 */
    private static String joinText(Object[] args, int idx, int n) {
        if (args == null || args.length <= idx || !(args[idx] instanceof String[])) return "-";
        String[] a = (String[]) args[idx];
        StringBuilder sb = new StringBuilder("[");
        int m = Math.min(a.length, n);
        for (int i = 0; i < m; i++) { if (i > 0) sb.append('|'); sb.append(a[i] == null ? "∅" : a[i]); }
        if (a.length > m) sb.append("|…+").append(a.length - m);
        sb.append(']');
        return sb.toString();
    }

    private static String joinInt(Object[] args, int idx, int n) {
        if (args == null || args.length <= idx || !(args[idx] instanceof int[])) return "-";
        int[] a = (int[]) args[idx];
        StringBuilder sb = new StringBuilder("[");
        int m = Math.min(a.length, n);
        for (int i = 0; i < m; i++) { if (i > 0) sb.append('|'); sb.append(a[i]); }
        if (a.length > m) sb.append("|…+").append(a.length - m);
        sb.append(']');
        return sb.toString();
    }

    /** 日志用：把候选数组拼成 [a | b | c | …+N]，最多 max 项。 */
    private static String joinList(String[] arr, int max) {
        if (arr == null || arr.length == 0) return "[]";
        StringBuilder sb = new StringBuilder("[");
        int n = Math.min(arr.length, max);
        for (int i = 0; i < n; i++) {
            if (i > 0) sb.append(" | ");
            String w = arr[i];
            sb.append(w == null ? "" : w);
        }
        if (arr.length > n) sb.append(" | …+").append(arr.length - n);
        sb.append(']');
        return sb.toString();
    }

    private static boolean containsWord(String[] arr, int count, String target) {
        for (int i = 0; i < count; i++) {
            if (target.equals(arr[i])) return true;
        }
        return false;
    }

    /** 在 buf[from,to) 范围内查找 target，用于只对简单鹤段去重。 */
    private static boolean containsRange(String[] arr, int from, int to, String target) {
        for (int i = Math.max(0, from); i < Math.min(to, arr.length); i++) {
            if (target.equals(arr[i])) return true;
        }
        return false;
    }

    /**
     * 按合并后的精确下标映射辅助串：简单鹤自有格置 null（回退为词本身），
     * 豆包顺延格按去重后的原始下标取值，避免跳过重复词导致辅助提示错位。
     */
    private static void syncAuxArray(Object[] args, int argIdx, int[] origIdx, int total) {
        if (args.length <= argIdx || !(args[argIdx] instanceof String[])) return;
        String[] src = (String[]) args[argIdx];
        if (src.length == 0) return;
        String[] copy = new String[total];
        for (int i = 0; i < total; i++) {
            int j = origIdx[i];
            if (j >= 0 && j < src.length) {
                copy[i] = src[j];
            }
        }
        args[argIdx] = copy;
    }

    /**
     * 词数组换成等长副本，同步扩缩候选 ID / 类型 / 偏移数组。
     * 扩展时注入格借用 seed 格的 ID/类型（默认第一个"词"类型候选），
     * 偏移数组仍复制末值让"子候选展开"分支退化为空；收窄时截断尾部避免空白格。
     */
    private static void resizeArrays(Object[] args, String[] shown, int base, int[] ids, int[] types, int seed) {
        int size = shown.length;
        args[ARG_WORDS] = shown;

        int seedIdx = 0;
        if (base > 0 && ids.length > 0 && types.length > 0) {
            seedIdx = Math.max(0, Math.min(seed, Math.min(base - 1, Math.min(ids.length, types.length) - 1)));
        }
        int copyLen = Math.min(base, size);

        // 候选 id（index）按“显示位置”顺序重排 0..size-1。
        // 豆包 1.5.10 的原始 ids 里特殊项（表情图 kind=2、手写找字 kind=9）是 -1，
        // 按物理位置复制会把 -1 带到普通候选上 → 点击回传 args[1]=-1，模块按索引取不到格、
        // 豆包 native 也认不出 → 点了没反应（如 mua 的第一个普通 mua）。重排后
        // args[1] 始终等于显示格号，与模块/豆包两侧的假设一致。
        int[] newIds = new int[size];
        for (int i = 0; i < size; i++) newIds[i] = i;
        args[ARG_IDS] = newIds;

        int[] newTypes = new int[size];
        System.arraycopy(types, 0, newTypes, 0, copyLen);
        if (size > base) {
            int fillType = types.length > 0 ? types[seedIdx] : 1;
            Arrays.fill(newTypes, base, size, fillType);
        }
        args[ARG_TYPES] = newTypes;

        if (args.length > ARG_OFFSETS && args[ARG_OFFSETS] instanceof int[]) {
            int[] offsets = (int[]) args[ARG_OFFSETS];
            if (offsets.length == base + 1) {
                int[] newOffsets = new int[size + 1];
                int offCopy = Math.min(offsets.length, newOffsets.length);
                System.arraycopy(offsets, 0, newOffsets, 0, offCopy);
                if (newOffsets.length > offsets.length) {
                    int last = offsets[offsets.length - 1];
                    Arrays.fill(newOffsets, offsets.length, newOffsets.length, last);
                }
                args[ARG_OFFSETS] = newOffsets;
            } else {
                args[ARG_OFFSETS] = null;
                if (cfgDebug) {
                    HeLog.throttled("WARN", "偏移数组长度 " + offsets.length + " ≠ " + (base + 1) + "，置空兜底");
                }
            }
        }
    }

    /** 自定义词库支持的输入模式：全拼26(kPinyin26=0)、双拼(3)、五笔(6)。九键(1)/英文(2)不支持词库。 */
    private static boolean isSupportedInputMode(int mode) {
        return mode == 0 || mode == 3 || mode == 6;
    }

    private static boolean isTypingCode(String code) {
        for (int i = 0; i < code.length(); i++) {
            char c = code.charAt(i);
            if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')) continue;
            if (c == '\'' || c == ' ') continue;
            return false;
        }
        return true;
    }

    /**
     * 彻底放手：清空当前编码状态 <b>以及画面快照</b>。
     */
    private static void clearExact() {
        if (cfgDebug) {
            try {
                StackTraceElement[] st = new Throwable().getStackTrace();
                String who = st.length > 1 ? st[1].getClassName() + "#" + st[1].getMethodName()
                        + ":" + st[1].getLineNumber() : "?";
                String who2 = st.length > 2 ? st[2].getClassName() + "#" + st[2].getMethodName()
                        + ":" + st[2].getLineNumber() : "?";
                HeLog.f("CLEAR", "清 lastPaint code=" + (lastPaint != null ? lastPaint.code : "-")
                        + " by " + who + " <- " + who2);
            } catch (Throwable ignored) {
            }
        }
        lastPaint = null;
        syncOverlayState();
        clickOrigin = "";
        clickTarget = "";
        spaceArmed = false;
        lastIds = null;
        lastTypes = null;
    }

    private static void resetPartialSelection() {
        inPartialSelection = false;
        pendingPartialClick = false;
        clickedCodeLen = 0;
        lastSnapshotCodeLen = 0;
    }

    private static void probeLong(String code) {
        if (longSamples.size() >= 60 || !longSamples.add(code)) return;
        StringBuilder parts = new StringBuilder();
        for (int i = 0; i < code.length(); i += 2) {
            if (parts.length() > 0) parts.append('|');
            parts.append(code, i, Math.min(code.length(), i + 2));
        }
        HeLog.f("LONGSKIP", "编码=" + code + " 长度=" + code.length()
                + " 双拼切分=" + parts + "，交还豆包");
    }

    // =====================================================================
    // 点击：记下"被点那一格显示的是什么"
    // =====================================================================

    /** 表情包入口（kind=2 表情图）点击最终走 showEmojiView(true, keyword, "cand")，打日志确认。 */
    private static void hookEmojiView(Class<?> keyboard) {
        try {
            XposedBridge.hookAllMethods(keyboard, "showEmojiView", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    try {
                        Object[] a = param.args;
                        HeLog.f("EMOJI", "showEmojiView(" + (a.length > 0 ? a[0] : "-")
                                + ", [" + (a.length > 1 ? a[1] : "-") + "], ["
                                + (a.length > 2 ? a[2] : "-") + "])");
                    } catch (Throwable ignored) {}
                }
            });
            HeLog.f("INIT", "showEmojiView Hook 已安装");
        } catch (Throwable t) {
            HeLog.f("ERR", "showEmojiView hook 失败: " + t);
        }
    }

    /** 探测用：给 switchKeyboard / setChineseBoard / commitSymbol 等打点，确认逗号、中英键走了哪个调用。 */
    private static void hookKeyEvents(final Class<?> keyboard) {
        try {
            int hooked = 0;
            for (final java.lang.reflect.Method m : keyboard.getDeclaredMethods()) {
                String n = m.getName();
                if (!(n.equals("switchKeyboard") || n.equals("setChineseBoard")
                        || n.equals("setChineseBoardWithCompletion") || n.equals("switchToMainKeyboard")
                        || n.equals("IsEnglishKeyboard") || n.equals("commitSymbol")
                        || n.equals("setKeyboardSwitchEntrySource") || n.equals("onFunctionKey"))) continue;
                try {
                    XposedBridge.hookMethod(m, new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            if (!cfgDebug) return;
                            StringBuilder sb = new StringBuilder();
                            if (param.args != null) {
                                for (Object a : param.args) sb.append('[').append(a).append(']');
                            }
                            Paint p = lastPaint;
                            HeLog.f("KEYHOOK", m.getName() + " args=" + sb
                                    + " 画面码=" + (p != null ? p.code : "-")
                                    + " 画面=" + (p != null ? joinList(p.shown, 8) : "-"));
                        }

                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            if (!cfgDebug) return;
                            if ("IsEnglishKeyboard".equals(m.getName())) {
                                HeLog.f("KEYHOOK", m.getName() + " 返回=" + param.getResult());
                            }
                        }
                    });
                    hooked++;
                } catch (Throwable ignored) {}
            }
            HeLog.f("INIT", "按键探测 Hook 已安装 数量=" + hooked);
        } catch (Throwable t) {
            HeLog.f("ERR", "按键探测 Hook 失败: " + t);
        }
    }

    /** 切到数字/符号/手写等别的键盘时（switchKeyboard / setInputMode）隐藏覆盖键。 */
    private static void hookKeyboardSwitch(Class<?> keyboard) {
        try {
            for (final String name : new String[]{"switchKeyboard", "setInputMode"}) {
                XposedBridge.hookAllMethods(keyboard, name, new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        try {
                            hideOverlay();
                            if (cfgDebug) {
                                HeLog.f("OVERLAY", name + " args="
                                        + (param.args != null ? java.util.Arrays.toString(param.args) : ""));
                            }
                        } catch (Throwable ignored) {
                        }
                    }
                });
            }
            // 实际切数字/符号/英文板走 native 的板式变更，会回调这个静态方法
            XposedBridge.hookAllMethods(keyboard, "onKeyboardBoardTypeChanged", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    try {
                        hideOverlay();
                        if (cfgDebug) {
                            HeLog.f("KBDTYPE", "onKeyboardBoardTypeChanged 当前板式=" + currentBoardType());
                        }
                    } catch (Throwable ignored) {
                    }
                }
            });
            // 删除键上滑清空（清掉输入内容/候选）
            for (final String name : new String[]{"doUpClearAction", "clearSwipeText"}) {
                try {
                    XposedBridge.hookAllMethods(keyboard, name, new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            try {
                                hideOverlay();
                                if (cfgDebug) {
                                    HeLog.f("OVERLAY", name + " -> 隐藏覆盖键");
                                }
                            } catch (Throwable ignored) {
                            }
                        }
                    });
                } catch (Throwable ignored) {
                }
            }
            HeLog.f("INIT", "键盘切换 Hook 已安装");
        } catch (Throwable t) {
            HeLog.f("ERR", "键盘切换 Hook 失败: " + t);
        }
    }

    /** 编码被清空（删完最后一个字等）时豆包会调 updateComposition("",""…)：借此收起覆盖键。 */
    private static void hookUpdateComposition(Class<?> keyboard) {
        try {
            int n = 0;
            for (final Method m : keyboard.getDeclaredMethods()) {
                if (!"updateComposition".equals(m.getName())) continue;
                if (m.getParameterTypes().length < 2) continue;
                if (m.getParameterTypes()[0] != String.class || m.getParameterTypes()[1] != String.class) continue;
                XposedBridge.hookMethod(m, new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        try {
                            Object[] a = param.args;
                            if (a != null && a.length >= 2 && a[0] instanceof String && a[1] instanceof String) {
                                String s1 = (String) a[0], s2 = (String) a[1];
                                if (s1.isEmpty() && s2.isEmpty()) {
                                    if (lastPaint != null || barWords != null) {
                                        // 必须先清 barWords：desiredOverlayCount 在 lastPaint==null 时会退回用 barWords，
                                        // 不清的话清空编码后仍按旧候选数显示覆盖键。
                                        barWords = null;
                                        barCode = "";
                                        barOrigIdx = null;
                                        origWords = null;
                                        clearExact();
                                        logOverlayState("hide updateComposition空编码");
                                    }
                                }
                            }
                        } catch (Throwable ignored) {
                        }
                    }
                });
                n++;
            }
            if (cfgDebug) HeLog.f("INIT", "编码清空 Hook 已安装 数量=" + n);
        } catch (Throwable t) {
            HeLog.f("ERR", "编码清空 Hook 失败: " + t);
        }
    }

    /** 展开候选栏（更多候选面板）时立刻隐藏覆盖键；收起后由新快照再决定显示。 */
    private static void hookMoreCandidatePanel(Class<?> keyboard) {
        try {
            XposedBridge.hookAllMethods(keyboard, "notifyMoreCandidateSnapshot", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    hideOverlay();
                }
            });
            HeLog.f("INIT", "更多候选面板 Hook 已安装");
        } catch (Throwable t) {
            HeLog.f("ERR", "更多候选面板 Hook 失败: " + t);
        }
    }

    /**
     * 豆包功能菜单（ToolboxKeyboardView：语音输入/表情/键盘选择/智能整理/常用语/剪贴板/定制工具栏/手写找字）：
     * 打开时立刻隐藏覆盖键 2/3，并在其可见期间持续压制（desiredOverlayCount/applyOverlayNow 检查 toolboxPanelVisible）。
     * 该菜单通过 View.setVisibility(0) 显示，没有单独 show 方法可挂。
     */
    private static void hookToolboxPanel() {
        try {
            XposedBridge.hookAllMethods(android.view.View.class, "setVisibility", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    try {
                        Object self = param.thisObject;
                        if (self == null || param.args == null || param.args.length < 1
                                || !(param.args[0] instanceof Integer)) return;
                        String cn = self.getClass().getName();
                        if (!cn.contains("ToolboxKeyboardView")) return;
                        int vis = (Integer) param.args[0];
                        if (vis == android.view.View.VISIBLE) {
                            toolboxPanelVisible = true;
                            hideOverlay();
                            if (cfgDebug) HeLog.f("OVL", "Toolbox 菜单打开 -> 隐藏覆盖键");
                        } else if (vis == android.view.View.GONE || vis == android.view.View.INVISIBLE) {
                            toolboxPanelVisible = false;
                            if (cfgDebug) HeLog.f("OVL", "Toolbox 菜单关闭 vis=" + vis);
                        }
                    } catch (Throwable ignored) {
                    }
                }
            });
            HeLog.f("INIT", "Toolbox 功能菜单 Hook(View.setVisibility) 已安装");
        } catch (Throwable t) {
            HeLog.f("ERR", "Toolbox 菜单 Hook 失败: " + t);
        }
    }

    /** 输入框切换/收起键盘等生命周期：立刻隐藏覆盖键（新输入框有候选时再由快照显示）。 */
    private static void hookImeLifecycle(ClassLoader loader) {
        try {
            Class<?> ime = Class.forName("com.bytedance.android.doubaoime.ImeService", false, loader);
            for (final String name : new String[]{"onStartInput", "onFinishInput",
                    "onStartInputView", "onFinishInputView"}) {
                try {
                    XposedBridge.hookAllMethods(ime, name, new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            hideOverlay();
                            try { CpNative.ensure(appCtx()); } catch (Throwable ignored) { }
                        }
                    });
                } catch (Throwable ignored) {
                }
            }
            HeLog.f("INIT", "输入法生命周期 Hook 已安装");
        } catch (Throwable t) {
            HeLog.f("ERR", "输入法生命周期 Hook 失败: " + t);
        }
    }

    /** [feat] 记录 KeyboardView 实例与触摸坐标，并准备候选覆盖键。 */
    private static void hookKeyboardTouch(ClassLoader loader) {
        try {
            Class<?> kv = Class.forName("com.bytedance.android.input.keyboard.KeyboardView", false, loader);
            XposedBridge.hookAllConstructors(kv, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        Object t = param.thisObject;
                        if (t instanceof android.view.View) {
                            kbViewRef = new java.lang.ref.WeakReference<>((android.view.View) t);
                        }
                    } catch (Throwable ignored) {
                    }
                }
            });
            XposedBridge.hookAllMethods(kv, "onTouchEvent", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    try {
                        Object t = param.thisObject;
                        if (t instanceof android.view.View) {
                            kbViewRef = new java.lang.ref.WeakReference<>((android.view.View) t);
                        }
                        if (param.args == null || param.args.length < 1) return;
                        if (!(param.args[0] instanceof android.view.MotionEvent)) return;
                        android.view.MotionEvent ev = (android.view.MotionEvent) param.args[0];
                        int a = ev.getActionMasked();
                        android.view.View v = (android.view.View) param.thisObject;
                        if (a == android.view.MotionEvent.ACTION_DOWN
                                || a == android.view.MotionEvent.ACTION_UP) {
                            lastKbTouchAt = System.currentTimeMillis();
                            lastKbTouchX = ev.getX();
                            lastKbTouchY = ev.getY();
                            lastKbTouchW = v.getWidth();
                            lastKbTouchH = v.getHeight();
                        }
                        if (!cfgDebug) return;
                        probeIvm(v);
                        HeLog.f("TOUCH", "a=" + a + " x=" + (int) ev.getX() + " y=" + (int) ev.getY()
                                + " rawX=" + (int) ev.getRawX() + " rawY=" + (int) ev.getRawY()
                                + " w=" + v.getWidth() + " h=" + v.getHeight()
                                + " 码=" + (lastPaint != null ? lastPaint.code : "-"));
                    } catch (Throwable ignored) {
                    }
                }
            });
            XposedBridge.hookAllMethods(kv, "onVisibilityChanged", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        android.view.View v = (android.view.View) param.thisObject;
                        if (v != null && (v.getVisibility() != android.view.View.VISIBLE || !v.isShown())) {
                            hideOverlay();
                        }
                    } catch (Throwable ignored) {
                    }
                }
            });
            XposedBridge.hookAllMethods(kv, "onWindowVisibilityChanged", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        if (param.args != null && param.args.length > 0
                                && param.args[0] instanceof Integer
                                && ((Integer) param.args[0]) != android.view.View.VISIBLE) {
                            hideOverlay();
                        }
                    } catch (Throwable ignored) {
                    }
                }
            });
            XposedBridge.hookAllMethods(kv, "onDetachedFromWindow", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    hideOverlay();
                }
            });
            XposedBridge.hookAllMethods(kv, "onSizeChanged", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    if (!overlaySuppressed && overlayShownCount >= 2) {
                        requestOverlayUpdate(overlayShownCount);
                    }
                }
            });
            HeLog.f("INIT", "触摸/覆盖键 Hook 已安装");        } catch (Throwable t) {
            HeLog.f("ERR", "触摸探测 Hook 失败: " + t);
        }
    }

    // =====================================================================
    // [feat] 候选覆盖键：输入态有候选时，在逗号键上盖「2」、中英键上盖「3」
    // =====================================================================

    private static volatile boolean overlaySuppressed;
    private static volatile String overlayLastState = "";

    private static void logOverlayState(String st) {
        if (!cfgDebug) return;
        if (st.equals(overlayLastState)) return;
        overlayLastState = st;
        HeLog.f("OVL", st);
    }

    /** 提交/结束/键盘隐藏时调用：强制隐藏，直到下一次真正的候选快照再把覆盖键显示出来。 */
    private static void hideOverlay() {
        overlaySuppressed = true;
        overlayShownCount = 0;
        try {
            if (uiHandler == null) uiHandler = new android.os.Handler(android.os.Looper.getMainLooper());
            uiHandler.removeCallbacks(overlayWatchdog);
            uiHandler.post(new Runnable() {
                @Override
                public void run() {
                    applyOverlayNow();
                }
            });
        } catch (Throwable ignored) {
        }
    }

    private static int desiredOverlayCount() {
        if (!isOverlayEnabled()) return 0;
        if (toolboxPanelVisible) return 0;
        if (overlaySuppressed) return 0;
        if (!isAllowedBoard()) return 0;
        // 注意：不要用 KeyboardJni.hasPreedit()（= SelectionTracker.composingLength>0）做闸门。
        // 有的宿主（如小米笔记的多行编辑框）不上报 composing 区间，hasPreedit() 恒为 false，
        // 导致明明有候选却不显示覆盖键。是否有候选以 snapshot 维护的 lastPaint/barWords 为准。
        Paint p = lastPaint;
        if (p != null && p.shown != null) return p.shown.length;
        String[] w = barWords;
        return w != null ? w.length : 0;
    }

    /** 当前键盘板式（KeyboardJni.getCurrentKbdType 返回 InputBoardType.ordinal）。 */
    private static int currentBoardType() {
        try {
            Class<?> kc = keyboardClassRef;
            if (kc == null) return -1;
            Method gi = getKeyboardJniMethod;
            if (gi == null) {
                gi = kc.getDeclaredMethod("getKeyboardJni");
                gi.setAccessible(true);
                getKeyboardJniMethod = gi;
            }
            Object inst = gi.invoke(null);
            Method m = getCurrentKbdTypeMethod;
            if (m == null) {
                m = kc.getDeclaredMethod("getCurrentKbdType");
                m.setAccessible(true);
                getCurrentKbdTypeMethod = m;
            }
            Object r = m.invoke(inst);
            return r instanceof Integer ? (Integer) r : -1;
        } catch (Throwable t) {
            return -1;
        }
    }

        /**
     * 覆盖键 2/3 支持的键盘板式：拼音26键/双拼（kPinyin26=0）、拼音九键（kPinyin9=1）、
     * 英文26键（kEnglish26=2）、五笔（kWubi=7）。
     * 符号/数字/手写/笔画等其它板式不显示。
     * -1 表示拿不到板式，保守放行。
     */
    private static boolean isAllowedBoard() {
        int bt = currentBoardType();
        if (bt < 0) return true;
        return bt == 0 || bt == 1 || bt == 2 || bt == 7;
    }

    /** 当前是否仍有组合/预编辑状态（KeyboardJni.hasPreedit 静态方法）。拿不到时保守返回 true。 */
    private static boolean hasPreeditSafe() {
        try {
            Class<?> kc = keyboardClassRef;
            if (kc == null) return true;
            Method m = hasPreeditMethod;
            if (m == null) {
                m = kc.getDeclaredMethod("hasPreedit");
                m.setAccessible(true);
                hasPreeditMethod = m;
            }
            Object r = m.invoke(null);
            return !(r instanceof Boolean) || (Boolean) r;
        } catch (Throwable t) {
            return true;
        }
    }

    private static void syncOverlayState() {
        requestOverlayUpdate(desiredOverlayCount());
    }

    private static final Runnable overlayWatchdog = new Runnable() {
        @Override
        public void run() {
            try {
                int expect = desiredOverlayCount();
                if (expect != overlayShownCount) {
                    requestOverlayUpdate(expect);
                    return;
                }
                if (overlayShownCount >= 2 && uiHandler != null) {
                    // 顺便每 300ms 重新贴一次（键盘高度/大小调节后自动跟上）
                    applyOverlayNow();
                }
            } catch (Throwable ignored) {
            }
        }
    };

    private static void requestOverlayUpdate(int count) {
        overlaySuppressed = false;
        if (count >= 2 && (!isAllowedBoard() || !isOverlayEnabled() || toolboxPanelVisible)) count = 0;
        overlayShownCount = count;
        try {
            if (uiHandler == null) uiHandler = new android.os.Handler(android.os.Looper.getMainLooper());
            uiHandler.removeCallbacks(overlayWatchdog);
            uiHandler.post(new Runnable() {
                @Override
                public void run() {
                    applyOverlayNow();
                }
            });
        } catch (Throwable ignored) {
        }
    }

    private static volatile int cachedLayoutStyle = -1;
    private static volatile long cachedLayoutStyleAt;

    /** 豆包「26键 键盘布局」：0 数字符号键合并 / 1 数字符号键分开 / 2 逗句号键分开。 */
    private static int kbdLayoutStyle(android.content.Context ctx) {
        long now = System.currentTimeMillis();
        if (cachedLayoutStyle >= 0 && now - cachedLayoutStyleAt < 1000) return cachedLayoutStyle;
        int v = 0;
        try {
            if (ctx != null) {
                // R.string.xxx_number_symbol_key_style（1.5.10 固定 id）
                String key = ctx.getString(2131821261);
                Class<?> sc = Class.forName("com.bytedance.android.input.common.SettingsConfigNext", false, ctx.getClassLoader());
                Method d = sc.getDeclaredMethod("d", String.class);
                d.setAccessible(true);
                Object o = d.invoke(null, key);
                if (o instanceof Integer) v = (Integer) o;
            }
        } catch (Throwable t) {
            if (cfgDebug) HeLog.throttled("STYLEERR", "读取键盘布局样式失败: " + t);
        }
        if (v < 0 || v > 2) v = 0;
        cachedLayoutStyle = v;
        cachedLayoutStyleAt = now;
        return v;
    }

    private static volatile boolean ivmELoaded;
    private static java.lang.reflect.Method ivmEMethod;

    /** 读取 InputViewModel.e()（键盘底部留白/安全区高度，px）；失败返回 -1。 */
    private static int ivmBottomInset(android.view.View kb) {
        try {
            if (!ivmELoaded) {
                ivmELoaded = true;
                Class<?> ivm = Class.forName("com.bytedance.android.input.keyboard.areacontrol.InputViewModel", false,
                        kb.getClass().getClassLoader());
                java.lang.reflect.Method m = ivm.getDeclaredMethod("e");
                m.setAccessible(true);
                ivmEMethod = m;
            }
            if (ivmEMethod != null) {
                Object o = ivmEMethod.invoke(null);
                if (o instanceof Integer) {
                    int v = (Integer) o;
                    if (v >= 0 && v <= 300) return v;
                }
            }
        } catch (Throwable ignored) { }
        return -1;
    }

    private static volatile long ivmProbeAt;

    /** 临时诊断：记录 InputViewModel 实际键区高度/工具栏/candidate 值，任何一次键盘触摸都会打。 */
    private static void probeIvm(android.view.View kb) {
        long now = System.currentTimeMillis();
        if (now - ivmProbeAt < 1200L) return;
        ivmProbeAt = now;
        try {
            int kw = kb.getWidth(), kh = kb.getHeight();
            android.util.DisplayMetrics dm = kb.getContext().getResources().getDisplayMetrics();
            int[] loc = new int[2];
            try { kb.getLocationOnScreen(loc); } catch (Throwable ignored) { }
            android.view.ViewParent vp = kb.getParent();
            StringBuilder dsb = new StringBuilder("kh=" + kh + " kw=" + kw
                    + " dens=" + dm.density + " dpi=" + dm.densityDpi
                    + " scr=" + dm.widthPixels + "x" + dm.heightPixels
                    + " loc=" + loc[0] + "," + loc[1]
                    + " par=" + (vp instanceof android.view.View ? (((android.view.View) vp).getWidth() + "x" + ((android.view.View) vp).getHeight()) : "null"));
            try {
                Class<?> ivm = Class.forName("com.bytedance.android.input.keyboard.areacontrol.InputViewModel", false,
                        kb.getClass().getClassLoader());
                for (String fn : new String[]{"v", "w", "i", "l", "a"}) {
                    try {
                        java.lang.reflect.Field ff = ivm.getField(fn);
                        dsb.append(' ').append(fn).append('=').append(ff.getInt(null));
                    } catch (Throwable ignored) { }
                }
                for (java.lang.reflect.Field ff : ivm.getDeclaredFields()) {
                    try {
                        if (!java.lang.reflect.Modifier.isStatic(ff.getModifiers())) continue;
                        if (ff.getType() != int.class) continue;
                        if (ff.getName().length() > 3) continue;
                        ff.setAccessible(true);
                        dsb.append(' ').append(ff.getName()).append('=').append(ff.getInt(null));
                    } catch (Throwable ignored) { }
                }
                for (String mn : new String[]{"a", "c", "d", "h", "j", "e"}) {
                    try {
                        java.lang.reflect.Method mm = ivm.getDeclaredMethod(mn);
                        mm.setAccessible(true);
                        dsb.append(' ').append(mn).append("()=").append(mm.invoke(null));
                    } catch (Throwable ignored) { }
                }
                try {
                    java.lang.reflect.Method mi = ivm.getDeclaredMethod("i", boolean.class);
                    mi.setAccessible(true);
                    dsb.append(" i(false)=").append(mi.invoke(null, false));
                } catch (Throwable ignored) { }
            } catch (Throwable t) {
                dsb.append(" IVMERR=").append(t);
            }
            HeLog.f("IVMD", dsb.toString());
        } catch (Throwable t) {
            HeLog.f("IVMD", "ERR=" + t);
        }
    }

    private static void applyOverlayNow() {
        try {
            int count = overlayShownCount;
            android.view.View kb = kbViewRef != null ? kbViewRef.get() : null;
            if (kb == null) { logOverlayState("kb=null count=" + count); return; }
            if (overlaySuppressed) count = 0;
            if (count >= 2 && (!isAllowedBoard() || !isOverlayEnabled() || toolboxPanelVisible)) count = 0;
            if (!kb.isShown() || kb.getWindowVisibility() != android.view.View.VISIBLE) count = 0;
            android.view.ViewParent vp = kb.getParent();
            if (!(vp instanceof android.view.ViewGroup)) {
                logOverlayState("parent不是ViewGroup count=" + count + " vp=" + vp);
                return;
            }
            android.view.ViewGroup parent = (android.view.ViewGroup) vp;
            if (count < 2) {
                if (overlayBtn2 != null) overlayBtn2.setVisibility(android.view.View.GONE);
                if (overlayBtn3 != null) overlayBtn3.setVisibility(android.view.View.GONE);
                if (uiHandler != null) uiHandler.removeCallbacks(overlayWatchdog);
                logOverlayState("hide count=" + count + " sup=" + overlaySuppressed
                        + " board=" + currentBoardType() + " preedit=" + hasPreeditSafe()
                        + " shown=" + kb.isShown() + " winVis=" + kb.getWindowVisibility());
                return;
            }
            boolean swapNow = isSwap23Enabled();
            if (overlayBtn2 == null || overlaySwapApplied != swapNow) {
                if (overlayBtn2 != null) {
                    try { if (overlayBtn2.getParent() instanceof android.view.ViewGroup) ((android.view.ViewGroup) overlayBtn2.getParent()).removeView(overlayBtn2); } catch (Throwable ignored) {}
                }
                if (overlayBtn3 != null) {
                    try { if (overlayBtn3.getParent() instanceof android.view.ViewGroup) ((android.view.ViewGroup) overlayBtn3.getParent()).removeView(overlayBtn3); } catch (Throwable ignored) {}
                }
                overlayBtn2 = makeOverlayButton(parent.getContext(), swapNow ? "3" : "2", swapNow ? 2 : 1);
                overlayBtn3 = makeOverlayButton(parent.getContext(), swapNow ? "2" : "3", swapNow ? 1 : 2);
                overlaySwapApplied = swapNow;
            }
            // 深浅色切换/皮肤重建时 KeyboardView 的 parent 可能整个换新，
            // 旧 parent 还引用着覆盖键（getParent 非空）→ 必须显式改挂到当前 parent。
            ensureOverlayAttached(parent, overlayBtn2);
            ensureOverlayAttached(parent, overlayBtn3);
            try {
                overlayBtn2.bringToFront();
                overlayBtn3.bringToFront();
            } catch (Throwable ignored) {
            }
            int kw = kb.getWidth(), kh = kb.getHeight();
            if (kw <= 0 || kh <= 0) {
                logOverlayState("等布局 kw=" + kw + " kh=" + kh + " count=" + count);
                if (uiHandler != null) {
                    uiHandler.removeCallbacks(overlayWatchdog);
                    uiHandler.postDelayed(overlayWatchdog, 200);
                }
                return;
            }
            // 底排键位置随「键盘高度」设置线性变化（实测 KeyboardView 高度 h=858 与 h=1313）：
            //   底排顶 = 0.745*h + 56，底 = h - 20（KeyboardView 内坐标）。
            // 覆盖键四周各多盖 3px，边沿/圆角都压住原键，避免从缝隙点到下面的键。
            int rowTop = (int) Math.round(kh * 0.745) + 56 - 3;
            // 底部留白：小米实测 kh 700~1305 恒为 20px（保持不变）；
            // 更矮的键盘（未校准，如他机 kh=527）按键盘高度等比缩小（527 → 约 12px）。
            float bottomPad = kh < 700 ? (20f * kh / 858f) : 20f;
            // 矮键盘（kh<700）实测覆盖键比原键偏下约 4px：去掉 3px 外扩，下沿与原键底齐平
            int bottomEdge = kh < 700 ? 0 : 3;
            int rowBottom = (int) Math.round(kh - bottomPad) + bottomEdge;
            int fullH = Math.max(48, rowBottom - rowTop);
            float cy = rowTop + fullH / 2f + 2.5f;
            // 按截图实测原键：公式高 fullH 比原键上下各多约4.5px（878 时原键 711.5..856.5，高146）；
            // 三种「26键 键盘布局」底排键位置/宽度不同（1200 宽实测）：
            //   0 数字符号键合并：，。键 251..360(110) 双英 822..934(113)
            //   1 数字符号键分开：符号16..157 123 174..296 ，313..414(102) 双英786..918(133)
            //   2 逗句号键分开：  符号16..157 123 174..295 ，312..413(102) 。785..886(102) 双英903..1025
            // 圆角半径≈18（0.123×bh）。布局 2 用户要求 2 在「，」、3 在「。」。
            int layoutStyle = kbdLayoutStyle(kb.getContext());
            int boardNow = currentBoardType();
            // 用户四次实测：26键等顶部还差 0.5px、九键还差 1.5px，按下沿保持继续上移：
            //   26键：高 fullH-5=149、中心 +1.0 → top=710.5（上移0.5）
            //   九键再补 0.5px：高 fullH+4=158、中心 -4.25 → top=700.75
            // 以默认高度（KeyboardView h=878、fullH=154）实测完美位置为基准，按键盘高度等比缩放：
            //   默认/英文/五笔：高 149、下沿=rowBottom-1.5 → top=710.5、bottom=859.5
            //   九键：高 158、下沿=rowBottom-2.25 → top=700.75、bottom=858.75
            // 键盘高度调节改变 fullH 时，高度与下沿偏移都按 fullH/154 缩放，保持完整覆盖原键。
            probeIvm(kb);
            float vScale = fullH / 154f;
            // 截图实测校准（底排键视觉高度 bh）：
            //   最低 kh=700  fullH=108 → 原键高约110；旧等比 bh=104 顶边缺6px
            //   默认 kh=878  fullH=154 → 基准 bh=149（用户认可的位置，保持不变）
            //   最高 kh=1305 fullH=263 → 原键高约257；旧等比 bh=254 顶边缺约3px
            // 在 fullH 108/154/263 三个实测点间线性插值，下沿公式保持不变（上下沿贴合）。
            float baseBh;
            if (fullH <= 84f) {
                baseBh = 85f;
            } else if (fullH <= 108f) {
                baseBh = 85f + (fullH - 84f) * (110f - 85f) / (108f - 84f);
            } else if (fullH <= 154f) {
                baseBh = 110f + (fullH - 108f) * (149f - 110f) / (154f - 108f);
            } else if (fullH <= 263f) {
                baseBh = 149f + (fullH - 154f) * (257f - 149f) / (263f - 154f);
            } else {
                baseBh = 257f + (fullH - 263f) * (257f - 149f) / (263f - 154f);
            }
            int bh;
            float cyUse;
            if (boardNow == 1) {
                // 九键以 26键校准高度按 158/149 比例跟随（基准 149→158 不变）
                bh = Math.max(44, Math.round(baseBh * (158f / 149f)));
                cyUse = (rowBottom - 2.25f * vScale) - bh / 2f;
            } else {
                bh = Math.max(44, Math.round(baseBh));
                cyUse = (rowBottom - 1.5f * vScale) - bh / 2f;
            }
            float cx2, cx3;
            int bw2, bw3;
            if (boardNow == 1) {
                // 拼音九键（1200 宽截图复核）：底排 123 键 x233..368（宽136，中心300.5）、
                // 中/英键 x831..966（宽136，中心898.5）、键高153、键框 y2270..2422。
                // 2 盖「123」、3 盖「中/英」，用浮点中心对齐原键；高度 151（含抗锯齿边即153）。
                cx2 = kw * 0.2504167f; bw2 = Math.max(44, Math.round(kw * 0.113333f));
                cx3 = kw * 0.748750f; bw3 = Math.max(44, Math.round(kw * 0.113333f));
            } else if (layoutStyle == 2) {
                cx2 = Math.round(kw * 0.3021f); bw2 = Math.max(44, Math.round(kw * 0.0850f));
                cx3 = Math.round(kw * 0.6963f); bw3 = Math.max(44, Math.round(kw * 0.0850f));
            } else if (layoutStyle == 1) {
                cx2 = Math.round(kw * 0.3029f); bw2 = Math.max(44, Math.round(kw * 0.0850f));
                cx3 = Math.round(kw * 0.7100f); bw3 = Math.max(44, Math.round(kw * 0.1108f));
            } else {
                // 布局0 实测（1200 宽截图复核）：原「，。」键 251..360（宽110，中心305.5）。
                // 之前 +1 且 0.0933（112px）导致 2 键宽 2px、右偏 1px；现对齐原键。
                cx2 = Math.round(kw * 0.2546f); bw2 = Math.max(44, Math.round(kw * 0.0917f));
                cx3 = Math.round(kw * 0.7317f); bw3 = Math.max(44, Math.round(kw * 0.0942f));
            }
            // 原键圆角实测半径 20px（1200 宽、默认高度下 26键/九键均约 20，拟合 r=20 精确吻合边界），
            // 随键盘高度等比缩放：20 × fullH/154。
            float cornerRadius = 20f * vScale;
            layoutOverlayPx(overlayBtn2, kb, cx2, cyUse, bw2, bh, cornerRadius);
            layoutOverlayPx(overlayBtn3, kb, cx3, cyUse, bw3, bh, cornerRadius);
            updateOverlayStyle(kb);
            overlayBtn2.setVisibility(count >= 2 ? android.view.View.VISIBLE : android.view.View.GONE);
            overlayBtn3.setVisibility(count >= 3 ? android.view.View.VISIBLE : android.view.View.GONE);
            logOverlayState("show count=" + count + " attached2=" + (overlayBtn2.getParent() == parent)
                    + " attached3=" + (overlayBtn3.getParent() == parent)
                    + " vis2=" + overlayBtn2.getVisibility() + " vis3=" + overlayBtn3.getVisibility()
                    + " kw=" + kw + " kh=" + kh + " board=" + currentBoardType() + " style=" + layoutStyle);
            if (uiHandler != null) {
                uiHandler.removeCallbacks(overlayWatchdog);
                uiHandler.postDelayed(overlayWatchdog, 300);
            }
        } catch (Throwable t) {
            HeLog.f("ERR", "覆盖按钮更新失败: " + t);
        }
    }

    private static void ensureOverlayAttached(android.view.ViewGroup parent, android.view.View btn) {
        if (btn == null || parent == null) return;
        android.view.ViewParent cur = btn.getParent();
        if (cur == parent) return;
        try {
            if (cur instanceof android.view.ViewGroup) {
                ((android.view.ViewGroup) cur).removeView(btn);
            }
        } catch (Throwable ignored) {
        }
        try {
            parent.addView(btn, new android.view.ViewGroup.LayoutParams(1, 1));
        } catch (Throwable ignored) {
        }
    }

    private static void layoutOverlayPx(android.view.View btn, android.view.View kb,
                                        float cxLocal, float cyLocal, int bw, int bh, float radius) {
        android.view.ViewGroup.LayoutParams lp = btn.getLayoutParams();
        if (lp != null) {
            lp.width = bw;
            lp.height = bh;
            btn.setLayoutParams(lp);
        }
        float cx = kb.getLeft() + cxLocal;
        float cy = kb.getTop() + cyLocal;
        btn.setX(cx - bw / 2f);
        btn.setY(cy - bh / 2f);
        try {
            android.graphics.drawable.Drawable bg = btn.getBackground();
            if (bg instanceof android.graphics.drawable.GradientDrawable) {
                // 圆角对齐原键：默认高度实测半径 20px，随键盘高度按 20×fullH/154 缩放
                ((android.graphics.drawable.GradientDrawable) bg).setCornerRadius(radius);
            }
        } catch (Throwable ignored) {
        }
    }

    private static android.view.View makeOverlayButton(android.content.Context ctx, String text,
                                                       final int candIndex) {
        android.widget.TextView tv = new android.widget.TextView(ctx);
        tv.setText(text);
        tv.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 16);
        tv.setTextColor(overlayTextColor);
        tv.setGravity(android.view.Gravity.CENTER);
        android.graphics.drawable.GradientDrawable bg = new android.graphics.drawable.GradientDrawable();
        bg.setShape(android.graphics.drawable.GradientDrawable.RECTANGLE);
        bg.setCornerRadius(14f);
        bg.setColor(overlayBgColor);
        tv.setBackground(bg);
        tv.setClickable(true);
        tv.setFocusable(false);
        tv.setOnClickListener(new android.view.View.OnClickListener() {
            @Override
            public void onClick(android.view.View v) {
                chooseCandidateFromOverlay(candIndex);
            }
        });
        tv.setOnTouchListener(new android.view.View.OnTouchListener() {
            @Override
            public boolean onTouch(android.view.View v, android.view.MotionEvent ev) {
                try {
                    if (ev != null) {
                        int act = ev.getActionMasked();
                        if (act == android.view.MotionEvent.ACTION_DOWN) {
                            setOverlayPressed(v, true);
                            playKeyFeedback();
                        } else if (act == android.view.MotionEvent.ACTION_UP
                                || act == android.view.MotionEvent.ACTION_CANCEL) {
                            setOverlayPressed(v, false);
                            // 点击会同步触发快照/刷新，此时 View 仍处于 pressed 状态，
                            // updateOverlayStyle 可能把背景重新刷成按下色；post 到本次事件结束后再复位。
                            final android.view.View fv = v;
                            v.post(new Runnable() {
                                @Override
                                public void run() {
                                    setOverlayPressed(fv, false);
                                }
                            });
                        }
                    }
                } catch (Throwable ignored) {
                }
                return false;
            }
        });
        return tv;
    }

    /**
     * 跟豆包原生 skin 配色（assets/skin/default/values/colors.xml 与 dark_colors.xml）：
     * keybutton_bk 浅色 #FFFFFFFF；深色 rgba(255,255,255,0.28) 叠在 keyboard default_bk #3D3D3D
     * 上合成不透明 #FF737373（直接画原色会把底下的原键再叠一层变亮，所以用合成后的实色）。
     * keybutton_pushed_bk 浅色 #FFBDC2C8；深色 rgba(255,255,255,0.08) 叠 #3D3D3D = #FF4D4D4D。
     * keybutton_text 浅色 #FF000000；深色 rgba(255,255,255,0.95) 叠 #737373 = #FFF8F8F8。
     */
    private static void updateOverlayStyle(android.view.View kb) {
        boolean dark = false;
        try {
            int mode = kb.getContext().getResources().getConfiguration().uiMode
                    & android.content.res.Configuration.UI_MODE_NIGHT_MASK;
            dark = (mode == android.content.res.Configuration.UI_MODE_NIGHT_YES);
        } catch (Throwable ignored) {
        }
        overlayBgColor = dark ? 0xFF737373 : 0xFFFFFFFF;
        overlayPressedColor = dark ? 0xFF4D4D4D : 0xFFBDC2C8;
        overlayTextColor = dark ? 0xFFF8F8F8 : 0xFF000000;
        // 字体与字母键一致：豆包 skin `key_letter` = qihei、weight 380、size 57；
        // KeyboardView.getQiheiTypeface() 就是这份 qihi 字体对象（res 字体）。
        try {
            if (overlayTypeface == null) {
                Class<?> kv = Class.forName("com.bytedance.android.input.keyboard.KeyboardView", false,
                        kb.getClass().getClassLoader());
                Method m = kv.getDeclaredMethod("getQiheiTypeface");
                m.setAccessible(true);
                Object tf = m.invoke(null);
                if (tf instanceof android.graphics.Typeface) {
                    android.graphics.Typeface base = (android.graphics.Typeface) tf;
                    try {
                        overlayTypeface = android.graphics.Typeface.create(base, 380, false);
                    } catch (Throwable t2) {
                        overlayTypeface = base;
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        // 字号按键盘高缩放（0.06996*h 再调大 10% → 0.076956*h）
        float textPx = kb.getHeight() > 0 ? kb.getHeight() * 0.070f : 0f;
        for (android.view.View v : new android.view.View[]{overlayBtn2, overlayBtn3}) {
            if (v == null) continue;
            try {
                if (v instanceof android.widget.TextView) {
                    android.widget.TextView tv = (android.widget.TextView) v;
                    tv.setTextColor(overlayTextColor);
                    if (overlayTypeface != null) tv.setTypeface(overlayTypeface);
                    if (textPx > 0f) {
                        tv.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, textPx);
                    }
                }
                android.graphics.drawable.Drawable bg = v.getBackground();
                if (bg instanceof android.graphics.drawable.GradientDrawable) {
                    // 按下色由触摸监听单独控制（DOWN 变灰 / UP+post 复位）；
                    // 不用系统 v.isPressed()，否则点击后快照刷新可能把底色残留成灰色。
                    ((android.graphics.drawable.GradientDrawable) bg).setColor(overlayBgColor);
                }
            } catch (Throwable ignored) {
            }
        }
    }

    private static void setOverlayPressed(android.view.View v, boolean pressed) {
        try {
            if (v == null) return;
            android.graphics.drawable.Drawable bg = v.getBackground();
            if (bg instanceof android.graphics.drawable.GradientDrawable) {
                ((android.graphics.drawable.GradientDrawable) bg)
                        .setColor(pressed ? overlayPressedColor : overlayBgColor);
            }
        } catch (Throwable ignored) {
        }
    }

    /** 复用豆包自己的按键反馈：KeyboardJni.PlayKeyClick(KeySound.KEYBOARD=2, KeyVibrate.STANDARD=1)，
     *  会按豆包的键盘声音/震动设置以及铃声模式来响/震，和普通字母键一致。 */
    private static void playKeyFeedback() {
        try {
            Class<?> kc = keyboardClassRef;
            if (kc == null) return;
            Method m = playKeyClickMethod;
            if (m == null) {
                m = kc.getDeclaredMethod("PlayKeyClick", int.class, int.class);
                m.setAccessible(true);
                playKeyClickMethod = m;
            }
            m.invoke(null, 2, 1);
        } catch (Throwable t) {
            if (cfgDebug) HeLog.f("ERR", "按键反馈调用失败: " + t);
        }
    }

    /** 合并格下标 -> 豆包原生候选下标（注入格返回 -1）。 */
    private static int nativeIndexFor(int mergedIdx) {
        Paint p = lastPaint;
        int[] oi = (p != null && p.origIdx != null) ? p.origIdx : barOrigIdx;
        if (oi != null && mergedIdx >= 0 && mergedIdx < oi.length) return oi[mergedIdx];
        return -1;
    }

    private static void invokeNativeClick(int index, String code, String word) {
        // 传入的 index 是「合并后显示格」下标。豆包原生 onCandidateBarItemButtonUp 按自己的
        // 候选下标取词，所以必须换算成原生下标；否则插入简单鹤词后下标错位，
        // 点第3格(合并索引2)会取到原生第3格(如 xrze 的"选")，提交后剩尾段(ze)还得再选。
        int nativeIdx = nativeIndexFor(index);
        boolean injected = (nativeIdx < 0);
        int replayIdx;
        if (injected) {
            // 该格是模块注入的简单鹤词，原生无对应候选：借一个能正常提交的原生槽位走原生点击，
            // 提交文本用 forcedClickTarget 对齐成显示词，编码随之正常清空（避免直接 executeCommit 不清编码）。
            replayIdx = -1;
            // 优先在豆包原生候选里找“词等于目标词”的格：这样原生按索引提交的就是正确词，
            // 不会像之前借到原生格2(买)那样提交单字剩尾段(买gw)。
            String[] orig = origWords;
            if (orig != null) {
                for (int j = 0; j < orig.length; j++) {
                    if (word.equals(orig[j])) { replayIdx = j; break; }
                }
            }
            // 没找到同名原生格：退而借一个能正常提交的原生槽位，提交文本用 forcedClickTarget 对齐。
            if (replayIdx < 0) {
                String[] shown = null;
                Paint p = lastPaint;
                if (p != null && p.shown != null) shown = p.shown;
                else if (barWords != null) shown = barWords;
                if (shown != null) {
                    for (int j = 0; j < Math.min(8, shown.length); j++) {
                        int nj = nativeIndexFor(j);
                        if (nj < 0) continue;
                        String s = shown[j];
                        if (s != null && !s.isEmpty() && !"手写找字".equals(s)) { replayIdx = nj; break; }
                    }
                }
            }
            if (replayIdx < 0) replayIdx = 0;
            forcedClickTarget = word;
            clickTarget = word;
            clickOrigin = "";
            clickAt = System.currentTimeMillis();
        } else {
            replayIdx = nativeIdx;
            // 非注入格：原生会提交正确词，清掉可能残留的对齐值，避免 onExecuteCommit 误替换。
            clickTarget = "";
            clickOrigin = "";
        }
        boolean invoked = false;
        try {
            Method m = candUpMethodRef;
            Class<?> kc = keyboardClassRef;
            if (m != null && kc != null) {
                Method getInst = kc.getDeclaredMethod("getKeyboardJni");
                getInst.setAccessible(true);
                Object inst = getInst.invoke(null);
                // 先调原生 Down 注册按下时刻，否则原生 Up 会因 DOWN 时间过旧/为零判定为长按，不提交。
                if (downMethodRef != null) {
                    Object[] da = new Object[9];
                    da[0] = 0; da[1] = replayIdx; da[2] = replayIdx;
                    da[3] = word; da[4] = ""; da[5] = code; da[6] = word;
                    da[7] = Boolean.FALSE; da[8] = Boolean.FALSE;
                    lastDownAt = System.currentTimeMillis();
                    try { downMethodRef.invoke(inst, da); } catch (Throwable ignored) {}
                }
                Object[] a = buildCandidateUpArgs(code, replayIdx, word);
                selfInvokingCandidate = true;
                try {
                    m.invoke(inst, a);
                    invoked = true;
                } finally {
                    selfInvokingCandidate = false;
                    if (injected) forcedClickTarget = "";
                }
                if (cfgDebug) {
                    HeLog.f("OVERLAY", "重放候选点击 index=" + index + " 原生=" + nativeIdx
                            + (injected ? "(注入格借原生" + replayIdx + ")" : "")
                            + " 码=" + code + " 词=[" + word + "] 成功 args="
                            + java.util.Arrays.toString(a));
                }
            }
        } catch (Throwable t) {
            if (injected) forcedClickTarget = "";
            HeLog.f("ERR", "重放候选点击失败 index=" + index + " 词=" + word + " : " + t);
        }
        if (invoked || !injected) return;
        // 兜底：重放失败时仍用 executeCommit 模板直接提交（至少词能上屏）
        try {
            Class<?> kc = keyboardClassRef;
            Object[] tpl = execCommitTemplate;
            if (kc != null && tpl != null && tpl.length >= 9) {
                Object[] a = tpl.clone();
                a[0] = word;
                if (a[3] instanceof CharSequence) a[3] = "";
                if (a[4] instanceof CharSequence) a[4] = word;
                Method em = null;
                for (Method mm : kc.getDeclaredMethods()) {
                    if ("executeCommit".equals(mm.getName()) && mm.getParameterTypes().length == 9) {
                        em = mm;
                        break;
                    }
                }
                if (em != null) {
                    em.setAccessible(true);
                    selfInvokingCandidate = true;
                    try {
                        em.invoke(null, a);
                    } finally {
                        selfInvokingCandidate = false;
                    }
                    if (cfgDebug) HeLog.f("OVERLAY", "回退直接提交 index=" + index + " 词=[" + word + "] via template executeCommit");
                }
            }
        } catch (Throwable t) {
            HeLog.f("ERR", "直接提交失败 index=" + index + " : " + t);
        }
    }

    private static void chooseCandidateFromOverlay(int index) {
        String[] list = null;
        String code = null;
        Paint paint = lastPaint;
        if (paint != null && paint.shown != null) {
            list = paint.shown;
            code = paint.code;
        } else if (barWords != null) {
            list = barWords;
            code = barCode;
        }
        if (list == null || index < 0 || index >= list.length) {
            hideOverlay();
            return;
        }
        String word = list[index];
        if (word == null || word.isEmpty()) {
            hideOverlay();
            return;
        }
        overlayShownCount = 0;
        hideOverlay();
        if (cfgDebug) {
            HeLog.f("OVERLAY", "点击覆盖键 index=" + index + " 原生=" + nativeIndexFor(index)
                    + " 码=" + code + " 词=[" + word + "] 画面=" + joinList(list, 8));
        }
        invokeNativeClick(index, code, word);
    }

    private static Object[] buildCandidateUpArgs(String code, int index, String word) {
        Object[] tpl = candUpTemplate;
        Object[] a;
        if (tpl != null && tpl.length == 12) {
            a = tpl.clone();
        } else {
            a = new Object[12];
            a[0] = 0; a[1] = 0; a[2] = 0;
            a[3] = ""; a[4] = ""; a[5] = ""; a[6] = "";
            a[7] = 0; a[8] = 0;
            a[9] = Boolean.FALSE; a[10] = Boolean.FALSE;
            a[11] = null;
        }
        a[0] = 0;
        a[1] = index;
        a[2] = index;
        a[3] = word;
        a[4] = "";
        a[5] = code;
        a[6] = word;
        // 关键：模板来自真实点击时 a7/a8 可能带“第二页/偏移”信息（如 1,2），
        // 原样回灌 native 会走翻页路径不直接上屏（只把错词塞进预编辑）。
        // 覆盖键/劫持点击统一清零，按“第一页普通候选点击”处理。
        if (a.length > 7) a[7] = 0;
        if (a.length > 8) a[8] = 0;
        if (a.length > 9) a[9] = Boolean.FALSE;
        if (a.length > 10) a[10] = Boolean.FALSE;
        a[11] = null;
        return a;
    }

    private static void hookCandidateTouch(Class<?> keyboard) {
        // 1.5.8 的 onCandidateBarItemButtonUp 末尾多了 Runnable 参数（11 参），
        // 1.5.7 是 10 参。按名字 hook 所有重载，避免写死签名导致漏挂。
        try {
            XposedBridge.hookAllMethods(keyboard, "onCandidateBarItemButtonUp", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    try {
                        onCandidateUp(param);
                    } catch (Throwable t) {
                        HeLog.f("ERR", "点击处理异常: " + t);
                    }
                }
            });
            HeLog.f("INIT", "候选点击 Hook 已安装（全重载）");
        } catch (Throwable t) {
            HeLog.f("ERR", "未找到 onCandidateBarItemButtonUp: " + t);
        }

        Method down = findMethod(keyboard, "onCandidateBarItemButtonDown",
                int.class, int.class, int.class,
                String.class, String.class, String.class, String.class,
                boolean.class, boolean.class);
        if (down != null) {
            downMethodRef = down;
            XposedBridge.hookMethod(down, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    lastDownAt = System.currentTimeMillis();
                    spaceArmed = false;
                }
            });
        }
    }

    /**
     * 实测参数语义（来自真机日志）：
     * {@code [1]} 与 {@code [2]} = 被点格子的索引，{@code [3]} = 豆包引擎自己的词，
     * {@code [5]} = 当前编码。用索引直接取画面，不靠词去猜。
     */
    private static void onCandidateUp(XC_MethodHook.MethodHookParam param) {
        spaceArmed = false;
        lastTapAt = System.currentTimeMillis();

        Object[] args = param.args;
        if (args == null || args.length < 7) return;
        if (auxNativeClick) {
            if (cfgDebug) HeLog.throttled("NATIVECLICK", "大列表态：点击交还豆包 index="
                    + (args[1] instanceof Integer ? args[1] : "?"));
            return;
        }

        int index = args[1] instanceof Integer ? (Integer) args[1] : -1;
        String engineWord = args[3] instanceof String ? (String) args[3] : "";
        String code = args[5] instanceof String ? (String) args[5] : "";
        candUpTemplate = args.clone();

        if (cfgDebug) {
            long now = System.currentTimeMillis();
            long held = lastDownAt > 0 ? now - lastDownAt : -1;
            int[] ids = lastIds;
            int[] types = lastTypes;
            String idText = (ids != null && index >= 0 && index < ids.length) ? String.valueOf(ids[index]) : "未记录";
            String typeText = (types != null && index >= 0 && index < types.length) ? String.valueOf(types[index]) : "未记录";
            boolean overThreshold = held >= 0 && longPressTimeout > 0 && held >= longPressTimeout;
            int kind = args.length > 0 && args[0] instanceof Integer ? (Integer) args[0] : -99;
            int overall = args.length > 2 && args[2] instanceof Integer ? (Integer) args[2] : -99;
            String origText = args.length > 4 && args[4] instanceof String ? (String) args[4] : "";
            String commitText = args.length > 6 && args[6] instanceof String ? (String) args[6] : "";
            HeLog.f("TAP", "argc=" + args.length + " 编码=" + code + " 格" + index
                    + " kind=" + kind + " overall=" + overall
                    + " 显示=[" + engineWord + "] 原文=[" + origText + "] commit=[" + commitText + "]"
                    + " 按住=" + (held < 0 ? "DOWN未捕获" : held + "ms")
                    + " 阈值=" + longPressTimeout + "ms"
                    + " id=" + idText + " type=" + typeText
                    + " a7=" + (args.length > 7 ? args[7] : "-")
                    + " a8=" + (args.length > 8 ? args[8] : "-")
                    + " a9=" + (args.length > 9 ? args[9] : "-")
                    + " a10=" + (args.length > 10 ? args[10] : "-")
                    + " a11=" + (args.length > 11 ? args[11] : "-")
                    + (overThreshold ? " ← 已超阈值，豆包会当长按处理" : ""));
        }

        // 我们自己注入的点击（覆盖键/劫持重放）：跳过 hijack 与 clickTarget 对齐设置，
        // 否则会用原生索引去查合并列表，把对齐词写成错位的注入词（如 xrze 选第3格"选则"
        // 被误对齐成"蔙"）。对齐词已由 invokeNativeClick 按显示词设好，这里不覆盖。
        if (selfInvokingCandidate) return;

        // 所有普通候选点击（kind=0）统一由模块按“显示词”重放 onCandidateBarItemButtonUp：
        // 1.5.10 原生点击对某些 id / 分页格会走特殊分支，只把词塞进预编辑而不提交
        // （如 ofyu 的 ⑥⑧⑨⑩ → 欧服鱼/欧非鱼），或点了没反应。
        if (!selfInvokingCandidate && kindOf(args) == 0 && index >= 0) {
            String[] hl = null;
            String hc = null;
            Paint hp = lastPaint;
            if (hp != null && hp.shown != null) {
                hl = hp.shown;
                hc = hp.code;
            } else if (barWords != null) {
                hl = barWords;
                hc = barCode;
            }
            String w = (hl != null && index < hl.length) ? hl[index] : engineWord;
            String c2 = (hc != null && !hc.isEmpty()) ? hc : code;
            if (w != null && !w.isEmpty()) {
                if (cfgDebug) {
                    String rawW = (origWords != null && index < origWords.length) ? origWords[index] : "<无原生格>";
                    HeLog.f("HIJACK", "改由模块按显示词提交 编码=" + c2 + " 格" + index
                            + " 显示=[" + w + "] 原生词=[" + rawW + "] 画面码=" + hc);
                }
                param.setResult(null);
                final int hi = index;
                final String fw = w;
                final String fc = c2;
                try {
                    if (uiHandler == null) uiHandler = new android.os.Handler(android.os.Looper.getMainLooper());
                    uiHandler.post(new Runnable() {
                        @Override
                        public void run() {
                            hideOverlay();
                            invokeNativeClick(hi, fc, fw);
                        }
                    });
                } catch (Throwable ignored) {
                }
                return;
            }
        }

        int baseLen = !code.isEmpty() ? code.length() : lastSnapshotCodeLen;
        if (baseLen > 0) {
            clickedCodeLen = baseLen;
            pendingPartialClick = true;
        }

        Paint paint = lastPaint;
        String[] clickWords = null;
        String clickCode = null;
        if (paint != null && paint.shown != null) {
            clickWords = paint.shown;
            clickCode = paint.code;
        } else if (barWords != null && barCode != null && !barCode.isEmpty()) {
            // 快照可能刚被清理掉(lastPaint==null)，但候选栏显示的仍是 barCode/barWords 那批；
            // 用它们也能还原用户点的是第几格显示词。
            clickWords = barWords;
            clickCode = barCode;
        }
        if (clickWords == null || index < 0 || index >= clickWords.length) {
            if (cfgDebug) {
                HeLog.f("CLICKUP", "编码=" + code + " 格" + index + " 无画面或越界"
                        + " 画面=" + (clickWords == null ? "无" : clickCode + "/" + clickWords.length + "格"));
            }
            return;
        }

        if (code.isEmpty() || (clickCode != null && !clickCode.isEmpty() && !code.equals(clickCode))) {
            if (cfgDebug) {
                HeLog.throttled("CLICKUP", "编码=" + code + " 与画面[" + clickCode + "]不符，不干预");
            }
            return;
        }

        String shownWord = clickWords[index];
        if (shownWord == null || shownWord.isEmpty()) return;
        // 即使与引擎词相同也记录：1.5.10 候选点击按 id 取引擎词，
        // 注入格可能出现 args[3] 是显示文字、native 实际提交同 id 豆包原词（如 ⑩ → 欧飞）；
        // 由 executeCommit 等上屏出口统一对齐成显示词。
        clickOrigin = engineWord;
        clickTarget = (forcedClickTarget != null && !forcedClickTarget.isEmpty()) ? forcedClickTarget : shownWord;
        clickAt = System.currentTimeMillis();
        if (cfgDebug) {
            HeLog.f("CLICK", "编码=" + code + " 格" + index + " 显示[" + shownWord
                    + "] 引擎[" + engineWord + "]" + (shownWord.equals(engineWord) ? " (同文也记录)" : ""));
        }
    }

    private static int kindOf(Object[] args) {
        try {
            return (args != null && args.length > 0 && args[0] instanceof Integer) ? (Integer) args[0] : -1;
        } catch (Throwable t) {
            return -1;
        }
    }

    private static Method findMethod(Class<?> owner, String name, Class<?>... params) {
        try {
            Method method = owner.getDeclaredMethod(name, params);
            method.setAccessible(true);
            return method;
        } catch (Throwable ignored) {
            return null;
        }
    }

    /**
     * 最后一道闸：豆包真正落到输入框的文本只有这里一个出口。
     * 若它给的还是引擎词，就换成用户看到的那一格。
     */
    private static void hookCommitText(ClassLoader loader) {
        try {
            Class<?> wrapper = Class.forName(IC_WRAPPER, false, loader);
            Method commit = wrapper.getDeclaredMethod("commitText", CharSequence.class, int.class);
            XposedBridge.hookMethod(commit, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    try {
                        onCommitText(param);
                    } catch (Throwable t) {
                        HeLog.f("ERR", "commitText 处理异常: " + t);
                    }
                }
            });
            HeLog.f("INIT", "commitText Hook 已安装（上屏最后一道闸）");
            // 删除键清空等会走 deleteSurroundingText，顺手隐藏覆盖键
            try {
                Method del = wrapper.getDeclaredMethod("deleteSurroundingText", int.class, int.class);
                XposedBridge.hookMethod(del, new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        try {
                            hideOverlay();
                        } catch (Throwable ignored) {
                        }
                    }
                });
            } catch (Throwable ignored) {
            }
        } catch (Throwable t) {
            HeLog.f("ERR", "commitText Hook 失败: " + t);
        }

        // 记录实际写入的编码串，用于判断候选快照是否落后于输入
        try {
            Class<?> target = null;
            try {
                target = Class.forName(IC_WRAPPER, false, loader);
            } catch (Throwable ignored) {
            }
            if (target == null) target = Class.forName("android.view.inputmethod.InputConnectionWrapper", false, loader);
            Method compose = null;
            try {
                compose = target.getDeclaredMethod("setComposingText", CharSequence.class, int.class);
            } catch (Throwable ignored) {
            }
            if (compose == null) {
                Class<?> base = Class.forName("android.view.inputmethod.InputConnectionWrapper", false, loader);
                compose = base.getDeclaredMethod("setComposingText", CharSequence.class, int.class);
            }
            XposedBridge.hookMethod(compose, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    try {
                        Object a0 = param.args.length > 0 ? param.args[0] : null;
                        lastComposing = a0 instanceof CharSequence ? a0.toString() : "";
                        composingAt = System.currentTimeMillis();
                        if (lastComposing == null || lastComposing.trim().isEmpty()) {
                            hideOverlay();
                        }
                    } catch (Throwable ignored) {
                    }
                }
            });
            try {
                Method finish = target.getDeclaredMethod("finishComposingText");
                finish.setAccessible(true);
                XposedBridge.hookMethod(finish, new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        hideOverlay();
                    }
                });
            } catch (Throwable ignored) {
            }
            HeLog.f("INIT", "setComposingText Hook 已安装（快照新鲜度）");
        } catch (Throwable t) {
            HeLog.f("ERR", "setComposingText Hook 失败: " + t);
        }
    }

        private static void onCommitText(XC_MethodHook.MethodHookParam param) {
        Object[] args = param.args;
        if (args == null || args.length < 2) return;
        if (!(args[0] instanceof CharSequence)) return;

        resetPartialSelection();
        long now = System.currentTimeMillis();
        String text = args[0].toString();
        final String beforeText = text;
        final String beforeCode = lastPaint != null ? lastPaint.code : "";
        try {
            // ① 点击对齐（兜底，不限制必须含汉字，兼容引擎给出纯字母/符号词的场景）
            String target = clickTarget;
            if (cfgClickFix && target != null && !target.isEmpty()) {
                if (now - clickAt > cfgClickTtlMs) {
                    clickTarget = "";
                    clickOrigin = "";
                } else if (text.equals(target)) {
                    clickTarget = "";
                    clickOrigin = "";
                    return;
                } else if (!text.equals(target) && !text.endsWith(target) && text.length() <= 6) {
                    args[0] = target;
                    clickTarget = "";
                    clickOrigin = "";
                    if (cfgDebug) HeLog.f("CLICKFIX", "上屏 " + text + " -> " + target + "（对齐候选栏显示）");
                    return;
                } else if (cfgDebug) {
                    HeLog.f("CLICKMISS", "点击后上屏[" + text + "]，与显示[" + target + "]/引擎[" + clickOrigin + "]都不符");
                }
            }

            // ② 空格兜底：若豆包对纯字母/符号候选跳过 DoCommit 直接走 commitText
            if (cfgSpaceOverride && spaceArmed) {
                spaceArmed = false;
                if (now - spaceAt > cfgSpaceTtlMs) return;
                Paint paint = lastPaint;
                if (paint == null || paint.shown.length == 0) return;
                String first = paint.first();
                if (first == null || first.isEmpty() || text.equals(first)) return;
                if (shouldSpaceReplace(text, paint.engineFirst, paint.code)) {
                    args[0] = first;
                    if (cfgDebug) HeLog.f("SPACEPUT", "编码=" + paint.code + " 空格(commitText) " + text + " -> " + first);
                }
            }
        } finally {
            hideOverlay();
            if (cfgDebug) {
                Paint p = lastPaint;
                HeLog.f("COMMIT", "原文=[" + beforeText + "] 上屏=[" + args[0]
                        + "] 画面码=" + beforeCode + " 当前码=" + (p != null ? p.code : "-")
                        + " 画面=" + (p != null ? joinList(p.shown, 8) : "-")
                        + " 引擎首=[" + (p != null ? p.engineFirst : "") + "]");
            }
        }
    }

    // =====================================================================
    // MIUI 字体回退缓存
    // =====================================================================

    /**
     * miui.util.TypefaceHelper 的 fallback 缓存是坏的：它把「自己新建的字体」存进
     * sFontMap，却拿「调用方传进来的原字体」去比较，两者永不相等，于是每次都重建
     * FontCollection（百毫秒级，且持类锁）。这里按「入参实例 + 字重」补一层有效缓存。
     */
    private static void installTypefaceCache(ClassLoader loader) {
        if (!cfgTypefaceCache) {
            HeLog.f("INIT", "字体回退缓存=OFF（配置 typeface_cache=0）");
            return;
        }
        Class<?> helper;
        try {
            helper = Class.forName("miui.util.TypefaceHelper", false, loader);
        } catch (Throwable t) {
            HeLog.f("INIT", "未找到 miui.util.TypefaceHelper，跳过字体回退缓存");
            return;
        }

        try {
            XposedBridge.hookAllMethods(helper, "checkFallbackFont", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    Object in = firstArg(param);
                    if (in == null) return;
                    TfCacheEntry entry = tfLookup("c", in, tfWeight(in));
                    if (entry != null && entry.matches(in)) {
                        tfHit();
                        param.setResult(entry.out);
                    }
                }

                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    if (param.hasThrowable()) return;
                    Object in = firstArg(param);
                    if (in == null) return;
                    tfStore("c", in, tfWeight(in), param.getResult());
                }
            });
            HeLog.f("INIT", "已挂 checkFallbackFont 缓存");
        } catch (Throwable t) {
            HeLog.f("ERR", "hook checkFallbackFont 失败: " + t);
        }

        try {
            XposedBridge.hookAllMethods(helper, "createTypeface", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    Object in = firstArg(param);
                    if (in == null) return;
                    int style = intArg(param, 1);
                    TfCacheEntry entry = tfLookup("t", in, style);
                    if (entry != null && entry.matches(in)) {
                        tfHit();
                        param.setResult(entry.out);
                    }
                }

                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    if (param.hasThrowable()) return;
                    Object in = firstArg(param);
                    Object out = param.getResult();
                    if (in == null || out == null) return;
                    tfStore("t", in, intArg(param, 1), out);
                }
            });
            HeLog.f("INIT", "已挂 createTypeface 缓存");
        } catch (Throwable t) {
            HeLog.f("ERR", "hook createTypeface 失败: " + t);
        }
    }

    private static Object firstArg(XC_MethodHook.MethodHookParam param) {
        if (param.args == null || param.args.length == 0) return null;
        return param.args[0];
    }

    private static int intArg(XC_MethodHook.MethodHookParam param, int index) {
        if (param.args == null || param.args.length <= index) return 0;
        Object v = param.args[index];
        return v instanceof Integer ? ((Integer) v).intValue() : 0;
    }

    private static int tfWeight(Object typeface) {
        if (!(typeface instanceof Typeface)) return 0;
        try {
            return ((Typeface) typeface).getWeight();
        } catch (Throwable ignored) {
            return 0;
        }
    }

    private static String tfKey(String tag, Object in, int variant) {
        return tag + "|" + System.identityHashCode(in) + "|" + variant;
    }

    private static TfCacheEntry tfLookup(String tag, Object in, int variant) {
        synchronized (TF_CACHE) {
            return TF_CACHE.get(tfKey(tag, in, variant));
        }
    }

    private static void tfStore(String tag, Object in, int variant, Object out) {
        synchronized (TF_CACHE) {
            if (TF_CACHE.size() > 96) TF_CACHE.clear();
            TF_CACHE.put(tfKey(tag, in, variant), new TfCacheEntry(in, out));
            tfCacheMiss++;
        }
    }

    private static void tfHit() {
        int hits;
        synchronized (TF_CACHE) {
            hits = ++tfCacheHits;
        }
        if (cfgDebug && hits % 200 == 0) {
            HeLog.f("TFCACHE", "命中 " + hits + " 次 / 重建 " + tfCacheMiss + " 次");
        }
    }

    private static void tfMiss() {
        synchronized (TF_CACHE) {
            tfCacheMiss++;
        }
    }

    // =====================================================================
    // 空格
    // =====================================================================

    private static void hookSpaceKey(Class<?> keyboard) {
        try {
            XposedBridge.hookAllMethods(keyboard, "DoFunctionKey", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    Object[] args = param.args;
                    if (args == null || args.length == 0 || !(args[0] instanceof Integer)) return;
                    int key = (Integer) args[0];
                    if (key != FN_KEY_SPACE && key != FN_KEY_STOP) return;
                    armSpace();
                }
            });
            // 1.5.8+：空格键改为独立触摸组件，上屏走 native commitForSpace /
            // commitForSpaceDoubleClick，不再经过 DoFunctionKey 的 key=3 分支。
            // 在它们调用前布防，后面 DoCommit / executeCommit 出口才能接住替换。
            // 1.5.7 没有这些方法时 findMethod 返回 null，自动跳过，保持兼容。
            Method space = findMethod(keyboard, "commitForSpace");
            if (space != null) {
                XposedBridge.hookMethod(space, new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        armSpace();
                    }
                });
                HeLog.f("INIT", "空格 Hook(commitForSpace) 已安装");
            }
            Method spaceDouble = findMethod(keyboard, "commitForSpaceDoubleClick",
                    boolean.class, boolean.class);
            if (spaceDouble != null) {
                XposedBridge.hookMethod(spaceDouble, new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        armSpace();
                    }
                });
                HeLog.f("INIT", "空格 Hook(commitForSpaceDoubleClick) 已安装");
            }
            // [feat 探针] 回车 / 输入模式切换
            try {
                XposedBridge.hookAllMethods(keyboard, "commitForEnter", new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        if (cfgDebug) HeLog.f("ENTERKEY", "args=" + java.util.Arrays.toString(param.args));
                    }
                });
                XposedBridge.hookAllMethods(keyboard, "setInputMode", new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        if (cfgDebug) HeLog.f("SETMODE", "args=" + java.util.Arrays.toString(param.args));
                    }
                });
                HeLog.f("INIT", "回车/输入模式探针已安装");
            } catch (Throwable t) {
                HeLog.f("ERR", "回车探针失败: " + t);
            }
            HeLog.f("INIT", "空格 Hook 已安装");
        } catch (Throwable t) {
            HeLog.f("ERR", "空格 Hook 失败: " + t);
        }
    }

    /** 空格上屏前布防：仅在双拼编码态、有画面快照时armed，避免误伤普通空格。 */
    private static void armSpace() {
        lastArmAt = System.currentTimeMillis();
        if (cfgDebug) {
            Paint p = lastPaint;
            HeLog.f("ARM", "armSpace请求 asr=" + isAsrActive() + " mode=" + lastMode
                    + " 画面=" + (p == null ? "无" : p.code + "/" + p.shown.length + "格")
                    + " 布防前=" + spaceArmed);
        }
        if (!isSupportedInputMode(lastMode)) return;
        Paint paint = lastPaint;
        if (paint == null || paint.shown.length == 0) return;
        // 豆包静态字段 isAsrInput 用过语音后会滞留 true 数分钟（日志 21:12:45~21:13:22 asr=true），
        // 不能单凭它禁用空格替换。只有实际输入与快照编码不符（语音输入时实际输入是中文/空）才让位。
        if (isAsrActive()) {
            String cur = normalizeCode(lastComposing);
            String snap = normalizeCode(paint.code);
            if (cur.isEmpty() || !cur.equals(snap)) {
                if (cfgDebug) HeLog.f("SPACEDIAG", "asr=true 且输入与快照不符，跳过布防 实际输入=["
                        + lastComposing + "] 快照码=" + paint.code);
                return;
            }
        }
        if (cfgDebug) {
            long now = System.currentTimeMillis();
            HeLog.f("SPACEDIAG", "快照码=" + paint.code + " 快照龄=" + (snapshotAt > 0 ? now - snapshotAt : -1)
                    + "ms 实际输入=[" + lastComposing + "] 输入龄=" + (composingAt > 0 ? now - composingAt : -1)
                    + "ms 保护窗=" + cfgStaleGuardMs + "ms");
        }
        // 快打防串码：快照落后于真实输入时，空格交还豆包，不用过期首选上屏
        if (snapshotStale(paint, System.currentTimeMillis())) {
            if (cfgDebug) HeLog.f("SPACESTALE", "实际输入=" + lastComposing
                    + " 快照=" + paint.code + "，空格交还豆包");
            return;
        }
        spaceArmed = true;
        spaceAt = System.currentTimeMillis();
    }

    private static void initAsrFlag(Class<?> keyboard) {
        try {
            asrFlag = keyboard.getField("isAsrInput");
            HeLog.f("INIT", "语音态字段 isAsrInput 已定位");
        } catch (Throwable t) {
            asrFlag = null;
        }
    }

    private static boolean isAsrActive() {
        Field field = asrFlag;
        if (field == null) return false;
        try {
            return field.getBoolean(null);
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * 编码串规范化：去空格/单引号（豆包 1.5.10 起实际输入形如 "is f p"，快照编码是 "isfp"），
     * 转小写后用于比较。
     */
    private static String normalizeCode(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\'' || c == '\u2019' || c == ' ' || c == '\u00a0' || c == '\t') continue;
            sb.append(Character.toLowerCase(c));
        }
        return sb.toString();
    }


    // =====================================================================
    // DoCommit：Java 侧记账 + 空格替换
    // =====================================================================

    private static void hookDoCommit(Class<?> keyboard) {
        try {
            XC_MethodHook hook = new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    try {
                        onDoCommit(param);
                    } catch (Throwable t) {
                        HeLog.f("ERR", "上屏处理异常: " + t);
                    }
                }
            };
            Method full = findMethod(keyboard, "DoCommit",
                    String.class, int.class, String.class, String.class, String.class);
            if (full != null) {
                XposedBridge.hookMethod(full, hook);
                HeLog.f("INIT", "上屏 Hook 已安装（精确 5 参）");
            } else {
                XposedBridge.hookAllMethods(keyboard, "DoCommit", hook);
                HeLog.f("INIT", "上屏 Hook 已安装（全重载回退）");
            }

            // 1.5.8+：上屏改走 KeyboardJni.executeCommit（内部日志 [DoCommit]），
            // 不再经过 DoCommit 5 参 / InputConnectionWrapper.commitText。
            // args[0] 与旧 DoCommit 一样是提交文本，直接在此替换。
            XposedBridge.hookAllMethods(keyboard, "executeCommit", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    try {
                        onExecuteCommit(param);
                    } catch (Throwable t) {
                        HeLog.f("ERR", "executeCommit 处理异常: " + t);
                    }
                }
            });
            HeLog.f("INIT", "上屏 Hook(executeCommit) 已安装");
        } catch (Throwable t) {
            HeLog.f("ERR", "上屏 Hook 失败: " + t);
        }
    }

    /** 1.5.8+ 的 executeCommit 上屏出口：空格替换，参数与旧 DoCommit 对齐（args[0]=提交文本）。 */
    private static void onExecuteCommit(XC_MethodHook.MethodHookParam param) {
        Object[] args = param.args;
        if (args == null || args.length < 1 || !(args[0] instanceof CharSequence)) return;
        execCommitTemplate = args.clone();
        String origin = args[0].toString();
        // 与 onCommitText/onDoCommit 一致：任何上屏都要清掉点击挂起的分段判定，
        // 否则 executeCommit 上屏后 pendingPartialClick 残留，下一帧短编码会被
        // 误判成分段选词，导致后续候选注入中断（何方神圣消失、退化成很+uu分段）。
        final String _logBefore = args[0].toString();
        final String _logCode = lastPaint != null ? lastPaint.code : "";
        try {
            resetPartialSelection();
            long now = System.currentTimeMillis();
            // ① 点击对齐：1.5.10 的候选点击上屏走 executeCommit（此前只在 commitText/DoCommit 有对齐）。
            // 点到的显示词若与 native 实际提交词不同（注入格 id 重排后很常见，如 ⑩ vs 欧飞），
            // 在这里按显示词替换。
            String target = clickTarget;
            if (cfgClickFix && target != null && !target.isEmpty() && clickAt > 0) {
                if (now - clickAt > cfgClickTtlMs) {
                    clickTarget = "";
                    clickOrigin = "";
                } else {
                    String cur = args[0].toString();
                    // 长句分段选词最后一次提交时，origin 是整句累积文本（如 13 字），
                    // 不能把它换成最后点的那个候选；只有短词（正常单词/符号）才对齐。
                    if (!cur.equals(target) && !cur.endsWith(target) && cur.length() <= 6) {
                        args[0] = target;
                        try {
                            if (args.length > 3 && args[3] instanceof CharSequence) args[3] = target;
                        } catch (Throwable ignored) {
                        }
                        if (cfgDebug) HeLog.f("CLICKFIX", "executeCommit 点击对齐 " + cur + " -> " + target);
                    }
                    clickTarget = "";
                    clickOrigin = "";
                }
            }
            origin = args[0].toString();
            if (!cfgSpaceOverride) return;
            Paint paint = lastPaint;
            if (paint == null || paint.shown.length == 0) return;
            boolean armed = spaceArmed;
            boolean armFresh = armed && (now - spaceAt <= cfgSpaceTtlMs);
            if (armed) spaceArmed = false;
            String first = paint.first();
            if (first == null || first.isEmpty() || first.equals(origin)) return;
            if (snapshotStale(paint, now)) return;
            boolean fallback = false;
            boolean punctFix = false;
            if (!armFresh) {
                // 布防没触发（例如 commitForSpace 被别的路径绕过、isAsrInput 状态异常等）也要能纠正：
                // 这次提交的原文正好是豆包引擎首选，而候选栏第 1 格显示的是简单鹤的词，
                // 且距最近快照很近、输入串与快照编码一致 → 按“空格/首选上屏”处理。
                fallback = shouldFallbackSpaceCommit(paint, origin, now);
                if (!fallback) {
                    // 非空格的首选上屏：如点逗号等标点时，豆包会先 executeCommit(引擎首选)
                    // 再 executeCommit("，")。候选栏第 1 格已被本模块换成简单鹤首选，这里把
                    // “引擎首选”同步成画面显示的首选，避免显示「简单」却上屏「觉得」。
                    punctFix = shouldFirstCommitFix(paint, origin, now);
                }
            }
            if (!armFresh && !fallback && !punctFix) return;
            if (!shouldSpaceReplace(origin, paint.engineFirst, paint.code)) return;
            args[0] = first;
            if (cfgDebug) {
                if (punctFix) {
                    HeLog.f("FIRSTFIX", "编码=" + paint.code + " 首选对齐 " + origin + " -> " + first);
                } else {
                    HeLog.f("SPACEPUT", "编码=" + paint.code + (fallback ? " 空格(executeCommit兜底)" : " 空格(executeCommit)")
                            + " " + origin + " -> " + first);
                }
            }
        } finally {
            hideOverlay();
            if (cfgDebug) {
                Paint _p = lastPaint;
                HeLog.f("EXECCOMMIT", "原文=[" + _logBefore + "] 上屏=[" + args[0]
                        + "] 画面码=" + _logCode + " 当前码=" + (_p != null ? _p.code : "-")
                        + " 画面=" + (_p != null ? joinList(_p.shown, 8) : "-")
                        + " 引擎首=[" + (_p != null ? _p.engineFirst : "") + "]");
                // [feat 探针] 逗号选2 / 中英键选3：记录 executeCommit 参数与 Java 调用栈
                HeLog.f("EXECARGS", "len=" + args.length
                        + " a1=" + (args.length > 1 ? args[1] : "-")
                        + " a2=" + (args.length > 2 ? args[2] : "-")
                        + " a3=" + (args.length > 3 ? args[3] : "-")
                        + " a4=" + (args.length > 4 ? args[4] : "-")
                        + " a5=" + (args.length > 5 ? args[5] : "-")
                        + " a6=" + (args.length > 6 ? args[6] : "-"));
                StackTraceElement[] _st = Thread.currentThread().getStackTrace();
                StringBuilder _sb = new StringBuilder();
                for (int _i = 2; _i < _st.length && _i < 16; _i++) {
                    _sb.append(" <- ").append(_st[_i].getClassName()).append('#')
                            .append(_st[_i].getMethodName()).append(':').append(_st[_i].getLineNumber());
                }
                HeLog.f("STACK", _sb.toString());
            }
        }
    }

    /**
     * 空格兜底判定：必须刚按过空格（armSpace 被调过）；其余条件与通用首选上屏判定一致。
     */
    private static boolean shouldFallbackSpaceCommit(Paint paint, String origin, long now) {
        // 必须刚按过空格（armSpace 被调过）；回车提交原文（mua→mua）不走空格替换
        if (lastArmAt <= 0 || now - lastArmAt > 800L) return false;
        return shouldFirstCommitFix(paint, origin, now);
    }

    /**
     * 通用首选上屏判定：executeCommit 的原文正好等于快照里豆包引擎首选、但画面第 1 格
     * 显示的是别的词（简单鹤首选）时，允许把提交文本换成画面首选。
     * 只认最近 1500ms 内、输入串与快照编码一致、且没有点击候选的场景，避免乱替换。
     */
    private static boolean shouldFirstCommitFix(Paint paint, String origin, long now) {
        if (paint == null || paint.shown.length == 0) return false;
        if (paint.engineFirst == null || paint.engineFirst.isEmpty()) return false;
        String trimmed = origin.trim();
        if (!origin.equals(paint.engineFirst) && !trimmed.equals(paint.engineFirst)) return false;
        String first = paint.first();
        if (first == null || first.isEmpty() || first.equals(origin)) return false;
        if (now - snapshotAt > 1500L) return false;
        // 点候选触发的上屏（哪怕点的是豆包自带格、显示与引擎一致而没记录 clickTarget），
        // 绝不能按空格/首选替换，否则会把用户点的「抱抱」换成简单鹤「宝宝」。
        if (lastTapAt > 0 && now - lastTapAt <= 800L) return false;
        String target = clickTarget;
        if (cfgClickFix && target != null && !target.isEmpty() && now - clickAt <= cfgClickTtlMs) {
            return false;
        }
        String comp = normalizeCode(lastComposing);
        String snap = normalizeCode(paint.code);
        if (!comp.isEmpty() && !comp.equals(snap)) return false;
        // 回车键（键盘右下角）提交的是原始字母串，不能按“首选对齐”换成首选词（回车应只上屏字母）。
        if (now - lastKbTouchAt <= 600L && lastKbTouchW > 0 && lastKbTouchH > 0
                && lastKbTouchX > lastKbTouchW * 0.85f && lastKbTouchY > lastKbTouchH * 0.72f) {
            if (cfgDebug) HeLog.f("ENTERFIX", "编码=" + paint.code + " 回车提交字母 [" + origin + "] 不替换");
            return false;
        }
        return true;
    }

    private static void onDoCommit(XC_MethodHook.MethodHookParam param) {
        Object[] args = param.args;
        if (args == null || args.length < 5) return;
        if (!(args[0] instanceof CharSequence)) return;

        final String _logBefore = args[0].toString();
        final String _logCode = lastPaint != null ? lastPaint.code : "";
        try {
        resetPartialSelection();
        long now = System.currentTimeMillis();

        // ① 点击：把 Java 层的提交文本/原始文本一起对齐（commitText 那边还有一道）
        String target = clickTarget;
        if (cfgClickFix && target != null && !target.isEmpty()
                && now - clickAt <= cfgClickTtlMs) {
            String origin = args[0].toString();
            if (!origin.equals(target) && !origin.endsWith(target) && origin.length() <= 6) {
                args[0] = target;
                if (args[3] instanceof CharSequence) args[3] = target;
                if (cfgDebug) HeLog.f("COMMITFIX", "记账 " + origin + " -> " + target);
            }
        }

        // ② 空格：上屏简单鹤首选
        if (!cfgSpaceOverride) {
            spaceArmed = false;
            return;
        }
        if (!spaceArmed) return;
        spaceArmed = false;
        if (now - spaceAt > cfgSpaceTtlMs) return;

        Paint paint = lastPaint;
        if (paint == null || paint.shown.length == 0) return;
        if (snapshotStale(paint, now)) return;
        String first = paint.first();
        if (first == null || first.isEmpty()) return;

        String origin = args[0].toString();
        if (origin.isEmpty() || origin.equals(first)) return;
        if (!shouldSpaceReplace(origin, paint.engineFirst, paint.code)) return;

        args[0] = first;
        if (args[3] instanceof CharSequence && ((CharSequence) args[3]).length() > 0) {
            args[3] = first;
        }
        if (cfgDebug) HeLog.f("SPACEPUT", "编码=" + paint.code + " 空格 " + origin + " -> " + first);

        } finally {
            hideOverlay();
            if (cfgDebug) {
                Paint _p = lastPaint;
                HeLog.f("DOCOMMIT", "原文=[" + _logBefore + "] 上屏=[" + args[0]
                        + "] 画面码=" + _logCode + " 当前码=" + (_p != null ? _p.code : "-")
                        + " 画面=" + (_p != null ? joinList(_p.shown, 8) : "-")
                        + " 引擎首=[" + (_p != null ? _p.engineFirst : "") + "]");
            }
        }
    }

    /**
     * 候选快照是否落后于实际输入。
     * 豆包在快速打字时会先收到新编码、候选栏却仍显示上一个编码的结果；
     * 此时按空格若照旧"上屏简单鹤首选"，就会把上一码的词塞进去。
     * 判定：最近一次 {@code setComposingText} 的内容与快照编码不一致，且发生在保护窗口内。
     */
    private static boolean snapshotStale(Paint paint, long now) {
        if (cfgStaleGuardMs <= 0 || paint == null || paint.code == null) return false;
        String comp = lastComposing;
        if (comp == null || comp.isEmpty()) return false;
        long at = composingAt;
        if (at <= 0 || now - at > cfgStaleGuardMs) return false;
        String cur = normalizeCode(comp);
        if (cur.isEmpty() || !isTypingCode(cur)) return false;
        String snap = normalizeCode(paint.code);
        return !cur.equals(snap);
    }

    private static boolean shouldSpaceReplace(String origin, String engineFirst, String code) {
        String trimmed = origin.trim();
        if (trimmed.isEmpty()) return false;
        if (engineFirst != null && !engineFirst.isEmpty()) {
            if (origin.equals(engineFirst) || trimmed.equals(engineFirst)) return true;
            // 分段\/整句：提交原文是「前缀 + 豆包首选」（如 上屏+错的 → 上屏错的），
            // 不能把整段换成首选项（否则 上屏错的 -> 错得 丢前缀）。
            if (trimmed.endsWith(engineFirst)) return false;
        }
        if (code != null && !code.isEmpty() && trimmed.equalsIgnoreCase(code)) {
            return true;
        }
        return containsHan(origin);
    }

    // =====================================================================
    // 工具
    // =====================================================================

    private static boolean containsHan(String text) {
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if ((c >= 0x3400 && c <= 0x4DBF) || (c >= 0x4E00 && c <= 0x9FFF)) return true;
        }
        return false;
    }

    private static String firstLine(String path) {
        try {
            File file = new File(path);
            if (!file.isFile()) return null;
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                    new FileInputStream(file), StandardCharsets.UTF_8))) {
                String value = reader.readLine();
                return value == null ? null : value.trim();
            }
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static List<String> readAllLines(String path) {
        List<String> lines = new ArrayList<>();
        try {
            File file = new File(path);
            if (!file.isFile()) return lines;
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                    new FileInputStream(file), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    line = line.trim();
                    if (line.isEmpty() || line.startsWith("#")) continue;
                    lines.add(line);
                }
            }
        } catch (Throwable ignored) {
        }
        return lines;
    }
}
