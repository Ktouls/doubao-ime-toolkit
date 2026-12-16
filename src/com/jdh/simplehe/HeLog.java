package com.jdh.simplehe;

import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.provider.MediaStore;

import java.io.BufferedWriter;
import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;

import de.robv.android.xposed.XposedBridge;

/**
 * 简单鹤日志（日志版）：异步后台写盘 + 双目录 + 每日自动清理。
 *
 * <p>两个输出位置，均不依赖 root（NPatch 内置 / LSPosed 普通安装均可）：
 * <ul>
 *   <li>豆包应用目录：{@code /storage/emulated/0/Android/data/com.bytedance.android.doubaoime/files/jdh_he_yyyyMMdd.log}</li>
 *   <li>下载目录：通过 MediaStore 写入 {@code Download/jdh_he_yyyyMMdd.log}
 *       （Android 10+ 无需存储权限；旧版本回退为直接写 /sdcard/Download）</li>
 * </ul>
 *
 * <p>每天切换新文件，并自动删除这两个目录里本模块的旧日志（jdh_he*.log），即"一天一清"。
 * 打字热路径只入队，由单个后台线程批量写盘、定时 flush。
 */
public final class HeLog {
    private static final String TAG = "JDH-He";
    private static final String PKG = "com.bytedance.android.doubaoime";
    private static final String PREFIX = "jdh_he_";
    private static final String SUFFIX = ".log";

    private static final String[] FILES_DIRS = {
            "/storage/emulated/0/Android/data/" + PKG + "/files",
            "/sdcard/Android/data/" + PKG + "/files",
            "/data/user/0/" + PKG + "/files"
    };
    private static final String[] DOWNLOAD_DIRS = {
            "/storage/emulated/0/Download",
            "/sdcard/Download"
    };

    private static final long FLUSH_MS = 400L;
    private static final int FLUSH_BYTES = 4096;
    private static final int QUEUE_CAPACITY = 4096;
    private static final int MAX_MESSAGE_CHARS = 1500;

    private static final class Entry {
        final long timeMs;
        final String tag;
        final String message;
        final boolean echo;

        Entry(long timeMs, String tag, String message, boolean echo) {
            this.timeMs = timeMs;
            this.tag = tag;
            this.message = message;
            this.echo = echo;
        }
    }

    private static final ArrayBlockingQueue<Entry> QUEUE = new ArrayBlockingQueue<>(QUEUE_CAPACITY);
    private static final Object THROTTLE_LOCK = new Object();

    private static volatile boolean workerStarted;
    private static String lastKey = "";
    private static long lastKeyAt;

    private HeLog() {}

    /** 启动时调用：确保后台写线程已起，并记录日志去向。 */
    public static void initAndReport(String tag) {
        ensureWorker();
        f(tag, "日志版已启用：豆包目录=Android/data/" + PKG + "/files/jdh_he_日期.log"
                + "；下载目录=Download/jdh_he_日期.log（MediaStore，无需 root）"
                + "；每天自动清理旧日志");
    }

    public static void f(String tag, String message) {
        boolean echo = "ERR".equals(tag) || "INIT".equals(tag);
        ensureWorker();
        Entry item = new Entry(System.currentTimeMillis(), tag, message, echo);
        if (!QUEUE.offer(item)) {
            // 队列满时丢弃最旧的非关键日志，绝不阻塞打字线程
            QUEUE.poll();
            QUEUE.offer(item);
        }
        if (echo) {
            try { XposedBridge.log("[" + TAG + "] " + tag + ": " + message); } catch (Throwable ignored) {}
        }
    }

    /** 同一 key 80ms 内只记一条，避免热点路径刷屏。 */
    public static void throttled(String key, String message) {
        long now = System.currentTimeMillis();
        synchronized (THROTTLE_LOCK) {
            if (key.equals(lastKey) && now - lastKeyAt < 80L) return;
            lastKey = key;
            lastKeyAt = now;
        }
        f(key, message);
    }

