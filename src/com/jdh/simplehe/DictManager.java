package com.jdh.simplehe;

import android.content.Context;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Locale;
import java.util.TreeMap;

/**
 * 自定义词库管理（设置页「自定义词库」卡片用）：
 * <ul>
 *   <li>基础词库：默认内置 assets/jdh_cp_native.bin；导入后为 jdh_dict_base.ini（原文件副本，
 *       支持手心挂接 ini「码=位次,词」与普通词表「码&lt;TAB&gt;候选1 候选2 …」）。</li>
 *   <li>自定义覆盖：jdh_custom.txt，每行「码=位次,词」；按位次插入基础词库的该码候选里。</li>
 *   <li>生成最终 jdh_cp_native.bin（native libjdhcp.so 读取的二进制格式）并写状态文件。</li>
 * </ul>
 * 所有文件在豆包应用私有 files 目录，不写豆包常用语库、不触发同步。
 */
public final class DictManager {
    public static final String FILE_BIN = "jdh_cp_native.bin";
    public static final String FILE_BASE = "jdh_dict_base.ini";
    public static final String FILE_BASE_NAME = "jdh_dict_base.name";
    public static final String FILE_CUSTOM = "jdh_custom.txt";
    public static final String FILE_STATE = "jdh_dict_state";
    public static final String FILE_MODE = "jdh_dict_mode"; // "single|v2"=四码单字次选让位；"full|v2"=词表原顺序（完整首选）
    /** 词库整理规则版本：解析/过滤逻辑变更时递增，触发旧 bin 重建。 */
    private static final String DICT_VER = "v4";

    private DictManager() {
    }

    static File file(Context ctx, String name) {
        return new File(ctx.getFilesDir(), name);
    }

    /** 是否有用户自定义来源（导入的基础词表或手动编辑的覆盖词条）。 */
    public static boolean hasUserDict(Context ctx) {
        try {
            return file(ctx, FILE_BASE).length() > 0 || file(ctx, FILE_CUSTOM).length() > 0;
        } catch (Throwable t) {
            return false;
        }
    }

    private static volatile String cachedMode;
    private static volatile long cachedModeMtime = -1;

    /**
     * 当前词库是否「单字次选」模式：四码首选是汉字单字时让位到第 2 位（豆包首选第 1）。
     * 仅手心挂接（含 ① 占位符的 code=rank,word ini）导入时自动开启；其它词表（小鹤音形 txt /
     * 码TAB候选 / 普通 ini）为完整首选原样模式，不触发让位。
     */
    public static boolean isSingleSecond(android.content.Context ctx) {
        try {
            if (ctx == null) return false;
            File f = file(ctx, FILE_MODE);
            long mt = f.exists() ? f.lastModified() : 0L;
            if (mt != cachedModeMtime) {
                cachedModeMtime = mt;
                if (mt == 0L) {
                    cachedMode = null;
                } else {
                    byte[] b = readAll(f);
                    cachedMode = b == null ? null : new String(b, StandardCharsets.UTF_8).trim();
                }
            }
            String m = cachedMode;
            if (m == null) return false;
            int bar = m.indexOf('|');
            if (bar >= 0) m = m.substring(0, bar);
            return "single".equals(m);
        } catch (Throwable t) {
            return false;
        }
    }

    /** 生成的 bin 是否由旧整理规则版本产生（需要重建）。 */
    public static boolean needDictUpgrade(android.content.Context ctx) {
        try {
            if (ctx == null) return false;
            File f = file(ctx, FILE_MODE);
            if (!f.exists() || f.length() == 0) return true;
            byte[] b = readAll(f);
            if (b == null) return true;
            String m = new String(b, StandardCharsets.UTF_8).trim();
            return !m.endsWith("|" + DICT_VER);
        } catch (Throwable t) {
            return true;
        }
    }

    /** 读取生成词库 bin 里某码的完整候选（补全引擎快照被截断的常用语候选）；无则 null。 */
    public static String[] lookupBin(android.content.Context ctx, String rawCode) {
        try {
            if (ctx == null) return null;
            String code = normCode(rawCode);
            if (code.isEmpty() || code.length() > 32) return null;
            File f = file(ctx, FILE_BIN);
            long mt = f.exists() ? f.lastModified() : 0L;
            if (mt == 0L || f.length() < 32) return null;
            if (mt == binCacheMtime && code.equals(binCacheCode)) return binCacheWords;
            String[] res = lookupBinFile(f, code);
            binCacheMtime = mt;
            binCacheCode = code;
            binCacheWords = res;
            return res;
        } catch (Throwable t) {
            return null;
        }
    }

