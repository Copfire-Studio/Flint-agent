package com.copfire.flint.ui;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.view.View;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.TextView;

/** 代码块卡片：语言标签 + 复制 / 全屏两个图标 + 细分隔线 + 语法高亮代码。 */
public final class CodeBlockView {
    private CodeBlockView() {}

    private static final int MATCH = LinearLayout.LayoutParams.MATCH_PARENT;
    private static final int WRAP = LinearLayout.LayoutParams.WRAP_CONTENT;

    public static View create(final Context ctx, String rawLang, String code) {
        final String lang = CodeHighlight.detect(rawLang, code);
        final String text = code == null ? "" : code.replace("\r\n", "\n");

        LinearLayout card = new LinearLayout(ctx);
        card.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Theme.surface2());
        bg.setCornerRadius(Theme.dp(ctx, Theme.R_XL));
        card.setBackground(bg);
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(MATCH, WRAP);
        clp.topMargin = Theme.dp(ctx, 8);
        clp.bottomMargin = Theme.dp(ctx, 8);
        card.setLayoutParams(clp);

        // 顶栏：语言名 + 复制 + 全屏
        LinearLayout head = new LinearLayout(ctx);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        int hpad = Theme.dp(ctx, 14);
        head.setPadding(hpad, Theme.dp(ctx, 4), Theme.dp(ctx, 6), Theme.dp(ctx, 4));
        TextView label = new TextView(ctx);
        label.setText(lang);
        label.setTextSize(13f);
        label.setTextColor(Theme.text2());
        head.addView(label, new LinearLayout.LayoutParams(0, WRAP, 1f));

        View copyBtn = iconBtn(ctx, Glyph.COPY, Tr.s("复制代码"), new View.OnClickListener() {
            public void onClick(View v) { copy(ctx, text); }
        });
        head.addView(copyBtn);
        View fullBtn = iconBtn(ctx, Glyph.EXPAND, Tr.s("全屏查看"), new View.OnClickListener() {
            public void onClick(View v) { fullscreen(ctx, lang, text); }
        });
        head.addView(fullBtn);
        card.addView(head);

        View div = new View(ctx);
        div.setBackgroundColor(Theme.border());
        card.addView(div, new LinearLayout.LayoutParams(MATCH, Math.max(1, Theme.dp(ctx, 0.6f))));

