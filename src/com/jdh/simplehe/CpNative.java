package com.jdh.simplehe;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;

/** 常用语只读虚拟注入：加载本地库（libshell CommonPhraseDict 查找 hook）。 */
public final class CpNative {
    private static volatile boolean loaded = false;
    private static volatile boolean inited = false;
    private static volatile boolean reported = false;
    private static volatile long loadedBinMtime = -1;
    private static volatile boolean rebuilding = false;

    public static native int initNative();

    public static native int reloadNative();

    public static void ensure(android.content.Context ctx) {
        if (ctx == null) return;
        // 已初始化：若词库文件被「导入/编辑码表/恢复内置」重建过（可能在 :Setting 进程里），
        // 下次弹出键盘时按 mtime 变化重新 mmap 生效。
        if (inited) {
            try {
                final android.content.Context app = ctx.getApplicationContext();
                File df = new File(app.getFilesDir(), DictManager.FILE_BIN);
                long mt = df.exists() ? df.lastModified() : 0L;
                if (DictManager.hasUserDict(app)
                        && (mt == 0L || DictManager.newestSourceMtime(app) > mt
                        || !new File(app.getFilesDir(), DictManager.FILE_MODE).exists())) {
                    // 词库源更新（重新导入 / 模块升级后的整理规则）→ 后台重建并 reload，不阻塞弹键盘
                    if (!rebuilding) {
                        rebuilding = true;
                        new Thread(new Runnable() {
                            @Override
                            public void run() {
                                try {
                                    String msg = DictManager.rebuild(app);
                                    HeLog.f("CPN", "dict rebuilt(stale): " + msg);
                                    File f = new File(app.getFilesDir(), DictManager.FILE_BIN);
                                    long nm = f.exists() ? f.lastModified() : 0L;
                                    if (nm != 0L) {
                                        int r = reloadNative();
                                        HeLog.f("CPN", "reloadNative(stale) -> " + r + " mtime=" + nm);
                                        if (r == 1) loadedBinMtime = nm;
                                    }
                                } catch (Throwable t) {
                                    HeLog.f("CPN", "stale rebuild err " + t);
                                } finally {
                                    rebuilding = false;
                                }
                            }
                        }, "jdh-dict-restale").start();
                    }
                    return;
                }
                if (mt != 0 && mt != loadedBinMtime) {
                    int r = reloadNative();
                    HeLog.f("CPN", "reloadNative -> " + r + " mtime=" + mt);
                    if (r == 1) loadedBinMtime = mt;
                }
            } catch (Throwable ignored) {
            }
            return;
        }
        synchronized (CpNative.class) {
            if (inited) return;
            try {
                if (!loaded) {
                    InputStream in = HeEntry.openAsset("assets/libjdhcp.so");
                    if (in == null) {
                        if (!reported) { reported = true; HeLog.f("CPN", "libjdhcp.so asset missing"); }
                        return;
                    }
                    File out = new File(ctx.getFilesDir(), "libjdhcp.so");
                    try { if (out.exists()) out.setWritable(true, false); } catch (Throwable ignored) { }
                    FileOutputStream fo = new FileOutputStream(out);
                    try {
                        byte[] buf = new byte[8192];
                        int n;
                        while ((n = in.read(buf)) > 0) fo.write(buf, 0, n);
                    } finally {
                        try { in.close(); } catch (Throwable ignored) {}
                        fo.close();
                    }
                    out.setReadable(true, false);
                    out.setExecutable(true, false);
                    out.setWritable(false, false);
                    System.load(out.getAbsolutePath());
                    loaded = true;
                    HeLog.f("CPN", "libjdhcp loaded " + out.length() + "B");
                }
                // 词库文件准备：有用户词库（导入基础 / 手动自定义）时用生成的 bin；
                // 否则用内置资产 bin。
                try {
                    File df = new File(ctx.getFilesDir(), DictManager.FILE_BIN);
                    if (DictManager.hasUserDict(ctx)) {
                        boolean need = !df.exists() || df.length() < 32
                                || DictManager.newestSourceMtime(ctx) > df.lastModified()
                                || !new File(ctx.getFilesDir(), DictManager.FILE_MODE).exists();
                        if (need) {
                            try {
                                String msg = DictManager.rebuild(ctx);
                                HeLog.f("CPN", "dict rebuilt in ensure: " + msg);
                            } catch (Throwable t) {
                                HeLog.f("CPN", "dict rebuild err " + t);
                            }
                        }
                    } else {
                        // [默认无词库] 未导入/未自定义：写一个空 bin，native 不注入任何候选
                        DictManager.writeEmptyBin(df);
                        df.setReadable(true, false);
                        HeLog.f("CPN", "dict empty (no user dict) " + df.length() + "B");
                    }
                } catch (Throwable t) {
                    HeLog.f("CPN", "dict prep err " + t);
                }
                int r = initNative();
                HeLog.f("CPN", "initNative -> " + r);
                if (r == 1) {
                    inited = true;
                    File df = new File(ctx.getFilesDir(), DictManager.FILE_BIN);
                    loadedBinMtime = df.exists() ? df.lastModified() : 0L;
                }
            } catch (Throwable t) {
                if (!reported) { reported = true; HeLog.f("CPN", "ensure err " + t); }
            }
        }
    }

    /** 词库重建后重新加载（仅当前进程已加载/初始化时有效）。 */
    public static void reloadIfLoaded() {
        try {
            if (!loaded || !inited) return;
            int r = reloadNative();
            HeLog.f("CPN", "reloadIfLoaded -> " + r);
        } catch (Throwable t) {
            HeLog.f("CPN", "reloadIfLoaded err " + t);
        }
    }
}