    public static String primaryPath() {
        Context ctx = appContext();
        if (ctx != null) {
            try {
                File dir = ctx.getExternalFilesDir(null);
                if (dir != null) return new File(dir, PREFIX + "yyyyMMdd" + SUFFIX).getAbsolutePath();
            } catch (Throwable ignored) {}
        }
        return FILES_DIRS[0] + "/" + PREFIX + "yyyyMMdd" + SUFFIX;
    }

    private static void ensureWorker() {
        if (workerStarted) return;
        synchronized (HeLog.class) {
            if (workerStarted) return;
            workerStarted = true;
            Thread worker = new Thread(new Runnable() {
                @Override
                public void run() {
                    runWriterLoop();
                }
            }, "jdh-log");
            worker.setDaemon(true);
            worker.setPriority(Thread.MIN_PRIORITY);
            worker.start();
        }
    }

    private static String dayName(String day) {
        return PREFIX + day + SUFFIX;
    }

    private static void cleanOldFiles(File dir, String day) {
        try {
            File[] files = dir.listFiles();
            if (files == null) return;
            String today = dayName(day);
            for (File f : files) {
                if (!f.isFile()) continue;
                String n = f.getName();
                if (!n.startsWith("jdh_he") || !n.endsWith(SUFFIX)) continue;
                if (n.equals(today)) continue;
                try { f.delete(); } catch (Throwable ignored) {}
            }
        } catch (Throwable ignored) {}
    }

    private static final class FileSink {
        final File file;
        final BufferedWriter writer;

        FileSink(File file, BufferedWriter writer) {
            this.file = file;
            this.writer = writer;
        }

        boolean write(String line) {
            try {
                writer.write(line);
                return true;
            } catch (Throwable t) {
                return false;
            }
        }

        void flush() {
            try { writer.flush(); } catch (Throwable ignored) {}
        }

        void close() {
            try { writer.flush(); } catch (Throwable ignored) {}
            try { writer.close(); } catch (Throwable ignored) {}
        }
    }

    private static FileSink openFileSink(String day) {
        String ctxDir = null;
        Context ctx = appContext();
        if (ctx != null) {
            try {
                File dir = ctx.getExternalFilesDir(null);
                if (dir != null) ctxDir = dir.getAbsolutePath();
            } catch (Throwable ignored) {}
        }
        if (ctxDir != null) {
            FileSink s = openFileSinkAt(ctxDir, day);
            if (s != null) return s;
        }
        for (String dir : FILES_DIRS) {
            FileSink s = openFileSinkAt(dir, day);
            if (s != null) return s;
        }
        return null;
    }

    private static FileSink openFileSinkAt(String dirPath, String day) {
        try {
            File dir = new File(dirPath);
            if (!dir.exists() && !dir.mkdirs()) return null;
            cleanOldFiles(dir, day);
            File file = new File(dir, dayName(day));
            FileOutputStream fos = new FileOutputStream(file, true);
            BufferedWriter w = new BufferedWriter(
                    new OutputStreamWriter(fos, StandardCharsets.UTF_8), 8192);
            return new FileSink(file, w);
        } catch (Throwable t) {
            return null;
        }
    }

    private static final class DownloadSink {
        BufferedWriter writer;
        String desc;

        boolean write(String line) {
            try {
                writer.write(line);
                return true;
            } catch (Throwable t) {
                return false;
            }
        }

        void flush() {
            try { writer.flush(); } catch (Throwable ignored) {}
        }

        void close() {
            try { writer.flush(); } catch (Throwable ignored) {}
            try { writer.close(); } catch (Throwable ignored) {}
        }

        static DownloadSink open(String day) {
            String fname = dayName(day);
            if (Build.VERSION.SDK_INT >= 29) {
                DownloadSink s = openMedia(day, fname);
                if (s != null) return s;
            }
            return openRaw(day, fname);
        }