        // 代码正文（不能设为可选/可点击，否则长按事件会被它吃掉，没法触发消息长按菜单）
        TextView tv = new TextView(ctx);
        tv.setText(CodeHighlight.highlight(text, lang));
        tv.setTextSize(13f);
        tv.setTypeface(Typeface.MONOSPACE);
        tv.setTextColor(Theme.text());
        tv.setLineSpacing(Theme.dp(ctx, 5), 1f);
        tv.setHorizontallyScrolling(true);
        tv.setIncludeFontPadding(false);
        tv.setPadding(hpad, Theme.dp(ctx, 12), hpad, Theme.dp(ctx, 14));
        HorizontalScrollView hs = new HorizontalScrollView(ctx);
        hs.setHorizontalScrollBarEnabled(false);
        hs.addView(tv, new HorizontalScrollView.LayoutParams(WRAP, WRAP));
        card.addView(hs, new LinearLayout.LayoutParams(MATCH, WRAP));
        return card;
    }

    private static View iconBtn(Context ctx, int type, String desc, View.OnClickListener click) {
        Glyph g = new Glyph(ctx, type, Theme.text2());
        g.setContentDescription(desc);
        g.setOnClickListener(click);
        int size = Theme.dp(ctx, 36);
        g.setLayoutParams(new LinearLayout.LayoutParams(size, size));
        int pad = Theme.dp(ctx, 9);
        g.setPadding(pad, pad, pad, pad);
        return g;
    }

    private static void copy(Context ctx, String text) {
        try {
            ClipboardManager cm = (ClipboardManager) ctx.getSystemService(Context.CLIPBOARD_SERVICE);
            cm.setPrimaryClip(ClipData.newPlainText("code", text));
            Snack.show(ctx, Tr.s("已复制"));
        } catch (Throwable ignored) {}
    }
    /** 自绘小图标：0 复制、1 全屏/展开、2 返回。坐标按 24×24 设计稿，描边也是设计稿单位。 */
    static final class Glyph extends View {
        static final int COPY = 0, EXPAND = 1, BACK = 2;
        private final int type;
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path path = new Path();

        Glyph(Context ctx, int type, int color) {
            super(ctx);
            this.type = type;
            p.setColor(color);
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(1.55f); // 24 网格里的线宽，随画布一起缩放，避免放大后变粗
            p.setStrokeCap(Paint.Cap.ROUND);
            p.setStrokeJoin(Paint.Join.ROUND);
        }

        @Override
        protected void onDraw(Canvas c) {
            super.onDraw(c);
            float left = getPaddingLeft(), top = getPaddingTop();
            float w = getWidth() - getPaddingLeft() - getPaddingRight();
            float h = getHeight() - getPaddingTop() - getPaddingBottom();
            float s = Math.min(w, h) / 24f;
            c.save();
            c.translate(left + (w - 24 * s) / 2f, top + (h - 24 * s) / 2f);
            c.scale(s, s);
            path.reset();
            if (type == COPY) {
                // 前：完整的圆角方框；后：左上角开口轮廓（lucide copy 的造型）
                c.drawRoundRect(new android.graphics.RectF(8f, 8f, 21f, 21f), 3.2f, 3.2f, p);
                path.moveTo(4f, 16f);
                path.cubicTo(2.9f, 16f, 2f, 15.1f, 2f, 14f);
                path.lineTo(2f, 4f);
                path.cubicTo(2f, 2.9f, 2.9f, 2f, 4f, 2f);
                path.lineTo(14f, 2f);
                path.cubicTo(15.1f, 2f, 16f, 2.9f, 16f, 4f);
                c.drawPath(path, p);
            } else if (type == EXPAND) {
                // 右上、左下两枚对角箭头（lucide maximize-2）
                c.drawLine(15f, 3.5f, 20.5f, 3.5f, p);
                c.drawLine(20.5f, 3.5f, 20.5f, 9f, p);
                c.drawLine(20.5f, 3.5f, 14f, 10f, p);
                c.drawLine(9f, 20.5f, 3.5f, 20.5f, p);
                c.drawLine(3.5f, 20.5f, 3.5f, 15f, p);
                c.drawLine(3.5f, 20.5f, 10f, 14f, p);
            } else {
                path.moveTo(14.5f, 5f);
                path.lineTo(7.5f, 12f);
                path.lineTo(14.5f, 19f);
                c.drawPath(path, p);
            }
            c.restore();
        }
    }
    /** 全屏查看代码：左上返回、右上复制、行号 + 语法高亮代码，可滚动可选择。 */
    private static void fullscreen(final Context ctx, String lang, final String code) {
        final android.app.Dialog d = new android.app.Dialog(ctx);
        d.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE);
        LinearLayout root = new LinearLayout(ctx);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Theme.bg());

        LinearLayout bar = new LinearLayout(ctx);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        int pad = Theme.dp(ctx, 10);
        bar.setPadding(pad, pad, pad, pad);
        bar.setBackgroundColor(Theme.surface());
        Glyph back = new Glyph(ctx, Glyph.BACK, Theme.text());
        int bs = Theme.dp(ctx, 40);
        back.setLayoutParams(new LinearLayout.LayoutParams(bs, bs));
        int bp = Theme.dp(ctx, 9);
        back.setPadding(bp, bp, bp, bp);
        GradientDrawable circle = new GradientDrawable();
        circle.setShape(GradientDrawable.OVAL);
        circle.setColor(Theme.surface2());
        back.setBackground(circle);
        back.setContentDescription(Tr.s("关闭"));
        back.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { d.dismiss(); }
        });
        bar.addView(back);
        TextView langTv = new TextView(ctx);
        langTv.setText(lang);
        langTv.setTextSize(15f);
        langTv.setTextColor(Theme.text());
        langTv.setPadding(Theme.dp(ctx, 12), 0, 0, 0);
        bar.addView(langTv, new LinearLayout.LayoutParams(0, WRAP, 1f));
        bar.addView(iconBtn(ctx, Glyph.COPY, Tr.s("复制代码"), new View.OnClickListener() {
            public void onClick(View v) { copy(ctx, code); }
        }));
        root.addView(bar, new LinearLayout.LayoutParams(MATCH, WRAP));

        int lines = 1;
        for (int i = 0; i < code.length(); i++) if (code.charAt(i) == '\n') lines++;
        StringBuilder nums = new StringBuilder();
        for (int i = 1; i <= lines; i++) { if (i > 1) nums.append('\n'); nums.append(i); }

        TextView numTv = new TextView(ctx);
        numTv.setText(nums.toString());
        numTv.setTextSize(13.5f);
        numTv.setTextColor(Theme.text3());
        numTv.setTypeface(Typeface.MONOSPACE);
        numTv.setGravity(Gravity.TOP | Gravity.END);
        numTv.setLineSpacing(Theme.dp(ctx, 6), 1f);
        numTv.setIncludeFontPadding(false);
        numTv.setPadding(Theme.dp(ctx, 14), Theme.dp(ctx, 14), Theme.dp(ctx, 10), Theme.dp(ctx, 14));
        final TextView codeTv = new TextView(ctx);
        codeTv.setText(CodeHighlight.highlight(code, lang));
        codeTv.setTextSize(13.5f);
        codeTv.setTypeface(Typeface.MONOSPACE);
        codeTv.setTextColor(Theme.text());
        codeTv.setLineSpacing(Theme.dp(ctx, 6), 1f);
        codeTv.setIncludeFontPadding(false);
        codeTv.setTextIsSelectable(true);
        codeTv.setPadding(Theme.dp(ctx, 4), Theme.dp(ctx, 14), Theme.dp(ctx, 18), Theme.dp(ctx, 14));

        LinearLayout row = new LinearLayout(ctx);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.addView(numTv, new LinearLayout.LayoutParams(WRAP, WRAP));
        row.addView(codeTv, new LinearLayout.LayoutParams(WRAP, WRAP));
        HorizontalScrollView hsv = new HorizontalScrollView(ctx);
        hsv.setHorizontalScrollBarEnabled(false);
        hsv.addView(row, new HorizontalScrollView.LayoutParams(WRAP, WRAP));
        android.widget.ScrollView vsv = new android.widget.ScrollView(ctx);
        vsv.setVerticalScrollBarEnabled(false);
        vsv.addView(hsv, new android.widget.ScrollView.LayoutParams(WRAP, WRAP));
        root.addView(vsv, new LinearLayout.LayoutParams(MATCH, 0, 1f));

        d.setContentView(root);
        android.view.Window w = d.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(Theme.bg()));
        }
        d.setCanceledOnTouchOutside(false);
        d.show();
        if (d.getWindow() != null) {
            d.getWindow().setLayout(android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                    android.view.ViewGroup.LayoutParams.MATCH_PARENT);
        }
    }

}
