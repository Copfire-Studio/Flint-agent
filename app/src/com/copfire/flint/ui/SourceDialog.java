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
import android.widget.TextView;

/** 主题风格的下载源选择弹窗（GitHub / Gitee）。 */
public final class SourceDialog {
    public interface Pick { void onPick(String source); }

    private SourceDialog() {}

    public static void show(final Activity act, String title, final boolean firstTime, final Pick pick) {
        Theme.init(act);
        final Dialog d = new Dialog(act);
        d.requestWindowFeature(Window.FEATURE_NO_TITLE);
        final int dp = Theme.dp(act, 1);

        LinearLayout box = new LinearLayout(act);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(Theme.dp(act, 20), Theme.dp(act, 18), Theme.dp(act, 20), Theme.dp(act, 10));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Theme.panel());
        bg.setCornerRadius(Theme.dp(act, Theme.R_XL));
        box.setBackground(bg);

        TextView tvTitle = new TextView(act);
        tvTitle.setText(title);
        tvTitle.setTextSize(17f);
        tvTitle.setTypeface(null, android.graphics.Typeface.BOLD);
        tvTitle.setTextColor(Theme.text());
        box.addView(tvTitle);

        String[] keys = {"github", "gitee"};
        String[] names = {"GitHub", "Gitee"};
        String[] subs = {Tr.s("从 GitHub 下载"), Tr.s("从 Gitee 下载")};
        for (int i = 0; i < 2; i++) {
            final String key = keys[i];
            LinearLayout row = new LinearLayout(act);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(Theme.dp(act, 4), Theme.dp(act, 14), Theme.dp(act, 4), Theme.dp(act, 14));
            GradientDrawable circle = new GradientDrawable();
            circle.setShape(GradientDrawable.OVAL);
            circle.setColor(i == 0 ? 0xFF6E7B8B : 0xFFE5484D);
            View dot = new View(act);
            dot.setBackground(circle);
            LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(Theme.dp(act, 28), Theme.dp(act, 28));
            dlp.rightMargin = Theme.dp(act, 12);
            row.addView(dot, dlp);
            LinearLayout col = new LinearLayout(act);
            col.setOrientation(LinearLayout.VERTICAL);
            TextView n = new TextView(act);
            n.setText(names[i]);
            n.setTextSize(15f);
            n.setTextColor(Theme.text());
            col.addView(n);
            TextView s = new TextView(act);
            s.setText(subs[i]);
            s.setTextSize(12.5f);
            s.setTextColor(Theme.text2());
            col.addView(s);
            row.addView(col, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            row.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) {
                    d.dismiss();
                    if (pick != null) pick.onPick(key);
                }
            });
            box.addView(row);
        }

        if (!firstTime) {
            TextView cancel = new TextView(act);
            cancel.setText(Tr.s("取消"));
            cancel.setTextSize(14f);
            cancel.setTextColor(Theme.text2());
            cancel.setGravity(Gravity.CENTER);
            cancel.setPadding(0, Theme.dp(act, 12), 0, Theme.dp(act, 6));
            cancel.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) { d.dismiss(); }
            });
            box.addView(cancel);
        }

        d.setContentView(box);
        d.setCancelable(!firstTime);
        Window w = d.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new ColorDrawable(0));
            android.util.DisplayMetrics dm = act.getResources().getDisplayMetrics();
            w.setLayout((int) (dm.widthPixels * 0.86f), ViewGroup.LayoutParams.WRAP_CONTENT);
        }
        d.show();
    }
}