    private static volatile String binCacheCode = "";
    private static volatile long binCacheMtime = -1;
    private static volatile String[] binCacheWords;

    private static String[] lookupBinFile(File f, String code) {
        try {
            byte[] cb = code.getBytes(StandardCharsets.UTF_8);
            java.io.RandomAccessFile raf = new java.io.RandomAccessFile(f, "r");
            try {
                byte[] magic = new byte[8];
                raf.readFully(magic);
                if (magic[0] != 'J' || magic[1] != 'D' || magic[2] != 'H' || magic[3] != 'C'
                        || magic[4] != 'P' || magic[5] != 'B' || magic[6] != '0' || magic[7] != '1') return null;
                int count = readU32(raf);
                if (count <= 0) return null;
                long flen = raf.length();
                int lo = 0, hi = count - 1;
                while (lo <= hi) {
                    int mid = (lo + hi) >>> 1;
                    raf.seek(12L + (long) mid * 4L);
                    int off = readU32(raf);
                    if (off < 0 || off + 4L > flen) return null;
                    raf.seek(off);
                    int clen = readU16(raf);
                    int nw = readU16(raf);
                    if (clen <= 0 || clen > 200 || nw > 1000 || off + 4L + clen > flen) return null;
                    byte[] eb = new byte[clen];
                    raf.readFully(eb);
                    int cmp = cmpBytes(cb, eb);
                    if (cmp == 0) {
                        ArrayList<String> ws = new ArrayList<>(nw);
                        for (int k = 0; k < nw; k++) {
                            int wl = readU16(raf);
                            if (wl < 0 || wl > 4096) return null;
                            byte[] wb = new byte[wl];
                            raf.readFully(wb);
                            ws.add(new String(wb, StandardCharsets.UTF_8));
                        }
                        return ws.toArray(new String[0]);
                    }
                    if (cmp > 0) lo = mid + 1;
                    else hi = mid - 1;
                }
            } finally {
                try { raf.close(); } catch (Throwable ignored) { }
            }
        } catch (Throwable t) {
            return null;
        }
        return null;
    }

    private static int readU16(java.io.RandomAccessFile raf) throws java.io.IOException {
        int a = raf.read();
        int b = raf.read();
        if (a < 0 || b < 0) throw new java.io.IOException("eof");
        return a | (b << 8);
    }

    private static int readU32(java.io.RandomAccessFile raf) throws java.io.IOException {
        int a = raf.read();
        int b = raf.read();
        int c = raf.read();
        int d = raf.read();
        if (a < 0 || b < 0 || c < 0 || d < 0) throw new java.io.IOException("eof");
        return a | (b << 8) | (c << 16) | (d << 24);
    }

    private static int cmpBytes(byte[] a, byte[] b) {
        int n = Math.min(a.length, b.length);
        for (int i = 0; i < n; i++) {
            int x = a[i] & 0xFF, y = b[i] & 0xFF;
            if (x != y) return x < y ? -1 : 1;
        }
        if (a.length != b.length) return a.length < b.length ? -1 : 1;
        return 0;
    }

    /** 源文件（base/custom）最新修改时间，用来判断生成的 bin 是否过期。 */
    public static long newestSourceMtime(Context ctx) {
        long m = 0;
        try {
            File b = file(ctx, FILE_BASE);
            if (b.exists()) m = Math.max(m, b.lastModified());
            File c = file(ctx, FILE_CUSTOM);
            if (c.exists()) m = Math.max(m, c.lastModified());
        } catch (Throwable ignored) {
        }
        return m;
    }

    public static String loadCustom(Context ctx) {
        try {
            byte[] b = readAll(file(ctx, FILE_CUSTOM));
            return b == null ? "" : decodeText(b);
        } catch (Throwable t) {
            return "";
        }
    }

    public static String statusText(Context ctx) {
        try {
            byte[] b = readAll(file(ctx, FILE_STATE));
            if (b != null) {
                String s = new String(b, StandardCharsets.UTF_8).trim();
                String[] p = s.split("\\|", -1);
                if (p.length >= 4) {
                    String label = p[0];
                    if ("无词库".equals(label)) {
                        return "默认无词库" + ("0".equals(p[3]) ? "" : "｜自定义 " + p[3] + " 条");
                    }
                    return "已导入 " + label + "｜自定义 " + p[3] + " 条";
                }
            }
        } catch (Throwable ignored) {
        }
        return "默认无词库";
    }

    public static String baseName(Context ctx) {
        try {
            byte[] b = readAll(file(ctx, FILE_BASE_NAME));
            if (b == null) return "";
            return new String(b, StandardCharsets.UTF_8).trim();
        } catch (Throwable t) {
            return "";
        }
    }

