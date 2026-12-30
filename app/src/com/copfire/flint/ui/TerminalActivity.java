package com.copfire.flint.ui;

import android.app.Activity;
import android.os.Bundle;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import com.copfire.flint.tools.ShellEngine;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 终端：应用内集成的 Termux 风格终端。
 *
 * <p>优先使用随包带的 busybox（ash + wget/tar/unzip/awk/vi 等 300 多个 applet），
 * 没有时退回系统 /system/bin/sh。会话是持久的：同一个 shell 进程，cd、export 都会保留。
 */
public final class TerminalActivity extends Activity {

    private TextView out;
    private ScrollView scroll;
    private EditText input;
    private TextView status;
    private volatile boolean running;
    private volatile boolean sessionAlive;

    private Process proc;
    private OutputStream stdin;
    private final StringBuilder pending = new StringBuilder();
    private static final Pattern DONE = Pattern.compile("__DSH_DONE__(\\d+)__");

    private final ArrayList<String> history = new ArrayList<String>();
    private int histPos = -1;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        requestWindowFeature(android.view.Window.FEATURE_NO_TITLE);
        android.app.ActionBar ab = getActionBar();
        if (ab != null) ab.hide();
        Theme.init(this);
        Theme.applySystemBars(this);
        getWindow().setBackgroundDrawable(
                new android.graphics.drawable.ColorDrawable(Theme.bg()));
        setContentView(build());
        startSession();
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        stopSession();
    }

    private View build() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Theme.bg());
        root.addView(Ui.topBar(this, Tr.s("终端")));

        LinearLayout tools = new LinearLayout(this);
        tools.setOrientation(LinearLayout.HORIZONTAL);
        tools.setGravity(Gravity.CENTER_VERTICAL);
        tools.setPadding(Theme.dp(this, 14), 0, Theme.dp(this, 14), Theme.dp(this, 4));

        status = new TextView(this);
        status.setTextSize(11);
        status.setTextColor(Theme.caption());
        tools.addView(status, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        tools.addView(btn(Tr.s("设置"), new View.OnClickListener() {
            public void onClick(View v) {
                TerminalPanel.show(TerminalActivity.this, new Runnable() {
                    public void run() {
                        stopSession();
                        print(Tr.s("\n—— 会话已重置 ——\n"));
                        startSession();
                    }
                });
            }
        }));
        tools.addView(btn(Tr.s("清屏"), new View.OnClickListener() {
            public void onClick(View v) { out.setText(""); }
        }));
        tools.addView(btn(Tr.s("重置"), new View.OnClickListener() {
            public void onClick(View v) {
                stopSession();
                print(Tr.s("\n—— 会话已重置 ——\n"));
                startSession();
            }
        }));
        tools.addView(btn("↑", new View.OnClickListener() {
            public void onClick(View v) { historyMove(-1); }
        }));
        tools.addView(btn("↓", new View.OnClickListener() {
            public void onClick(View v) { historyMove(1); }
        }));
        root.addView(tools);

        scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        out = new TextView(this);
        out.setTextSize(11.5f);
        out.setTextColor(Theme.text2());
        out.setTypeface(android.graphics.Typeface.MONOSPACE);
        out.setTextIsSelectable(true);
        out.setPadding(Theme.dp(this, 14), Theme.dp(this, 8),
                Theme.dp(this, 14), Theme.dp(this, 8));
        scroll.addView(out);
        root.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(Theme.dp(this, 12), Theme.dp(this, 6),
                Theme.dp(this, 12), Theme.dp(this, 12));

        input = new EditText(this);
        input.setSingleLine(true);
        input.setTextSize(13);
        input.setTypeface(android.graphics.Typeface.MONOSPACE);
        input.setTextColor(Theme.text());
        input.setHintTextColor(Theme.caption());
        input.setHint("ls /sdcard");
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        input.setPadding(Theme.dp(this, 12), Theme.dp(this, 10),
                Theme.dp(this, 12), Theme.dp(this, 10));
        input.setBackground(Theme.round(Theme.surface2(), 12, this));
        bar.addView(input, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView go = new TextView(this);
        go.setText(Tr.s("运行"));
        go.setTextSize(13);
        go.setTextColor(Theme.onPrimary());
        go.setPadding(Theme.dp(this, 18), Theme.dp(this, 10),
                Theme.dp(this, 18), Theme.dp(this, 10));
        go.setBackground(Theme.round(Theme.primary(), 12, this));
        LinearLayout.LayoutParams glp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        glp.setMargins(Theme.dp(this, 8), 0, 0, 0);
        go.setLayoutParams(glp);
        go.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { submit(); }
        });
        bar.addView(go);

        root.addView(bar);
        return root;
    }

    private TextView btn(String label, View.OnClickListener l) {
        TextView t = new TextView(this);
        t.setText(label);
        t.setTextSize(12);
        t.setTextColor(Theme.link());
        t.setPadding(Theme.dp(this, 10), Theme.dp(this, 4), Theme.dp(this, 4), Theme.dp(this, 4));
        t.setOnClickListener(l);
        return t;
    }

    // ------------------------------------------------------------ 会话

    private boolean preparing;

    /** 终端底层固定为 Linux rootfs（Alpine + proot）；没准备好时先解压再启动。 */
    private void startSession() {
        if (!ShellEngine.useAlpine(this)) {
            if (preparing) return;
            preparing = true;
            status.setText(Tr.s("正在准备 Linux rootfs…"));
            print(Tr.s("首次使用需要解压 Linux rootfs（Alpine），请稍候…\n"));
            new Thread(new Runnable() {
                public void run() {
                    ShellEngine.prepareAlpine(TerminalActivity.this);
                    preparing = false;
                    runOnUiThread(new Runnable() {
                        public void run() {
                            if (ShellEngine.useAlpine(TerminalActivity.this)) {
                                out.setText("");
                                startSession();
                            } else {
                                status.setText(Tr.s("Linux rootfs 不可用"));
                                print(Tr.s("Linux rootfs 准备失败：") + ShellEngine.alpineError()
                                        + "\n" + Tr.s("请点上方「设置」→ 重置 Rootfs 重试。\n"));
                            }
                        }
                    });
                }
            }, "alpine-prepare").start();
            return;
        }
        try {
            ProcessBuilder pb = new ProcessBuilder(ShellEngine.shellCommand(this));
            ShellEngine.applyEnv(this, pb);
            pb.redirectErrorStream(true);
            proc = pb.start();
            stdin = proc.getOutputStream();
            sessionAlive = true;
            running = false;
            pending.setLength(0);
            status.setText(Tr.s("Linux rootfs（Alpine）"));
            print(Tr.s("已启动 Linux rootfs 终端（Alpine / proot）：有 apk / apk add 装包，/root 为工作目录。\n"));
            Thread reader = new Thread(new Runnable() {
                public void run() { readLoop(); }
            }, "term-reader");
            reader.start();
        } catch (Throwable t) {
            sessionAlive = false;
            status.setText(Tr.s("启动失败"));
            print(Tr.s("无法启动终端：") + t + "\n");
        }
    }

    private void stopSession() {
        sessionAlive = false;
        try { if (stdin != null) stdin.close(); } catch (Throwable ignored) {}
        try { if (proc != null) proc.destroy(); } catch (Throwable ignored) {}
        proc = null;
        stdin = null;
    }

    private void readLoop() {
        final BufferedReader r;
        try {
            r = new BufferedReader(new InputStreamReader(proc.getInputStream(), "UTF-8"));
        } catch (Throwable t) {
            return;
        }
        try {
            char[] buf = new char[2048];
            int n;
            while ((n = r.read(buf)) > 0) {
                String chunk = new String(buf, 0, n);
                synchronized (pending) { pending.append(chunk); }
                flushPending();
            }
        } catch (Throwable ignored) {}
        if (sessionAlive) {
            runOnUiThread(new Runnable() {
                public void run() {
                    print(Tr.s("\n—— 会话已结束 ——\n"));
                    status.setText(Tr.s("会话已结束"));
                }
            });
        }
    }

    private void flushPending() {
        while (true) {
            String s;
            synchronized (pending) { s = pending.toString(); }
            Matcher m = DONE.matcher(s);
            if (!m.find()) {
                // 没有结束标记：把已经完整的行先打出来
                int nl = s.lastIndexOf('\n');
                if (nl > 0) {
                    final String done = clean(s.substring(0, nl + 1));
                    synchronized (pending) { pending.delete(0, nl + 1); }
                    if (done.trim().length() > 0) {
                        runOnUiThread(new Runnable() {
                            public void run() { append(done); }
                        });
                    }
                }
                return;
            }
            String before = clean(s.substring(0, m.start()));
            final String code = m.group(1);
            int after = m.end();
            if (after < s.length() && s.charAt(after) == '\n') after++;
            synchronized (pending) { pending.delete(0, after); }
            runOnUiThread(new Runnable() {
                public void run() {
                    if (before.trim().length() > 0) append(before.endsWith("\n") ? before : before + "\n");
                    append("[exit " + code + "]\n");
                    running = false;
                }
            });
        }
    }

    private static String clean(String s) {
        if (s == null) return "";
        // 去掉 ANSI 转义序列（颜色/光标控制）
        return s.replaceAll("\u001b\\[[0-9;?]*[A-Za-z]", "").replace("\r", "");
    }

    private void writeLine(String line) throws Exception {
        stdin.write((line + "\n").getBytes("UTF-8"));
        stdin.flush();
    }

    private void submit() {
        final String cmd = input.getText().toString().trim();
        if (cmd.length() == 0) return;
        input.setText("");
        if (!sessionAlive) startSession();
        if (!sessionAlive) return;
        history.add(cmd);
        histPos = history.size();
        print("$ " + cmd + "\n");
        running = true;
        new Thread(new Runnable() {
            public void run() {
                try {
                    writeLine(cmd);
                    writeLine("printf '\\n__DSH_DONE__%d__\\n' $?");
                } catch (Throwable t) {
                    running = false;
                    runOnUiThread(new Runnable() {
                        public void run() { print(Tr.s("写入失败：") + Tr.s("会话已断开\n")); }
                    });
                }
            }
        }, "term-write").start();
    }

    private void historyMove(int dir) {
        if (history.isEmpty()) return;
        histPos += dir;
        if (histPos < 0) histPos = 0;
        if (histPos > history.size()) histPos = history.size();
        input.setText(histPos >= history.size() ? "" : history.get(histPos));
        input.setSelection(input.getText().length());
    }

    private void print(String text) { append(text); }

    private void append(String text) {
        out.append(text);
        scroll.post(new Runnable() {
            public void run() { scroll.fullScroll(View.FOCUS_DOWN); }
        });
    }
}