        private static DownloadSink openMedia(String day, String fname) {
            try {
                Context ctx = appContext();
                if (ctx == null) return null;
                ContentResolver cr = ctx.getContentResolver();
                Uri collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI;

                // 先清理旧日志（仅本模块前缀；删不动的行忽略）
                Cursor old = null;
                try {
                    old = cr.query(collection,
                            new String[]{MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME},
                            MediaStore.MediaColumns.DISPLAY_NAME + " LIKE ?",
                            new String[]{"jdh_he%"}, null);
                    if (old != null) {
                        int idIdx = old.getColumnIndex(MediaStore.MediaColumns._ID);
                        int nameIdx = old.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME);
                        while (old.moveToNext()) {
                            String name = nameIdx >= 0 ? old.getString(nameIdx) : null;
                            if (name == null) continue;
                            if (!name.startsWith("jdh_he") || !name.endsWith(SUFFIX)) continue;
                            if (name.equals(fname)) continue;
                            long id = idIdx >= 0 ? old.getLong(idIdx) : -1;
                            if (id >= 0) {
                                try { cr.delete(ContentUris.withAppendedId(collection, id), null, null); }
                                catch (Throwable ignored) {}
                            }
                        }
                    }
                } catch (Throwable ignored) {
                } finally {
                    if (old != null) try { old.close(); } catch (Throwable ignored) {}
                }

                // 找今天的文件（同日重启继续追加）
                Uri target = null;
                Cursor cur = null;
                try {
                    cur = cr.query(collection,
                            new String[]{MediaStore.MediaColumns._ID},
                            MediaStore.MediaColumns.DISPLAY_NAME + "=?",
                            new String[]{fname}, null);
                    if (cur != null && cur.moveToFirst()) {
                        long id = cur.getLong(0);
                        target = ContentUris.withAppendedId(collection, id);
                    }
                } catch (Throwable ignored) {
                } finally {
                    if (cur != null) try { cur.close(); } catch (Throwable ignored) {}
                }

                OutputStream os = null;
                if (target != null) {
                    try { os = cr.openOutputStream(target, "wa"); }
                    catch (Throwable t) { os = null; }
                    if (os == null) {
                        try { cr.delete(target, null, null); } catch (Throwable ignored) {}
                        target = null;
                    }
                }
                if (target == null) {
                    ContentValues cv = new ContentValues();
                    cv.put(MediaStore.MediaColumns.DISPLAY_NAME, fname);
                    cv.put(MediaStore.MediaColumns.MIME_TYPE, "text/plain");
                    cv.put(MediaStore.MediaColumns.RELATIVE_PATH, "Download/");
                    cv.put(MediaStore.MediaColumns.IS_PENDING, 1);
                    target = cr.insert(collection, cv);
                    if (target == null) return null;
                    try {
                        os = cr.openOutputStream(target, "w");
                    } catch (Throwable t) {
                        os = null;
                    }
                    if (os == null) {
                        try { cr.delete(target, null, null); } catch (Throwable ignored) {}
                        return null;
                    }
                    ContentValues done = new ContentValues();
                    done.put(MediaStore.MediaColumns.IS_PENDING, 0);
                    try { cr.update(target, done, null, null); } catch (Throwable ignored) {}
                }
                if (os == null) return null;
                DownloadSink s = new DownloadSink();
                s.writer = new BufferedWriter(
                        new OutputStreamWriter(os, StandardCharsets.UTF_8), 8192);
                s.desc = "MediaStore Download/" + fname;
                return s;
            } catch (Throwable t) {
                return null;
            }
        }

