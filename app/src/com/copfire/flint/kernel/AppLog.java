package com.copfire.flint.kernel;

import android.content.Context;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * 运行日志：按天分文件保存，文件名 Flint_logsYYYY-MM-DD.log。
 *
 * <p>写在私有目录 files/logs/ 下，同时镜像到 Android/data/…/files/logs/，
 * 应用卡死/无法打开时也能用文件管理拿到；查看、导出时拼接最近几天的文件。
 */
public final class AppLog {

    private static final String PREFIX = "Flint_logs-";
    private static final String KEY_ENABLED = "logs_enabled";
    private static final String SUFFIX = ".log";
    private static final int MAX_LINES_PER_DAY = 2000;
    private static final int RECENT_DAYS = 3;

    private AppLog() {}

    public static File dir(Context ctx) {
        return new File(ctx.getFilesDir(), "logs");
    }

    private static String day() {
        return new SimpleDateFormat("yyyy-MM-dd", Locale.US).format(new Date());
    }

    /** 是否开启日志记录（设置 → 运行日志 顶部开关）。 */
    public static boolean isEnabled(Context ctx) {
        try {
            return ctx.getSharedPreferences(com.copfire.flint.kernel.C.SP_NAME, Context.MODE_PRIVATE)
                    .getBoolean(KEY_ENABLED, true);
        } catch (Throwable t) { return true; }
    }

    public static void setEnabled(Context ctx, boolean on) {
        ctx.getSharedPreferences(com.copfire.flint.kernel.C.SP_NAME, Context.MODE_PRIVATE)
                .edit().putBoolean(KEY_ENABLED, on).apply();
    }

    /** 文件名：Flint_logs-V<版本号>-YYYY-MM-DD.log（版本更新或跨天都会换新文件）。 */
    private static File fileFor(Context ctx, String day) {
        String ver = "V" + com.copfire.flint.kernel.C.VERSION;
        return new File(dir(ctx), PREFIX + ver + "-" + day + SUFFIX);
    }

    public static File todayFile(Context ctx) {
        return fileFor(ctx, day());
    }

    public static synchronized void i(Context ctx, String tag, String msg) {
        if (ctx == null || !isEnabled(ctx)) return;
        try {
            String day = day();
            String ts = new SimpleDateFormat("MM-dd HH:mm:ss", Locale.US).format(new Date());
            String line = ts + " [" + (tag == null ? "" : tag) + "] " + (msg == null ? "" : msg);
            File f = fileFor(ctx, day);
            if (!f.getParentFile().exists()) f.getParentFile().mkdirs();
            String merged = readFile(f) + line + "\n";
            String[] lines = merged.split("\n");
            if (lines.length > MAX_LINES_PER_DAY) {
                StringBuilder sb = new StringBuilder();
                for (int k = lines.length - MAX_LINES_PER_DAY; k < lines.length; k++) sb.append(lines[k]).append('\n');
                merged = sb.toString();
            }
            FileOutputStream fo = new FileOutputStream(f, false);
            fo.write(merged.getBytes("UTF-8"));
            fo.close();
            try {
                File extDir = ctx.getExternalFilesDir(null);
                if (extDir != null) {
                    File extLogs = new File(extDir, "logs");
                    if (!extLogs.exists()) extLogs.mkdirs();
                    FileOutputStream fe = new FileOutputStream(new File(extLogs, PREFIX + day + SUFFIX), false);
                    fe.write(merged.getBytes("UTF-8"));
                    fe.close();
                }
            } catch (Throwable ignored) {}
        } catch (Throwable ignored) {}
    }

