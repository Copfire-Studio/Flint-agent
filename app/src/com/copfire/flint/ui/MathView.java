package com.copfire.flint.ui;

import android.content.Context;
import android.graphics.Canvas;
import android.util.TypedValue;
import android.view.View;

/**
 * 行间公式视图：纯 Canvas 自绘 MathTex 布局树，居中显示；
 * 公式过宽时由 Md 放在 HorizontalScrollView 里横向滚动。
 */
public final class MathView extends View {
    private MathTex.Node root;
    private float padX, padY;
    private String tex = "";

    /** 原始 TeX 源码（选择文本/复制时用）。 */
    public String getTex() { return tex; }

    public MathView(Context c) {
        super(c);
    }

    /** 设置公式；解析失败返回 false（调用方回退为普通文本）。 */
    public boolean setFormula(String tex, float sizeSp) {
        this.tex = tex == null ? "" : tex;
        float px = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, sizeSp,
                getResources().getDisplayMetrics());
        root = MathTex.parse(tex, px, Theme.text(), true);
        if (root == null) return false;
        padX = px * 0.35f;
        padY = px * 0.50f;
        setPadding((int) Math.ceil(padX), (int) Math.ceil(padY),
                (int) Math.ceil(padX), (int) Math.ceil(padY));
        requestLayout();
        invalidate();
        return true;
    }

    @Override
    protected void onMeasure(int widthSpec, int heightSpec) {
        if (root == null) {
            super.onMeasure(widthSpec, heightSpec);
            return;
        }
        int w = (int) Math.ceil(root.w + padX * 2f);
        int h = (int) Math.ceil(root.h + root.d + padY * 2f);
        setMeasuredDimension(resolveSize(w, widthSpec), resolveSize(h, heightSpec));
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        if (root == null) return;
        float x = getPaddingLeft();
        int avail = getWidth() - getPaddingLeft() - getPaddingRight();
        if (root.w < avail) x += (avail - root.w) / 2f;
        float y = getPaddingTop() + root.h;
        root.draw(canvas, x, y);
    }
}