        private static DownloadSink openRaw(String day, String fname) {
            for (String dirPath : DOWNLOAD_DIRS) {
                try {
                    File dir = new File(dirPath);
                    if (!dir.isDirectory() && !dir.mkdirs()) continue;
                    cleanOldFiles(dir, day);
                    File file = new File(dir, fname);
                    FileOutputStream fos = new FileOutputStream(file, true);
                    BufferedWriter w = new BufferedWriter(
                            new OutputStreamWriter(fos, StandardCharsets.UTF_8), 8192);
                    DownloadSink s = new DownloadSink();
                    s.writer = w;
                    s.desc = file.getAbsolutePath();
                    return s;
                } catch (Throwable ignored) {}
            }
            return null;
        }
    }

    private static String formatLine(SimpleDateFormat fmt, Date date, Entry e) {
        date.setTime(e.timeMs);
        StringBuilder sb = new StringBuilder(128);
        sb.append(fmt.format(date)).append(' ').append(e.tag).append(": ").append(safe(e.message)).append('\n');
        return sb.toString();
    }

    private static void writeBoth(FileSink fs, DownloadSink ds, String line) {
        if (fs != null) fs.write(line);
        if (ds != null) ds.write(line);
    }

    private static void flushBoth(FileSink fs, DownloadSink ds) {
        if (fs != null) fs.flush();
        if (ds != null) ds.flush();
    }

    private static void runWriterLoop() {
        SimpleDateFormat format = new SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.getDefault());
        SimpleDateFormat dayFmt = new SimpleDateFormat("yyyyMMdd", Locale.getDefault());
        Date date = new Date();
        String day = null;
        FileSink fs = null;
        DownloadSink ds = null;
        int pendingBytes = 0;
        long lastFlush = System.currentTimeMillis();
        long lastReopenTry = 0L;

        while (true) {
            try {
                long now = System.currentTimeMillis();
                String today = dayFmt.format(new Date(now));
                if (!today.equals(day)) {
                    if (fs != null) fs.close();
                    if (ds != null) ds.close();
                    fs = null;
                    ds = null;
                    day = today;
                    pendingBytes = 0;
                    lastFlush = now;
                    fs = openFileSink(day);
                    ds = DownloadSink.open(day);
                    lastReopenTry = now;
                    date.setTime(now);
                    String header = format.format(date) + " LOG: 新日志 day=" + day
                            + " 豆包目录=" + (fs != null ? fs.file.getAbsolutePath() : "不可写")
                            + " 下载目录=" + (ds != null ? ds.desc : "不可写")
                            + " 清理=每日\n";
                    writeBoth(fs, ds, header);
                } else if ((fs == null || ds == null) && now - lastReopenTry > 5000L) {
                    // 某个目录暂时不可写时，每隔 5 秒重试补齐（例如 Application 还没就绪）
                    lastReopenTry = now;
                    if (fs == null) fs = openFileSink(day);
                    if (ds == null) ds = DownloadSink.open(day);
                }

                Entry first = QUEUE.poll(FLUSH_MS, TimeUnit.MILLISECONDS);
                if (first != null) {
                    String line = formatLine(format, date, first);
                    writeBoth(fs, ds, line);
                    pendingBytes += line.length();
                    Entry next;
                    while ((next = QUEUE.poll()) != null) {
                        line = formatLine(format, date, next);
                        writeBoth(fs, ds, line);
                        pendingBytes += line.length();
                        if (pendingBytes >= FLUSH_BYTES) {
                            flushBoth(fs, ds);
                            pendingBytes = 0;
                            lastFlush = System.currentTimeMillis();
                        }
                    }
                    if (pendingBytes > 0 && (pendingBytes >= FLUSH_BYTES
                            || System.currentTimeMillis() - lastFlush >= FLUSH_MS)) {
                        flushBoth(fs, ds);
                        pendingBytes = 0;
                        lastFlush = System.currentTimeMillis();
                    }
                } else if (pendingBytes > 0) {
                    flushBoth(fs, ds);
                    pendingBytes = 0;
                    lastFlush = System.currentTimeMillis();
                }
            } catch (Throwable ignored) {
                // 写盘异常不抛出，避免杀掉后台线程
                try { if (fs != null) fs.close(); } catch (Throwable ignored2) {}
                try { if (ds != null) ds.close(); } catch (Throwable ignored2) {}
                fs = null;
                ds = null;
                pendingBytes = 0;
                try { Thread.sleep(200L); } catch (Throwable ignored2) {}
            }
        }
    }

    private static Context appContext() {
        try {
            Class<?> at = Class.forName("android.app.ActivityThread");
            Object app = at.getMethod("currentApplication").invoke(null);
            if (app instanceof Context) return (Context) app;
            Object thread = at.getMethod("currentActivityThread").invoke(null);
            if (thread != null) {
                Object a2 = at.getField("mInitialApplication").get(thread);
                if (a2 instanceof Context) return (Context) a2;
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private static String safe(String message) {
        if (message == null) return "null";
        String value = message.replace('\n', ' ').replace('\r', ' ');
        return value.length() > MAX_MESSAGE_CHARS
                ? value.substring(0, MAX_MESSAGE_CHARS) + "..." : value;
    }
}
