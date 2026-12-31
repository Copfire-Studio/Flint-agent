package com.copfire.flint.ui;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.view.View;

/** 显示/隐藏密钥图标：24 网格细线绘制，与应用其它图标风格一致。 */
public final class EyeIcon extends View {
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path path = new Path();
    private boolean open = false;

    public EyeIcon(Context ctx) {
        super(ctx);
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeCap(Paint.Cap.ROUND);
        paint.setStrokeJoin(Paint.Join.ROUND);
        setClickable(true);
        setPadding(0, 0, 0, 0);
    }

    public void setOpen(boolean open) {
        if (this.open == open) return;
        this.open = open;
        invalidate();
    }

    public boolean isOpen() { return open; }

    @Override
    protected void onMeasure(int wSpec, int hSpec) {
        int s = Math.round(getResources().getDisplayMetrics().density * 24);
        setMeasuredDimension(s, s);
    }

    @Override
    protected void onDraw(Canvas c) {
        float w = getWidth(), h = getHeight();
        float s = Math.min(w, h) / 24f;
        paint.setStrokeWidth(1.55f); // 24 网格线宽，随画布缩放
        paint.setColor(open ? Theme.link() : Theme.caption());
        c.save();
        c.translate((w - 24 * s) / 2f, (h - 24 * s) / 2f);
        c.scale(s, s);
        // 眼眶（lucide eye）
        path.reset();
        path.moveTo(2f, 12f);
        path.cubicTo(4.5f, 7.5f, 8f, 5.5f, 12f, 5.5f);
        path.cubicTo(16f, 5.5f, 19.5f, 7.5f, 22f, 12f);
        path.cubicTo(19.5f, 16.5f, 16f, 18.5f, 12f, 18.5f);
        path.cubicTo(8f, 18.5f, 4.5f, 16.5f, 2f, 12f);
        path.close();
        c.drawPath(path, paint);
        if (open) {
            c.drawCircle(12f, 12f, 2.9f, paint);
        } else {
            // 斜线表示当前隐藏
            c.drawLine(4f, 20f, 20f, 4f, paint);
        }
        c.restore();
    }
}