    /** 供「手动编辑」对话框保存前校验：合法返回 null，否则返回错误描述（含行号）。 */
    public static String validateCustom(String text) {
        if (text == null) return null;
        String[] lines = text.split("\\r?\\n", -1);
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i].trim();
            if (line.isEmpty() || line.startsWith("#") || line.startsWith("//")) continue;
            Row r = parseIniLine(line, 0);
            if (r == null) r = parseSogouLine(line, 0);
            if (r == null) r = parseSpaceRimeLine(line, 0);
            if (r == null) {
                return "第 " + (i + 1) + " 行格式不对（应如：vgrf=1,中国人能飞 或 中国人能飞 vgrf）";
            }
        }
        return null;
    }

    /** 保存手动编辑的覆盖词条并重建最终词库。返回结果概述。 */
    public static String saveCustom(Context ctx, String text) throws Exception {
        writeAll(file(ctx, FILE_CUSTOM), (text == null ? "" : text).getBytes(StandardCharsets.UTF_8));
        return rebuild(ctx);
    }

    /** 导入完整词表作为基础词库（手心挂接 ini / 码TAB候选 文本），并重建最终词库。 */
    public static String importBase(Context ctx, byte[] data, String displayName) throws Exception {
        if (data == null || data.length == 0) throw new IOException("文件是空的");
        ArrayList<Row> rows = new ArrayList<>();
        parseTextBytes(data, rows);
        if (rows.isEmpty()) {
            throw new IOException("没识别到词条（支持 手心挂接: 码=位次,词；或 码<TAB>候选1 候选2）");
        }
        if (displayName == null || displayName.trim().isEmpty()) displayName = "导入词表";
        writeAll(file(ctx, FILE_BASE), data);
        writeAll(file(ctx, FILE_BASE_NAME), displayName.getBytes(StandardCharsets.UTF_8));
        return rebuild(ctx);
    }

    /** 清空词库：删掉导入/自定义/状态文件，写一个空 bin（默认无词库，不注入候选）。 */
    public static void clearUserDict(Context ctx) throws Exception {
        for (String n : new String[]{FILE_BASE, FILE_BASE_NAME, FILE_CUSTOM, FILE_STATE, FILE_MODE}) {
            File f = file(ctx, n);
            if (f.exists()) f.delete();
        }
        cachedModeMtime = -1;
        cachedMode = null;
        writeEmptyBin(file(ctx, FILE_BIN));
    }

    /** 写一个合法的空 bin（magic + count=0，32 字节），native 可加载但查不到任何候选。 */
    public static void writeEmptyBin(File out) throws Exception {
        byte[] d = new byte[32];
        d[0] = 'J'; d[1] = 'D'; d[2] = 'H'; d[3] = 'C';
        d[4] = 'P'; d[5] = 'B'; d[6] = '0'; d[7] = '1';
        // d[8..11] count = 0
        writeAll(out, d);
    }

    /**
     * 重建最终 jdh_cp_native.bin：读取基础词库（导入文件或内置 bin）+ 应用自定义覆盖 +
     * 按 UTF-8 字节序排序写出 bin + 写状态。返回结果概述字符串。
     */
    public static String rebuild(Context ctx) throws Exception {
        File bf = file(ctx, FILE_BASE);
        TreeMap<String, ArrayList<String>> map;
        String baseLabel;
        boolean singleMode = false;
        if (bf.exists() && bf.length() > 0) {
            baseLabel = baseName(ctx);
            if (baseLabel.isEmpty()) baseLabel = "导入词表";
            byte[] baseBytes = readAll(bf);
            String baseText = decodeText(baseBytes);
            // 短语挂接格式（百度「码=位次,词」、手心「码=位次,词」、搜狗「码,位次=词」）
            // → 单字次选整理（四码有单字只留单字与符号、去 ① 占位符）；
            // 其它词表（Rime yaml / 小鹤音形 词TAB码 / 码TAB候选）→ 原样保留（完整首选）。
            singleMode = isPhraseText(baseText);
            ArrayList<Row> rows = new ArrayList<>();
            parseTextBytes(baseBytes, rows);
            if (rows.isEmpty()) throw new IOException("导入词表里没解析到词条");
            map = buildMapFromRows(rows);
            if (singleMode) {
                normalizeSingleRules(map);
            }
        } else {
            baseLabel = "无词库";
            map = new TreeMap<>();
        }
        writeAll(file(ctx, FILE_MODE), ((singleMode ? "single" : "full") + "|" + DICT_VER)
                .getBytes(StandardCharsets.UTF_8));
        cachedModeMtime = -1;
        int baseCodes = map.size();
        int totalWords = 0;
        for (ArrayList<String> l : map.values()) totalWords += l.size();

        int aux5Added = mergeAux5(map);
        int customApplied = 0;
        File cf = file(ctx, FILE_CUSTOM);
        if (cf.exists() && cf.length() > 0) {
            ArrayList<Row> crow = new ArrayList<>();
            parseTextBytes(readAll(cf), crow);
            customApplied = applyRows(map, crow);
        }
        int totalAfter = 0;
        for (ArrayList<String> l : map.values()) totalAfter += l.size();

        if (map.isEmpty()) {
            writeEmptyBin(file(ctx, FILE_BIN));
        } else {
            writeBin(map, file(ctx, FILE_BIN));
        }
        String state = baseLabel + "|" + fmt(baseCodes) + "|" + fmt(totalAfter) + "|" + customApplied;
        writeAll(file(ctx, FILE_STATE), state.getBytes(StandardCharsets.UTF_8));
        return (singleMode ? "已按单字次选整理" : "按词表原顺序") + "｜码 " + fmt(map.size()) + " / 候选 "
                + fmt(totalAfter) + (customApplied > 0 ? "（含自定义 " + customApplied + " 条）" : "");
    }

    /** 词辅表：4码双字词 + 第二字形码（1~2字母），作为额外 5/6 码 key 并入词库，交给 native 常用语接口返回。 */
    private static final String AUX5_ASSET = "assets/jdh_aux5.tsv";

    private static int mergeAux5(TreeMap<String, ArrayList<String>> map) {
        int added = 0;
        InputStream in = null;
        try {
            in = HeEntry.openAsset(AUX5_ASSET);
            if (in == null) return 0;
            BufferedReader r = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8), 16384);
            String line;
            while ((line = r.readLine()) != null) {
                int tab = line.indexOf('\t');
                if (tab <= 1 || tab + 1 >= line.length()) continue;
                String key = line.substring(0, tab).trim();
                if (key.isEmpty() || key.length() > 8) continue;
                String rest = line.substring(tab + 1);
                ArrayList<String> l = map.get(key);
                if (l == null) {
                    l = new ArrayList<>();
                    map.put(key, l);
                }
                int p = 0, n = rest.length();
                while (p < n) {
                    int sp = rest.indexOf(' ', p);
                    if (sp < 0) sp = n;
                    if (sp > p) {
                        String w = rest.substring(p, sp);
                        if (!l.contains(w)) { l.add(w); added++; }
                    }
                    p = sp + 1;
                }
            }
        } catch (Throwable t) {
            // 词辅表缺失或读失败：不影响正常词库
        } finally {
            try { if (in != null) in.close(); } catch (Throwable ignored) {}
        }
        return added;
    }

    // ================= 解析 =================

    private static final class Row {
        final String code;
        final int rank;
        final int seq;
        final String word;

        Row(String code, int rank, int seq, String word) {
            this.code = code;
            this.rank = rank;
            this.seq = seq;
            this.word = word;
        }
    }

    private static Row parseIniLine(String line, int seq) {
        int eq = line.indexOf('=');
        if (eq <= 0) return null;
        String code = normCode(line.substring(0, eq).trim());
        if (code.isEmpty() || code.length() > 32) return null;
        String rest = line.substring(eq + 1).trim();
        int cm = rest.indexOf(',');
        if (cm <= 0) return null;
        int rank;
        try {
            rank = Integer.parseInt(rest.substring(0, cm).trim());
        } catch (Throwable t) {
            return null;
        }
        if (rank < 1) rank = 1;
        String word = rest.substring(cm + 1).trim();
        if (word.isEmpty() || isPlaceholderWord(word)) return null;
        return new Row(code, rank, seq, word);
    }

    /** 搜狗自定义短语格式：`缩写,位置=短语`（如 aiz,1=艾；position 可为 0）。 */
    private static Row parseSogouLine(String line, int seq) {
        int eq = line.indexOf('=');
        if (eq <= 0) return null;
        String left = line.substring(0, eq).trim();
        int cm = left.lastIndexOf(',');
        if (cm <= 0) return null;
        String code = normCode(left.substring(0, cm).trim());
        if (code.isEmpty() || code.length() > 32) return null;
        int rank;
        try {
            rank = Integer.parseInt(left.substring(cm + 1).trim());
        } catch (Throwable t) {
            return null;
        }
        if (rank < 1) rank = 1;
        String word = line.substring(eq + 1).trim();
        if (word.isEmpty() || isPlaceholderWord(word)) return null;
        return new Row(code, rank, seq, word);
    }

    /** Rime 风格「词 编码」单行（用空格代替 TAB，方便手动编辑）。 */
    private static Row parseSpaceRimeLine(String line, int seq) {
        if (line == null) return null;
        if (line.indexOf('=') >= 0 || line.indexOf(',') >= 0 || line.indexOf('\t') >= 0) return null;
        int sp = line.lastIndexOf(' ');
        if (sp <= 0) return null;
        String rawCode = line.substring(sp + 1).trim();
        String word = line.substring(0, sp).trim();
        if (word.isEmpty() || rawCode.isEmpty() || !looksLikeCode(rawCode) || !containsHan(word)) return null;
        String code = normCode(rawCode);
        if (code.isEmpty() || code.length() > 32 || isPlaceholderWord(word)) return null;
        return new Row(code, 1, seq, word);
    }

    /**
     * 宇浩靈明等原始码表格式：`编码 词`（空格分隔，词在右；如 `rjmy 𭚟` / `b 部分`）。
     * 仅在不是 `词 码`（Rime 空格写法，词含汉字）时生效，避免抢占 Rime 行。
     */
    private static Row parseSpaceCodeWordLine(String line, int seq) {
        if (line == null || line.indexOf('\t') >= 0 || line.indexOf('=') >= 0 || line.indexOf(',') >= 0) return null;
        int sp = line.indexOf(' ');
        if (sp <= 0) return null;
        String codeText = line.substring(0, sp).trim();
        if (!looksLikeCode(codeText)) return null;
        String word = line.substring(sp + 1).trim();
        if (word.isEmpty() || isPlaceholderWord(word)) return null;
        String code = normCode(codeText);
        if (code.isEmpty() || code.length() > 32) return null;
        return new Row(code, 1, seq, word);
    }

    private static void parseTabLine(String line, int seq, ArrayList<Row> out) {
        String[] parts = line.split("\t");
        if (parts.length < 2) return;
        String code = normCode(parts[0].trim());
        if (code.isEmpty() || code.length() > 32) return;
        String rest = parts[1].trim();
        String[] ws = rest.split(" ");
        int rank = 1;
        for (String w : ws) {
            w = w.trim();
            if (w.isEmpty() || isPlaceholderWord(w)) continue;
            out.add(new Row(code, rank++, seq, w));
        }
    }

    /**
     * 是否是「短语挂接」文本（百度/手心/搜狗自定义短语格式）：
     * 首条有效行不含 TAB，且同时出现 '=' 和 ','。
     * 例：手心/百度 `vgrf=1,中国人能飞`（百度位次可从 0 起）、搜狗 `vgrf,1=中国人能飞`。
     */
    private static boolean isPhraseText(String txt) {
        if (txt == null) return false;
        String[] lines = txt.split("\n", -1);
        for (String line : lines) {
            String t = line.trim();
            if (t.isEmpty() || t.startsWith("#") || t.startsWith("//")) continue;
            if (t.indexOf('\t') >= 0) return false;
            return t.indexOf('=') > 0 && t.indexOf(',') > 0;
        }
        return false;
    }

    /** 编码规范化：转小写，去掉空格/单引号（与 native lookup 去引号/空格再查一致）。 */
    private static String normCode(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c >= 'A' && c <= 'Z') c = (char) (c + 32);
            if (c == ' ' || c == '\t' || c == '\'' || c == '\u2019' || c == '\u00a0') continue;
            sb.append(c);
        }
        return sb.toString();
    }

    /** 像编码：小写字母/单引号/空格（兼容 Rime 全拼码），长度 1..24，至少一个字母。 */
    private static boolean looksLikeCode(String s) {
        if (s == null) return false;
        s = s.trim();
        if (s.isEmpty() || s.length() > 24) return false;
        boolean anyLetter = false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if ((c >= 'a' && c <= 'z')) { anyLetter = true; continue; }
            if (c == '\'' || c == ' ') continue;
            return false;
        }
        return anyLetter;
    }

    private static boolean containsHan(String s) {
        if (s == null) return false;
        for (int i = 0; i < s.length(); ) {
            int cp = s.codePointAt(i);
            if (isHanCp(cp)) return true;
            i += Character.charCount(cp);
        }
        return false;
    }

    private static boolean isPlaceholderWord(String w) {
        if (w == null) return false;
        if (w.startsWith("$")) return true;
        return w.startsWith("{{") && w.endsWith("}}");
    }

    /**
     * 解析文本词表（自动识别三种格式）：
     * 1) 手心挂接 ini：code=rank,word；
     * 2) 小鹤音形 txt：词&lt;TAB&gt;码（每行一个词，文件行序即该码优先顺序）；
     * 3) 通用词表：码&lt;TAB&gt;候选1 候选2 …
     */
    private static void parseTextBytes(byte[] data, ArrayList<Row> out) {
        if (data == null || data.length == 0) return;
        String txt = decodeText(data);
        String[] lines = txt.split("\n", -1);
        boolean wordFirst = false;
        boolean decided = false;
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            if (line.endsWith("\r")) line = line.substring(0, line.length() - 1);
            String t = line.trim();
            if (t.isEmpty() || t.startsWith("#") || t.startsWith("//")) continue;
            int tab = t.indexOf('\t');
            if (tab >= 0) {
                String[] parts = t.split("\t");
                String left = parts[0].trim();
                String right = parts.length > 1 ? parts[1].trim() : "";
                if (!decided) {
                    decided = true;
                    // 小鹤音形 / Rime yaml（词<TAB>码[<TAB>权重]）：左边是词、右边是编码
                    // 通用词表（码<TAB>候选1 候选2）：左边是编码
                    if (containsHan(left) && !containsHan(right)) {
                        wordFirst = true;
                    } else if (looksLikeCode(left)) {
                        wordFirst = false;
                    } else {
                        wordFirst = looksLikeCode(right);
                    }
                }
                if (wordFirst) {
                    String code = normCode(right);
                    if (code.isEmpty() || code.length() > 32) continue;
                    if (left.isEmpty() || isPlaceholderWord(left)) continue;
                    out.add(new Row(code, 1, i, left));
                } else {
                    parseTabLine(t, i, out);
                }
            } else {
                Row r = parseIniLine(t, i);
                if (r == null) r = parseSogouLine(t, i);
                if (r == null) r = parseSpaceRimeLine(t, i);
                if (r == null) r = parseSpaceCodeWordLine(t, i);
                if (r != null) out.add(r);
            }
        }
    }

    private static String decodeText(byte[] d) {
        int off = 0;
        Charset cs = StandardCharsets.UTF_8;
        if (d.length >= 2 && (d[0] & 0xFF) == 0xFF && (d[1] & 0xFF) == 0xFE) {
            cs = StandardCharsets.UTF_16LE;
            off = 2;
        } else if (d.length >= 2 && (d[0] & 0xFF) == 0xFE && (d[1] & 0xFF) == 0xFF) {
            cs = StandardCharsets.UTF_16BE;
            off = 2;
        } else if (d.length >= 3 && (d[0] & 0xFF) == 0xEF && (d[1] & 0xFF) == 0xBB && (d[2] & 0xFF) == 0xBF) {
            off = 3;
        }
        return new String(d, off, d.length - off, cs);
    }

    private static TreeMap<String, ArrayList<String>> buildMapFromRows(ArrayList<Row> rows) {
        Collections.sort(rows, new Comparator<Row>() {
            @Override
            public int compare(Row a, Row b) {
                int c = a.code.compareTo(b.code);
                if (c != 0) return c;
                if (a.rank != b.rank) return a.rank < b.rank ? -1 : 1;
                if (a.seq != b.seq) return a.seq < b.seq ? -1 : 1;
                return 0;
            }
        });
        TreeMap<String, ArrayList<String>> map = new TreeMap<>();
        for (Row r : rows) {
            ArrayList<String> l = map.get(r.code);
            if (l == null) {
                l = new ArrayList<>();
                map.put(r.code, l);
            }
            // 同码同词只保留第一次出现（小鹤音形 txt 里有重复行「实施 实施」等）
            if (!l.contains(r.word)) l.add(r.word);
        }
        return map;
    }

    /** 把手动编辑的覆盖行按位次插入 map 对应码的词列表里（词先去掉同词，再按位次插入）。 */
    private static int applyRows(TreeMap<String, ArrayList<String>> map, ArrayList<Row> rows) {
        Collections.sort(rows, new Comparator<Row>() {
            @Override
            public int compare(Row a, Row b) {
                int c = a.code.compareTo(b.code);
                if (c != 0) return c;
                if (a.rank != b.rank) return a.rank < b.rank ? -1 : 1;
                if (a.seq != b.seq) return a.seq < b.seq ? -1 : 1;
                return 0;
            }
        });
        int applied = 0;
        int i = 0;
        while (i < rows.size()) {
            String code = rows.get(i).code;
            int j = i;
            while (j < rows.size() && rows.get(j).code.equals(code)) j++;
            ArrayList<String> l = map.get(code);
            if (l == null) {
                l = new ArrayList<>();
                map.put(code, l);
            }
            for (int k = i; k < j; k++) {
                Row r = rows.get(k);
                l.remove(r.word);
                int idx = Math.min(Math.max(r.rank - 1, 0), l.size());
                l.add(idx, r.word);
                applied++;
            }
            i = j;
        }
        return applied;
    }

    // ================= 二进制 bin 读写 =================

    // ================= 单字次选版整理（手心挂接词表适配） =================

    private static boolean isHanCp(int cp) {
        return (cp >= 0x4E00 && cp <= 0x9FFF)      // 基本区
                || (cp >= 0x3400 && cp <= 0x4DBF) // 扩展 A
                || (cp >= 0xF900 && cp <= 0xFAFF) // 兼容汉字
                || (cp >= 0x20000 && cp <= 0x323AF); // 扩展 B–H
    }

    /** 单个汉字（含扩展 B 以上按 code point 计）。 */
    private static boolean isSingleHan(String w) {
        if (w == null || w.isEmpty()) return false;
        if (w.codePointCount(0, w.length()) != 1) return false;
        return isHanCp(w.codePointAt(0));
    }

    /** 纯汉字串（词或单字）。 */
    private static boolean isPureHan(String w) {
        if (w == null || w.isEmpty()) return false;
        for (int i = 0; i < w.length(); ) {
            int cp = w.codePointAt(i);
            if (!isHanCp(cp)) return false;
            i += Character.charCount(cp);
        }
        return true;
    }

    private static boolean hasWord(ArrayList<String> ws, String target) {
        for (String w : ws) if (target.equals(w)) return true;
        return false;
    }

    /**
     * 把手心挂接词表整理为「单字次选版」规则：
     * <ul>
     *   <li>四码且该码有单字：只保留单字（含扩展区）与单字符符号，去掉多字词；</li>
     *   <li>四码且该码无单字：保留原样词；</li>
     *   <li>一~三简：原样保留；</li>
     *   <li>去掉手心挂接的 ① 占位符（四码符号串如 ofyu ①..⑩、三简符号 oyy ① 等保留）。</li>
     * </ul>
     */
    private static void normalizeSingleRules(TreeMap<String, ArrayList<String>> map) {
        java.util.Iterator<java.util.Map.Entry<String, ArrayList<String>>> it = map.entrySet().iterator();
        while (it.hasNext()) {
            java.util.Map.Entry<String, ArrayList<String>> e = it.next();
            String code = e.getKey();
            ArrayList<String> ws = e.getValue();
            boolean hasSingle = false;
            boolean hasPure = false;
            for (String w : ws) {
                if (isSingleHan(w)) hasSingle = true;
                if (isPureHan(w)) hasPure = true;
            }
            boolean four = code.length() == 4;
            ArrayList<String> out = new ArrayList<>(ws.size());
            for (String w : ws) {
                if ("①".equals(w)) {
                    if (four) {
                        // 四码：手心用它占位；只有真正 ①..⑩ 符号组（含②）才保留
                        if (hasWord(ws, "②")) out.add(w);
                    } else if (!hasPure) {
                        // 一~三简：有汉字候选时 ① 是占位符，去掉；纯符号码（oyy）保留
                        out.add(w);
                    }
                    continue;
                }
                if (four && hasSingle) {
                    // 四码有单字：词不挂，只留单字与单字符符号
                    if (w.codePointCount(0, w.length()) == 1) out.add(w);
                    continue;
                }
                out.add(w);
            }
            if (out.isEmpty()) {
                it.remove();
                continue;
            }
            ArrayList<String> dedup = new ArrayList<>(out.size());
            for (String w : out) {
                if (!dedup.contains(w)) dedup.add(w);
            }
            e.setValue(dedup);
        }
    }

    private static TreeMap<String, ArrayList<String>> parseBin(byte[] d) throws IOException {
        if (d == null || d.length < 12) throw new IOException("内置词库 bin 不存在或过短");
        if (d[0] != 'J' || d[1] != 'D' || d[2] != 'H' || d[3] != 'C' || d[4] != 'P'
                || d[5] != 'B' || d[6] != '0' || d[7] != '1') {
            throw new IOException("内置词库 bin 魔数不对");
        }
        int count = u32(d, 8);
        TreeMap<String, ArrayList<String>> map = new TreeMap<>();
        for (int i = 0; i < count; i++) {
            int off = u32(d, 12 + i * 4);
            if (off < 0 || off + 4 > d.length) throw new IOException("内置词库 bin 偏移越界");
            int clen = u16(d, off);
            int nw = u16(d, off + 2);
            int p = off + 4;
            if (p + clen > d.length) throw new IOException("内置词库 bin 码越界");
            String code = new String(d, p, clen, StandardCharsets.UTF_8);
            p += clen;
            ArrayList<String> ws = new ArrayList<>(nw);
            for (int k = 0; k < nw; k++) {
                if (p + 2 > d.length) throw new IOException("内置词库 bin 词长越界");
                int wl = u16(d, p);
                p += 2;
                if (p + wl > d.length) throw new IOException("内置词库 bin 词越界");
                ws.add(new String(d, p, wl, StandardCharsets.UTF_8));
                p += wl;
            }
            map.put(code, ws);
        }
        return map;
    }

    private static void writeBin(TreeMap<String, ArrayList<String>> map, File out) throws Exception {
        int count = map.size();
        ByteArrayOutputStream blob = new ByteArrayOutputStream(4 * 1024 * 1024);
        int[] offsets = new int[count];
        int idx = 0;
        for (java.util.Map.Entry<String, ArrayList<String>> e : map.entrySet()) {
            offsets[idx++] = blob.size();
            byte[] cb = e.getKey().getBytes(StandardCharsets.UTF_8);
            ArrayList<String> ws = e.getValue();
            int nw = ws.size();
            blob.write(cb.length & 0xFF);
            blob.write((cb.length >> 8) & 0xFF);
            blob.write(nw & 0xFF);
            blob.write((nw >> 8) & 0xFF);
            blob.write(cb);
            for (String w : ws) {
                byte[] wb = w.getBytes(StandardCharsets.UTF_8);
                blob.write(wb.length & 0xFF);
                blob.write((wb.length >> 8) & 0xFF);
                blob.write(wb);
            }
        }
        int dataOff = 12 + 4 * count;
        File tmp = new File(out.getParentFile(), out.getName() + ".tmp");
        FileOutputStream fo = new FileOutputStream(tmp);
        try {
            fo.write(new byte[]{'J', 'D', 'H', 'C', 'P', 'B', '0', '1'});
            writeU32(fo, count);
            for (int i = 0; i < count; i++) writeU32(fo, offsets[i] + dataOff);
            blob.writeTo(fo);
            fo.flush();
            try { fo.getFD().sync(); } catch (Throwable ignored) { }
        } finally {
            fo.close();
        }
        if (out.exists()) out.delete();
        if (!tmp.renameTo(out)) {
            copyFile(tmp, out);
            tmp.delete();
        }
    }

    private static int u16(byte[] d, int p) {
        return (d[p] & 0xFF) | ((d[p + 1] & 0xFF) << 8);
    }

    private static int u32(byte[] d, int p) {
        return (d[p] & 0xFF) | ((d[p + 1] & 0xFF) << 8) | ((d[p + 2] & 0xFF) << 16) | ((d[p + 3] & 0xFF) << 24);
    }

    private static void writeU32(FileOutputStream fo, int v) throws IOException {
        fo.write(v & 0xFF);
        fo.write((v >> 8) & 0xFF);
        fo.write((v >> 16) & 0xFF);
        fo.write((v >> 24) & 0xFF);
    }

    // ================= 文件工具 =================

    private static byte[] readAll(InputStream in) throws IOException {
        if (in == null) return null;
        try {
            ByteArrayOutputStream bo = new ByteArrayOutputStream(64 * 1024);
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
            return bo.toByteArray();
        } finally {
            try { in.close(); } catch (Throwable ignored) { }
        }
    }

    private static byte[] readAll(File f) throws IOException {
        if (!f.exists() || f.length() == 0) return null;
        FileInputStream fi = new FileInputStream(f);
        try {
            return readAll(fi);
        } finally {
            try { fi.close(); } catch (Throwable ignored) { }
        }
    }

    private static void writeAll(File f, byte[] data) throws IOException {
        if (f.getParentFile() != null && !f.getParentFile().exists()) f.getParentFile().mkdirs();
        File tmp = new File(f.getParentFile(), f.getName() + ".tmp");
        FileOutputStream fo = new FileOutputStream(tmp);
        try {
            fo.write(data);
            fo.flush();
            try { fo.getFD().sync(); } catch (Throwable ignored) { }
        } finally {
            fo.close();
        }
        if (f.exists()) f.delete();
        if (!tmp.renameTo(f)) {
            copyFile(tmp, f);
            tmp.delete();
        }
    }

    private static void copyFile(File src, File dst) throws IOException {
        FileInputStream fi = new FileInputStream(src);
        FileOutputStream fo = new FileOutputStream(dst);
        try {
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = fi.read(buf)) > 0) fo.write(buf, 0, n);
            fo.flush();
        } finally {
            try { fi.close(); } catch (Throwable ignored) { }
            try { fo.close(); } catch (Throwable ignored) { }
        }
    }

    private static String fmt(int n) {
        return String.format(Locale.US, "%,d", n);
    }
}
