package com.copfire.flint.ui;

import android.app.Activity;
import android.app.Dialog;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.List;

/** QQ 机器人模型选择弹窗：从当前接口的模型缓存读取，支持刷新。 */
public final class QqModelDialog {
    private QqModelDialog() {}

    public static void show(final Activity act, final Runnable onChanged) {
        Theme.init(act);
        final Dialog d = new Dialog(act);
        d.requestWindowFeature(Window.FEATURE_NO_TITLE);
        final LinearLayout box = new LinearLayout(act);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(Theme.dp(act, 20), Theme.dp(act, 18), Theme.dp(act, 20), Theme.dp(act, 12));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Theme.panel());
        bg.setCornerRadius(Theme.dp(act, Theme.R_XL));
        box.setBackground(bg);

        TextView title = new TextView(act);
        title.setText(Tr.s("选择模型"));
        title.setTextSize(17f);
        title.setTypeface(null, android.graphics.Typeface.BOLD);
        title.setTextColor(Theme.text());
        box.addView(title);

        final LinearLayout list = new LinearLayout(act);
        list.setOrientation(LinearLayout.VERTICAL);
        ScrollView sv = new ScrollView(act);
        sv.setVerticalScrollBarEnabled(false);
        sv.addView(list);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Theme.dp(act, 420));
        slp.topMargin = Theme.dp(act, 10);
        box.addView(sv, slp);

        final Runnable[] fill = new Runnable[1];
        fill[0] = new Runnable() {
            public void run() {
                list.removeAllViews();
                com.copfire.flint.kernel.SessionStore st = new com.copfire.flint.kernel.SessionStore(act);
                String base = st.activeBase();
                List<String> models = com.copfire.flint.kernel.ModelCache.get(act, base);
                final String cur = com.copfire.flint.kernel.QqConfig.model(act);
                if (models.isEmpty()) {
                    TextView hint = new TextView(act);
                    hint.setText(Tr.s("尚未读取到模型"));
                    hint.setTextSize(14f);
                    hint.setTextColor(Theme.text3());
                    hint.setPadding(0, Theme.dp(act, 12), 0, Theme.dp(act, 12));
                    list.addView(hint);
                } else {
                    for (String m : models) {
                        final String mm = m;
                        LinearLayout row = new LinearLayout(act);
                        row.setOrientation(LinearLayout.HORIZONTAL);
                        row.setGravity(Gravity.CENTER_VERTICAL);
                        row.setPadding(Theme.dp(act, 4), Theme.dp(act, 12), Theme.dp(act, 4), Theme.dp(act, 12));
                        View radio = new View(act);
                        GradientDrawable gd = new GradientDrawable();
                        gd.setShape(GradientDrawable.OVAL);
                        if (mm.equals(cur)) gd.setColor(Theme.primary());
                        else { gd.setColor(0x00000000); gd.setStroke(Theme.dp(act, 1.5f), Theme.text3()); }
                        radio.setBackground(gd);
                        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(Theme.dp(act, 18), Theme.dp(act, 18));
                        rlp.rightMargin = Theme.dp(act, 12);
                        row.addView(radio, rlp);
                        TextView name = new TextView(act);
                        name.setText(mm);
                        name.setTextSize(15f);
                        name.setTextColor(Theme.text());
                        row.addView(name, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
                        row.setOnClickListener(new View.OnClickListener() {
                            public void onClick(View v) {
                                com.copfire.flint.kernel.QqConfig.setModel(act, mm);
                                d.dismiss();
                                if (onChanged != null) onChanged.run();
                            }
                        });
                        list.addView(row);
                    }
                }
            }
        };
        fill[0].run();

        // 刷新 / 取消
        LinearLayout bar = new LinearLayout(act);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.END);
        bar.setPadding(0, Theme.dp(act, 8), 0, 0);
        TextView refresh = new TextView(act);
        refresh.setText(Tr.s("重新读取模型列表"));
        refresh.setTextSize(14f);
        refresh.setTextColor(Theme.link());
        refresh.setPadding(Theme.dp(act, 10), Theme.dp(act, 8), Theme.dp(act, 10), Theme.dp(act, 8));
        refresh.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                final com.copfire.flint.kernel.SessionStore st = new com.copfire.flint.kernel.SessionStore(act);
                final String base = st.activeBase(), key = st.activeKey();
                Snack.show(act, Tr.s("正在读取模型列表…"));
                new Thread(new Runnable() {
                    public void run() {
                        try {
                            List<String> ms = com.copfire.flint.llm.LlmClient.fetchModels(base, key);
                            com.copfire.flint.kernel.ModelCache.put(act, base, ms);
                        } catch (Throwable ignored) {}
                        act.runOnUiThread(new Runnable() {
                            public void run() { fill[0].run(); }
                        });
                    }
                }, "qq-models").start();
            }
        });
        bar.addView(refresh);
        TextView cancel = new TextView(act);
        cancel.setText(Tr.s("取消"));
        cancel.setTextSize(14f);
        cancel.setTextColor(Theme.text2());
        cancel.setPadding(Theme.dp(act, 10), Theme.dp(act, 8), Theme.dp(act, 10), Theme.dp(act, 8));
        cancel.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { d.dismiss(); }
        });
        bar.addView(cancel);
        box.addView(bar);

        d.setContentView(box);
        Window w = d.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new ColorDrawable(0));
            android.util.DisplayMetrics dm = act.getResources().getDisplayMetrics();
            w.setLayout((int) (dm.widthPixels * 0.86f), ViewGroup.LayoutParams.WRAP_CONTENT);
        }
        d.show();
    }
}