    /** 把最近 30 天的日志各发布一份到「下载」目录（Download/Flint/Flint_logsYYYY-MM-DD.log）。 */
    public static synchronized void publishToDownloads(Context ctx) {
        if (ctx == null) return;
        try {
            if (android.os.Build.VERSION.SDK_INT < 29) return;
            List<File> fs = recentFiles(ctx, 30);
            if (fs.isEmpty()) return;
            android.content.ContentResolver cr = ctx.getContentResolver();
            android.net.Uri col = android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI;
            for (File f : fs) {
                String name = f.getName();
                try {
                    android.database.Cursor c = cr.query(col, new String[]{android.provider.MediaStore.Downloads._ID},
                            android.provider.MediaStore.Downloads.DISPLAY_NAME + "=?", new String[]{name}, null);
                    if (c != null) {
                        while (c.moveToNext()) {
                            long id = c.getLong(0);
                            try { cr.delete(android.content.ContentUris.withAppendedId(col, id), null, null); } catch (Throwable ignored) {}
                        }
                        c.close();
                    }
                } catch (Throwable ignored) {}
                android.content.ContentValues cv = new android.content.ContentValues();
                cv.put(android.provider.MediaStore.Downloads.DISPLAY_NAME, name);
                cv.put(android.provider.MediaStore.Downloads.MIME_TYPE, "text/plain");
                cv.put(android.provider.MediaStore.Downloads.RELATIVE_PATH, "Download/Flint");
                android.net.Uri uri = cr.insert(col, cv);
                if (uri == null) continue;
                java.io.OutputStream os = cr.openOutputStream(uri);
                if (os != null) {
                    os.write(readFile(f).getBytes("UTF-8"));
                    os.flush();
                    os.close();
                }
            }
        } catch (Throwable ignored) {}
    }

    /** 最近几天的日志拼在一起（查看 / 导出用）。 */
    public static String read(Context ctx) {
        List<File> fs = recentFiles(ctx, RECENT_DAYS);
        if (fs.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < fs.size(); i++) {
            sb.append("===== ").append(fs.get(i).getName()).append(" =====\n");
            sb.append(readFile(fs.get(i)));
        }
        return sb.toString();
    }

    public static String tail(Context ctx, int n) {
        String all = read(ctx);
        if (all.length() == 0) return "";
        String[] lines = all.split("\n");
        StringBuilder sb = new StringBuilder();
        int from = Math.max(0, lines.length - n);
        for (int i = from; i < lines.length; i++) sb.append(lines[i]).append('\n');
        return sb.toString();
    }

    /** 删除单个日志文件（含外部镜像）。 */
    public static void deleteFile(Context ctx, File f) {
        if (f == null) return;
        String name = f.getName();
        try { f.delete(); } catch (Throwable ignored) {}
        try {
            File ext = ctx.getExternalFilesDir(null);
            if (ext != null) new File(new File(ext, "logs"), name).delete();
        } catch (Throwable ignored) {}
    }

    /** 清空所有按天日志文件。 */
    public static void clear(Context ctx) {
        try {
            File[] arr = dir(ctx).listFiles();
            if (arr != null) for (File f : arr) if (f.getName().startsWith(PREFIX)) f.delete();
        } catch (Throwable ignored) {}
        try {
            File ext = ctx.getExternalFilesDir(null);
            if (ext != null) {
                File[] arr = new File(ext, "logs").listFiles();
                if (arr != null) for (File f : arr) if (f.getName().startsWith(PREFIX)) f.delete();
            }
        } catch (Throwable ignored) {}
        try { new File(ctx.getFilesDir(), "run.log").delete(); } catch (Throwable ignored) {}
    }

    /** 所有日志文件，按修改时间倒序（最新在前）。 */
    public static List<File> listFiles(Context ctx) {
        List<File> out = new ArrayList<File>();
        File[] arr = dir(ctx).listFiles();
        if (arr == null) return out;
        for (File f : arr) {
            String n = f.getName();
            if (f.isFile() && n.startsWith(PREFIX) && n.endsWith(SUFFIX)) out.add(f);
        }
        Collections.sort(out, new Comparator<File>() {
            public int compare(File a, File b) { return Long.compare(b.lastModified(), a.lastModified()); }
        });
        return out;
    }

    private static List<File> recentFiles(Context ctx, int days) {
        List<File> all = listFiles(ctx);
        if (all.size() <= days) return all;
        List<File> out = new ArrayList<File>(all.subList(0, days));
        Collections.reverse(out);
        return out;
    }

    /** 读取单个日志文件的全文。 */
    public static String readFile(File f) {
        try {
            if (f == null || !f.exists()) return "";
            FileInputStream in = new FileInputStream(f);
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
            in.close();
            return new String(bo.toByteArray(), "UTF-8");
        } catch (Throwable t) {
            return "";
        }
    }
}
