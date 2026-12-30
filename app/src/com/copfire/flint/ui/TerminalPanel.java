package com.copfire.flint.ui;

import android.app.Activity;
import android.app.Dialog;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import com.copfire.flint.tools.ShellEngine;

import java.io.File;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.HashMap;
import java.util.Map;

/** 终端设置面板：Linux rootfs（Alpine）状态、镜像源选择与重置。 */
public final class TerminalPanel {
    private final Activity act;
    private final Dialog dialog;
    private final LinearLayout root;
    private final TextView titleView;
    private final LinearLayout content;
    private final Runnable onChanged;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final Map<String, Long> lat = new HashMap<String, Long>();
    private int page = 0; // 0 主设置 1 Alpine 2 pip 3 npm 4 浏览文件

    private TerminalPanel(Activity act, Runnable onChanged) {
        this.act = act;
        this.onChanged = onChanged;
        dialog = new Dialog(act);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        Theme.init(act);
        root = new LinearLayout(act);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Theme.bg());

        LinearLayout bar = new LinearLayout(act);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(dp(10), dp(34), dp(14), dp(10));
        TextView back = new TextView(act);
        back.setText("←");
        back.setTextSize(22);
        back.setTextColor(Theme.text());
        back.setPadding(dp(8), dp(4), dp(12), dp(4));
        back.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                if (page == 0) dialog.dismiss();
                else { page = 0; render(); }
            }
        });
        bar.addView(back);
        titleView = new TextView(act);
        titleView.setTextSize(19f);
        titleView.setTextColor(Theme.text());
        titleView.setTypeface(null, android.graphics.Typeface.BOLD);
        bar.addView(titleView, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        root.addView(bar);

        ScrollView sv = new ScrollView(act);
        sv.setFillViewport(true);
        content = new LinearLayout(act);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(0, 0, 0, dp(30));
        sv.addView(content);
        root.addView(sv, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        dialog.setContentView(root);
        Window w = dialog.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new ColorDrawable(Theme.bg()));
            w.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
        }
        render();
    }

    public static void show(Activity act, Runnable onChanged) {
        TerminalPanel p = new TerminalPanel(act, onChanged);
        p.dialog.show();
        Window w = p.dialog.getWindow();
        if (w != null) w.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
    }

    private int dp(float v) { return Theme.dp(act, v); }

    private android.graphics.drawable.Drawable pbg() {
        try {
            android.util.TypedValue tv = new android.util.TypedValue();
            if (act.getTheme().resolveAttribute(android.R.attr.selectableItemBackground, tv, true) && tv.resourceId != 0) {
                return act.getDrawable(tv.resourceId);
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private void render() {
        content.removeAllViews();
        if (page == 0) { titleView.setText(Tr.s("终端设置")); renderMain(); }
        else if (page == 1) { titleView.setText("Alpine APK"); renderAlpine(); }
        else if (page == 2) { titleView.setText("Python pip"); renderPipNpm(true); }
        else if (page == 3) { titleView.setText("Node.js npm"); renderPipNpm(false); }
        else { titleView.setText(Tr.s("浏览文件")); renderFiles(); }
    }

    // ------------------------------------------------------------ 主设置页
    private void renderMain() {
        final File rootDir = ShellEngine.alpineRoot(act);
        boolean ready = ShellEngine.alpineReady(act);

        content.addView(sectionLabel(Tr.s("状态")));
        LinearLayout st = card();
        st.addView(simpleRow(ready ? "✓" : null, ready ? Tr.s("已安装") : Tr.s("未安装"), null, null, null, !ready));
        st.addView(divider());
        final TextView sizeVal = new TextView(act);
        sizeVal.setText(Tr.s("正在计算…"));
        sizeVal.setTextSize(13.5f);
        sizeVal.setTextColor(Theme.text2());
        st.addView(simpleRow(null, Tr.s("大小"), sizeVal, null, null, false));
        st.addView(divider());
        st.addView(wideRow(Tr.s("路径"), rootDir.getAbsolutePath()));
        content.addView(st);
        new Thread(new Runnable() {
            public void run() {
                final String s = fmtSize(dirSize(rootDir));
                ui.post(new Runnable() { public void run() { sizeVal.setText(s); } });
            }
        }, "rootfs-size").start();

        content.addView(sectionLabel(Tr.s("浏览")));
        LinearLayout br = card();
        br.addView(simpleRow(null, Tr.s("浏览文件"), null, null, new View.OnClickListener() {
            public void onClick(View v) { page = 4; render(); }
        }, false));
        content.addView(br);

        content.addView(sectionLabel(Tr.s("镜像")));
        LinearLayout mr = card();
        mr.addView(simpleRow("⚡", Tr.s("检测最快镜像"), null, null, new View.OnClickListener() {
            public void onClick(View v) { detectFastest(); }
        }, true));
        mr.addView(divider());
        mr.addView(simpleRow("▲", "Alpine APK", null, currentMirrorName(ShellEngine.ALPINE_MIRRORS,
                ShellEngine.useMirror(act) ? ShellEngine.alpineMirror(act) : ShellEngine.ALPINE_MIRRORS.length - 1),
                new View.OnClickListener() { public void onClick(View v) { page = 1; render(); } }, false));
        mr.addView(divider());
        mr.addView(simpleRow("py", "Python pip", null, ShellEngine.PIP_MIRRORS[ShellEngine.pipMirror(act)][0],
                new View.OnClickListener() { public void onClick(View v) { page = 2; render(); } }, false));
        mr.addView(divider());
        mr.addView(simpleRow("JS", "Node.js npm", null, ShellEngine.NPM_MIRRORS[ShellEngine.npmMirror(act)][0],
                new View.OnClickListener() { public void onClick(View v) { page = 3; render(); } }, false));
        content.addView(mr);

        content.addView(sectionLabel(Tr.s("操作")));
        LinearLayout op = card();
        op.addView(rowWithSub("↻", Tr.s("重置 Rootfs"), Tr.s("删除全部并重新安装"), new View.OnClickListener() {
            public void onClick(View v) { confirmReset(false); }
        }));
        op.addView(divider());
        op.addView(rowWithSub("⬇", Tr.s("重置并备份用户数据"), Tr.s("重置前保存 /root"), new View.OnClickListener() {
            public void onClick(View v) { confirmReset(true); }
        }));
        content.addView(op);
    }

    private static String currentMirrorName(String[][] arr, int idx) {
        return arr[Math.max(0, Math.min(arr.length - 1, idx))][0];
    }

    private void confirmReset(final boolean backup) {
        new AppDialog.Builder(act)
                .setTitle(backup ? Tr.s("重置并备份用户数据") : Tr.s("重置 Rootfs"))
                .setMessage(Tr.s("确定要重置 Rootfs 吗？所有装在里面的包和文件都会被删除。"))
                .setNegativeButton(Tr.s("取消"), null)
                .setPositiveButton(Tr.s("重置"), new android.content.DialogInterface.OnClickListener() {
                    public void onClick(android.content.DialogInterface d, int w) { doReset(backup); }
                }).show();
    }

    private void doReset(final boolean backup) {
        Snack.show(act, Tr.s("正在重置 Rootfs…"));
        new Thread(new Runnable() {
            public void run() {
                final boolean ok = ShellEngine.resetAlpine(act, backup);
                ui.post(new Runnable() {
                    public void run() {
                        Snack.show(act, ok ? Tr.s("Rootfs 已重置") : Tr.s("重置失败：") + ShellEngine.alpineError());
                        render();
                        if (ok && onChanged != null) onChanged.run();
                    }
                });
            }
        }, "rootfs-reset").start();
    }

    // ------------------------------------------------------------ 镜像源
    private void renderAlpine() {
        content.addView(sectionLabel(Tr.s("当前")));
        LinearLayout cur = card();
        final boolean use = ShellEngine.useMirror(act);
        cur.addView(switchRow(Tr.s("使用镜像"), use, new View.OnClickListener() {
            public void onClick(View v) {
                ShellEngine.setUseMirror(act, !ShellEngine.useMirror(act));
                render();
            }
        }));
        cur.addView(divider());
        int idx = use ? ShellEngine.alpineMirror(act) : ShellEngine.ALPINE_MIRRORS.length - 1;
        String[] cm = ShellEngine.ALPINE_MIRRORS[idx];
        cur.addView(wideRow(cm[0], cm[2]));
        content.addView(cur);

        content.addView(sectionLabel(Tr.s("镜像")));
        LinearLayout list = card();
        list.addView(simpleRow("⚡", Tr.s("检测最快镜像"), null, null, new View.OnClickListener() {
            public void onClick(View v) { detectFastest(); }
        }, true));
        for (int i = 0; i < ShellEngine.ALPINE_MIRRORS.length; i++) {
            list.addView(divider());
            final int mi = i;
            final String[] m = ShellEngine.ALPINE_MIRRORS[i];
            boolean selected = ShellEngine.useMirror(act) && ShellEngine.alpineMirror(act) == i;
            LinearLayout row = mirrorRow(selected, m[0], m[1], m[2], lat.get(m[2]), new View.OnClickListener() {
                public void onClick(View v) {
                    ShellEngine.setAlpineMirror(act, mi);
                    render();
                }
            });
            list.addView(row);
        }
        content.addView(list);
        content.addView(hintRow(Tr.s("apk 源会写入 rootfs 的 /etc/apk/repositories，新装包立即生效。")));
        probeAll(ShellEngine.ALPINE_MIRRORS, 1);
    }

    private void renderPipNpm(final boolean pip) {
        content.addView(sectionLabel(Tr.s("镜像")));
        LinearLayout list = card();
        final String[][] arr = pip ? ShellEngine.PIP_MIRRORS : ShellEngine.NPM_MIRRORS;
        int sel = pip ? ShellEngine.pipMirror(act) : ShellEngine.npmMirror(act);
        for (int i = 0; i < arr.length; i++) {
            if (i > 0) list.addView(divider());
            final int mi = i;
            String[] m = arr[i];
            boolean selected = sel == i;
            list.addView(mirrorRow(selected, m[0], null, m[1], null, new View.OnClickListener() {
                public void onClick(View v) {
                    if (pip) ShellEngine.setPipMirror(act, mi);
                    else ShellEngine.setNpmMirror(act, mi);
                    render();
                }
            }));
        }
        content.addView(list);
        content.addView(hintRow(pip ? Tr.s("pip 源写入 /root/.config/pip/pip.conf")
                : Tr.s("npm 源写入 /root/.npmrc")));
    }

    /** 镜像行：单选圆点 + 名称/地区 + 地址 + 延迟徽标。 */
    private LinearLayout mirrorRow(boolean selected, String name, String region, String url, Long ms, View.OnClickListener click) {
        LinearLayout row = new LinearLayout(act);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(16), dp(12), dp(16), dp(12));
        View radio = new View(act);
        GradientDrawable gd = new GradientDrawable();
        gd.setShape(GradientDrawable.OVAL);
        if (selected) { gd.setColor(Theme.primary()); }
        else { gd.setColor(0x00000000); gd.setStroke(dp(1.5f), Theme.text3()); }
        radio.setBackground(gd);
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(dp(18), dp(18));
        rlp.rightMargin = dp(12);
        row.addView(radio, rlp);
        LinearLayout col = new LinearLayout(act);
        col.setOrientation(LinearLayout.VERTICAL);
        TextView n = new TextView(act);
        n.setText(region == null ? name : (name + "  " + region));
        n.setTextSize(15f);
        n.setTextColor(Theme.text());
        col.addView(n);
        TextView u = new TextView(act);
        u.setText(url);
        u.setTextSize(12.5f);
        u.setTextColor(Theme.text2());
        u.setSingleLine(true);
        u.setEllipsize(android.text.TextUtils.TruncateAt.END);
        col.addView(u);
        row.addView(col, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView badge = new TextView(act);
        badge.setTextSize(12f);
        if (ms != null) {
            long v = ms;
            if (v < 0) { badge.setText(Tr.s("超时")); badge.setTextColor(Theme.text3()); }
            else {
                badge.setText(v + "ms");
                badge.setTextColor(v < 300 ? 0xFF2BB673 : (v < 1200 ? 0xFFE08A00 : 0xFFE5484D));
            }
        } else badge.setText("");
        row.addView(badge);
        row.setOnClickListener(click);
        return row;
    }

    private void detectFastest() {
        Snack.show(act, Tr.s("正在检测最快镜像…"));
        probeAll(ShellEngine.ALPINE_MIRRORS, 2);
    }

    /** 后台探测镜像延迟；target=1 只记录（Alpine 页刷新徽标），target=2 自动选最快的。 */
    private void probeAll(final String[][] arr, final int target) {
        final int n = arr.length;
        final int[] done = {0};
        final long[] best = {-1};
        final int[] bestIdx = {-1};
        for (int i = 0; i < n; i++) {
            final int idx = i;
            final String url = arr[i][2];
            new Thread(new Runnable() {
                public void run() {
                    long ms = probe(url);
                    synchronized (lat) { lat.put(url, ms); }
                    synchronized (done) {
                        done[0]++;
                        if (ms >= 0 && (best[0] < 0 || ms < best[0])) { best[0] = ms; bestIdx[0] = idx; }
                        if (done[0] == n) {
                            if (target == 2 && bestIdx[0] >= 0) {
                                ShellEngine.setAlpineMirror(act, bestIdx[0]);
                            }
                            ui.post(new Runnable() {
                                public void run() {
                                    if (target == 2) {
                                        Snack.show(act, Tr.s("已选择最快镜像：") + arr[Math.max(0, bestIdx[0])][0]);
                                    }
                                    render();
                                }
                            });
                        }
                    }
                }
            }, "mirror-probe").start();
        }
    }

    private static long probe(String url) {
        HttpURLConnection c = null;
        try {
            long t0 = System.currentTimeMillis();
            c = (HttpURLConnection) new URL(url).openConnection();
            c.setConnectTimeout(2500);
            c.setReadTimeout(2500);
            c.setRequestMethod("HEAD");
            c.setInstanceFollowRedirects(true);
            int code = c.getResponseCode();
            long dt = System.currentTimeMillis() - t0;
            return code >= 200 && code < 500 ? dt : -1;
        } catch (Throwable t) {
            return -1;
        } finally {
            try { if (c != null) c.disconnect(); } catch (Throwable ignored) {}
        }
    }

    // ------------------------------------------------------------ 浏览文件
    private void renderFiles() {
        File rootDir = ShellEngine.alpineRoot(act);
        content.addView(hintRow(rootDir.getAbsolutePath()));
        LinearLayout list = card();
        File[] arr = rootDir.listFiles();
        if (arr == null || arr.length == 0) {
            list.addView(hintRow(Tr.s("目录为空")));
        } else {
            java.util.Arrays.sort(arr, new java.util.Comparator<File>() {
                public int compare(File a, File b) { return a.getName().compareToIgnoreCase(b.getName()); }
            });
            for (int i = 0; i < arr.length; i++) {
                if (i > 0) list.addView(divider());
                final File f = arr[i];
                list.addView(simpleRow(f.isDirectory() ? "📁" : "📄", f.getName(), null,
                        f.isDirectory() ? Tr.s("目录") : fmtSize(f.length()), null, false));
            }
        }
        content.addView(list);
    }

    // ------------------------------------------------------------ 小组件
    private TextView sectionLabel(String text) {
        TextView t = new TextView(act);
        t.setText(text);
        t.setTextSize(12.5f);
        t.setTextColor(Theme.link());
        t.setPadding(dp(22), dp(16), dp(22), dp(6));
        return t;
    }

    private LinearLayout card() {
        LinearLayout c = new LinearLayout(act);
        c.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(Theme.surface2());
        gd.setCornerRadius(dp(Theme.R_XL));
        c.setBackground(gd);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.leftMargin = dp(16);
        lp.rightMargin = dp(16);
        lp.topMargin = dp(4);
        c.setLayoutParams(lp);
        c.setClipToOutline(true);
        return c;
    }

    private View divider() {
        View v = new View(act);
        v.setBackgroundColor(Theme.border());
        v.setLayoutParams(new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, dp(0.6f))));
        return v;
    }

    private TextView hintRow(String text) {
        TextView t = new TextView(act);
        t.setText(text);
        t.setTextSize(12f);
        t.setTextColor(Theme.text3());
        t.setPadding(dp(22), dp(8), dp(22), dp(8));
        t.setLineSpacing(dp(2), 1f);
        return t;
    }

    /** 通用行：图标 + 标题(+副标题) + 右侧文本/自定义 View + 箭头。 */
    private View simpleRow(String icon, String titleText, TextView customValue, String rightText,
                           View.OnClickListener click, boolean checkIcon) {
        LinearLayout row = new LinearLayout(act);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(16), dp(14), dp(16), dp(14));
        if (icon != null) {
            TextView ic = new TextView(act);
            ic.setText(icon);
            ic.setTextSize(12f);
            ic.setGravity(Gravity.CENTER);
            ic.setTextColor(checkIcon ? 0xFFFFFFFF : Theme.text());
            GradientDrawable gd = new GradientDrawable();
            gd.setShape(GradientDrawable.OVAL);
            gd.setColor(iconColor(icon));
            ic.setBackground(gd);
            LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(dp(30), dp(30));
            ilp.rightMargin = dp(12);
            row.addView(ic, ilp);
        }
        LinearLayout col = new LinearLayout(act);
        col.setOrientation(LinearLayout.VERTICAL);
        TextView tv = new TextView(act);
        tv.setText(titleText);
        tv.setTextSize(15f);
        tv.setTextColor(Theme.text());
        col.addView(tv);
        if (customValue != null) col.addView(customValue);
        row.addView(col, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        if (rightText != null) {
            TextView r = new TextView(act);
            r.setText(rightText);
            r.setTextSize(13.5f);
            r.setTextColor(Theme.text2());
            row.addView(r);
        }
        if (click != null) {
            TextView arrow = new TextView(act);
            arrow.setText("›");
            arrow.setTextSize(20);
            arrow.setTextColor(Theme.text3());
            arrow.setPadding(dp(8), 0, 0, 0);
            row.addView(arrow);
            row.setOnClickListener(click);
            row.setBackground(pbg());
        }
        return row;
    }

    /** 带副标题的操作行（图标圆点 + 标题 + 副标题）。 */
    private View rowWithSub(String icon, String titleText, String sub, View.OnClickListener click) {
        LinearLayout row = new LinearLayout(act);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(16), dp(14), dp(16), dp(14));
        TextView ic = new TextView(act);
        ic.setText(icon);
        ic.setTextSize(14f);
        ic.setGravity(Gravity.CENTER);
        ic.setTextColor(Theme.text());
        GradientDrawable gd = new GradientDrawable();
        gd.setShape(GradientDrawable.OVAL);
        gd.setColor(0x00000000);
        ic.setBackground(gd);
        LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(dp(30), dp(30));
        ilp.rightMargin = dp(12);
        row.addView(ic, ilp);
        LinearLayout col = new LinearLayout(act);
        col.setOrientation(LinearLayout.VERTICAL);
        TextView tv = new TextView(act);
        tv.setText(titleText);
        tv.setTextSize(15f);
        tv.setTextColor(Theme.text());
        col.addView(tv);
        TextView st = new TextView(act);
        st.setText(sub);
        st.setTextSize(12.5f);
        st.setTextColor(Theme.text2());
        col.addView(st);
        row.addView(col, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        row.setOnClickListener(click);
        row.setBackground(pbg());
        return row;
    }

    private View wideRow(String title, String sub) {
        LinearLayout row = new LinearLayout(act);
        row.setOrientation(LinearLayout.VERTICAL);
        row.setPadding(dp(16), dp(12), dp(16), dp(12));
        TextView t = new TextView(act);
        t.setText(title);
        t.setTextSize(15f);
        t.setTextColor(Theme.text());
        row.addView(t);
        TextView s = new TextView(act);
        s.setText(sub);
        s.setTextSize(12.5f);
        s.setTextColor(Theme.text2());
        s.setPadding(0, dp(3), 0, 0);
        row.addView(s);
        return row;
    }

    private View switchRow(String title, boolean checked, View.OnClickListener click) {
        LinearLayout row = new LinearLayout(act);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(16), dp(10), dp(16), dp(10));
        TextView t = new TextView(act);
        t.setText(title);
        t.setTextSize(15f);
        t.setTextColor(Theme.text());
        row.addView(t, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView knob = new TextView(act);
        knob.setText(checked ? "●" : "○");
        knob.setTextSize(18f);
        knob.setTextColor(checked ? Theme.primary() : Theme.text3());
        row.addView(knob);
        row.setOnClickListener(click);
        return row;
    }

    private int iconColor(String icon) {
        if ("⚡".equals(icon)) return 0xFFFF9F1C;
        if ("▲".equals(icon)) return 0xFF3B82F6;
        if ("py".equals(icon)) return 0xFF22C55E;
        if ("JS".equals(icon)) return 0xFFEF4444;
        if ("↻".equals(icon)) return 0xFF64748B;
        if ("⬇".equals(icon)) return 0xFF64748B;
        if ("✓".equals(icon)) return 0xFF3B82F6;
        if ("📁".equals(icon)) return 0x00000000;
        if ("📄".equals(icon)) return 0x00000000;
        return 0xFF3B82F6;
    }

    private static String fmtSize(long b) {
        if (b < 1024) return b + " B";
        if (b < 1024L * 1024) return String.format(java.util.Locale.US, "%.2f KB", b / 1024.0);
        if (b < 1024L * 1024 * 1024) return String.format(java.util.Locale.US, "%.2f MB", b / 1048576.0);
        return String.format(java.util.Locale.US, "%.2f GB", b / 1073741824.0);
    }

    private static long dirSize(File d) {
        try {
            if (d == null || !d.exists()) return 0;
            if (d.isFile()) return d.length();
            long sum = 0;
            File[] arr = d.listFiles();
            if (arr != null) for (File f : arr) sum += dirSize(f);
            return sum;
        } catch (Throwable t) { return 0; }
    }
}
