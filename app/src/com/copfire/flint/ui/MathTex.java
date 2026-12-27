package com.copfire.flint.ui;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.content.Context;
import android.text.style.ImageSpan;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 纯 Java 的轻量 LaTeX 公式渲染器（Canvas 自绘），不依赖 WebView、不联网。
 *
 * 支持：上下标、分式、根号、希腊字母、常用运算符/箭头、\left \right 括号、
 * 大运算符（求和/积分等，含上下限）、矩阵/对齐/cases 环境、\text、\vec/\bar/\hat/\tilde、
 * 常用函数名与间距命令。解析失败抛异常，由调用方回退原文。
 */
public final class MathTex {
    private MathTex() {}

    public static final int STYLE_UP = Typeface.NORMAL;
    public static final int STYLE_IT = Typeface.ITALIC;
    public static final int STYLE_BOLD = Typeface.BOLD;

    /** 可绘制节点：w 宽、h 基线上方高度、d 基线下方深度（单位 px）。 */
    public static abstract class Node {
        public float w, h, d;
        public abstract void draw(Canvas c, float x, float y);
    }

    static Paint paint(float size, int color, int style) {
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setTypeface(Typeface.create(Typeface.SERIF, style));
        p.setTextSize(size);
        p.setColor(color);
        p.setSubpixelText(true);
        return p;
    }

    static final class Text extends Node {
        final String s;
        final Paint p;
        Text(String s, Paint p) {
            this.s = s; this.p = p;
            w = p.measureText(s);
            Paint.FontMetrics fm = p.getFontMetrics();
            h = -fm.ascent;
            d = fm.descent;
        }
        public void draw(Canvas c, float x, float y) { c.drawText(s, x, y, p); }
    }

    static final class Space extends Node {
        Space(float w) { this.w = w; }
        public void draw(Canvas c, float x, float y) {}
    }

    static final class Pad extends Node {
        final Node n;
        Pad(Node n, float l, float r) { this.n = n; w = l + n.w + r; h = n.h; d = n.d; }
        public void draw(Canvas c, float x, float y) { n.draw(c, x + w - n.w - (w - n.w) / 2f, y); }
    }

    static final class Row extends Node {
        final List<Node> items;
        Row(List<Node> items) {
            this.items = items;
            float tw = 0, th = 0, td = 0;
            for (int i = 0; i < items.size(); i++) {
                Node n = items.get(i);
                tw += n.w; if (n.h > th) th = n.h; if (n.d > td) td = n.d;
            }
            w = tw; h = th; d = td;
        }
        public void draw(Canvas c, float x, float y) {
            for (int i = 0; i < items.size(); i++) {
                Node n = items.get(i);
                n.draw(c, x, y);
                x += n.w;
            }
        }
    }

    static final class Script extends Node {
        final Node base, sup, sub;
        final float shiftSup, shiftSub, gap;
        Script(Node base, Node sup, Node sub, float baseSize) {
            this.base = base; this.sup = sup; this.sub = sub;
            gap = baseSize * 0.04f;
            shiftSup = sup == null ? 0 : Math.max(baseSize * 0.40f, sup.h - baseSize * 0.22f);
            shiftSub = sub == null ? 0 : Math.max(baseSize * 0.16f, sub.h - baseSize * 0.34f);
            float sw = Math.max(sup == null ? 0 : sup.w, sub == null ? 0 : sub.w);
            w = base.w + (sw > 0 ? gap + sw : 0);
            h = base.h; d = base.d;
            if (sup != null && sup.h + shiftSup > h) h = sup.h + shiftSup;
            if (sub != null && sub.d + shiftSub > d) d = sub.d + shiftSub;
        }
        public void draw(Canvas c, float x, float y) {
            base.draw(c, x, y);
            float sx = x + base.w + gap;
            if (sup != null) sup.draw(c, sx, y - shiftSup);
            if (sub != null) sub.draw(c, sx, y + shiftSub);
        }
    }

    static final class Frac extends Node {
        final Node num, den; final float axis, thick, gap, side; final Paint line;
        Frac(Node num, Node den, float size, int color) {
            this.num = num; this.den = den;
            line = paint(Math.max(1f, size * 0.055f), color, STYLE_UP);
            line.setStrokeWidth(Math.max(1f, size * 0.055f));
            thick = Math.max(1f, size * 0.055f);
            gap = size * 0.14f;
            axis = size * 0.27f;
            side = size * 0.10f;
            w = Math.max(num.w, den.w) + 2 * side;
            h = axis + thick / 2f + gap + num.d + num.h;
            d = -axis + thick / 2f + gap + den.h + den.d;
        }
        public void draw(Canvas c, float x, float y) {
            float cx = x + w / 2f;
            float bw = Math.max(num.w, den.w) + side;
            c.drawRect(cx - bw / 2f, y - axis - thick / 2f, cx + bw / 2f, y - axis + thick / 2f, line);
            num.draw(c, cx - num.w / 2f, y - axis - thick / 2f - gap - num.d);
            den.draw(c, cx - den.w / 2f, y - axis + thick / 2f + gap + den.h);
        }
    }

    /** 根号：描边绘制 ✓ 形状并加顶线，内部容纳被开方式。 */
    static final class Sqrt extends Node {
        final Node deg, body; final float size, rw, pad, top, leftW; final Paint line;
        Sqrt(Node deg, Node body, float size, int color) {
            this.deg = deg; this.body = body; this.size = size;
            line = paint(Math.max(1f, size * 0.06f), color, STYLE_UP);
            line.setStyle(Paint.Style.STROKE);
            line.setStrokeWidth(Math.max(1.2f, size * 0.058f));
            line.setStrokeCap(Paint.Cap.ROUND);
            line.setStrokeJoin(Paint.Join.ROUND);
            rw = size * 0.62f;
            pad = size * 0.12f;
            top = size * 0.09f;
            leftW = (deg != null ? deg.w + size * 0.08f : 0) + rw;
            w = leftW + pad + body.w + size * 0.06f;
            h = Math.max(body.h + top + size * 0.03f, deg != null ? deg.h + deg.d : 0);
            d = body.d + size * 0.06f;
        }
        public void draw(Canvas c, float x, float y) {
            float bx = x + (deg != null ? deg.w + size * 0.08f : 0);
            float topY = y - body.h - top - size * 0.03f;
            float botY = y + body.d + size * 0.05f;
            float midY = y - body.h * 0.34f;
            if (deg != null) deg.draw(c, x, y - body.h * 0.46f);
            Path p = new Path();
            p.moveTo(bx, midY - size * 0.02f);
            p.lineTo(bx + rw * 0.24f, midY + size * 0.06f);
            p.lineTo(bx + rw * 0.52f, botY);
            p.lineTo(bx + rw * 0.94f, topY);
            p.lineTo(x + w - size * 0.02f, topY);
            c.drawPath(p, line);
            body.draw(c, bx + rw + pad, y);
        }
    }

    /** 大运算符（求和/积分/乘积等）：limits=true 时上下限放正上方/正下方。 */
    static final class Op extends Node {
        final Node op, limSup, limSub; final boolean limits; final float gap, size;
        Op(Node op, Node limSup, Node limSub, boolean limits, float size) {
            this.op = op; this.limSup = limSup; this.limSub = limSub; this.limits = limits; this.size = size;
            gap = size * 0.10f;
            if (limits) {
                w = Math.max(op.w, Math.max(limSup == null ? 0 : limSup.w, limSub == null ? 0 : limSub.w));
                h = op.h + (limSup != null ? gap + limSup.h + limSup.d : 0);
                d = op.d + (limSub != null ? gap + limSub.h + limSub.d : 0);
            } else {
                float sw = Math.max(limSup == null ? 0 : limSup.w, limSub == null ? 0 : limSub.w);
                w = op.w + (sw > 0 ? size * 0.04f + sw : 0);
                h = op.h; d = op.d;
                if (limSup != null && limSup.h + size * 0.42f > h) h = limSup.h + size * 0.42f;
                if (limSub != null && limSub.d + size * 0.20f > d) d = limSub.d + size * 0.20f;
            }
        }
        public void draw(Canvas c, float x, float y) {
            if (limits) {
                float cx = x + w / 2f;
                float oy = y + ((limSub == null ? 0 : limSub.h + limSub.d + gap)
                        - (limSup == null ? 0 : limSup.h + limSup.d + gap)) / 2f;
                op.draw(c, cx - op.w / 2f, oy);
                if (limSup != null) limSup.draw(c, cx - limSup.w / 2f, oy - op.h - gap - limSup.d);
                if (limSub != null) limSub.draw(c, cx - limSub.w / 2f, oy + op.d + gap + limSub.h);
            } else {
                op.draw(c, x, y);
                float sx = x + op.w + size * 0.04f;
                if (limSup != null) limSup.draw(c, sx, y - Math.max(size * 0.42f, limSup.h - size * 0.20f));
                if (limSub != null) limSub.draw(c, sx, y + Math.max(size * 0.20f, limSub.h - size * 0.30f));
            }
        }
    }

    /** \left ... \right 或矩阵外层括号：把括号按内容高度放大。 */
    /** 括号 / 定界符：()[]|‖ 用矢量描边（粗细统一），花括号等回退为大号字形。 */
    static final class Delim extends Node {
        final Node inner; final String left, right;
        final Paint lp, rp, stroke;
        final float lw, rw2, gap, topExt, botExt, sw;

        Delim(Node inner, String left, String right, float size, int color) {
            this.inner = inner; this.left = left; this.right = right;
            float ext = size * 0.12f;
            topExt = inner.h + ext;
            botExt = inner.d + ext;
            gap = size * 0.07f;
            sw = Math.max(1.4f, size * 0.062f);
            stroke = paint(sw, color, STYLE_UP);
            stroke.setStyle(Paint.Style.STROKE);
            stroke.setStrokeWidth(sw);
            stroke.setStrokeCap(Paint.Cap.ROUND);
            stroke.setStrokeJoin(Paint.Join.ROUND);
            float H = topExt + botExt;
            lw = left == null ? 0 : (isPath(left) ? pathW(left, H, size) : glyphPaint(left, H, size, color).measureText(left));
            rw2 = right == null ? 0 : (isPath(right) ? pathW(right, H, size) : glyphPaint(right, H, size, color).measureText(right));
            lp = (left == null || isPath(left)) ? null : glyphPaint(left, H, size, color);
            rp = (right == null || isPath(right)) ? null : glyphPaint(right, H, size, color);
            w = lw + (left != null ? gap : 0) + inner.w + (right != null ? gap : 0) + rw2;
            h = topExt; d = botExt;
        }
        static boolean isPath(String s) {
            return "(".equals(s) || ")".equals(s) || "[".equals(s) || "]".equals(s) || "|".equals(s) || "‖".equals(s);
        }
        float pathW(String s, float H, float size) {
            if ("|".equals(s) || "‖".equals(s)) return size * 0.24f;
            return Math.max(size * 0.30f, Math.min(size * 0.80f, H * 0.15f)) + sw;
        }
        static Paint glyphPaint(String ch, float dy, float size, int color) {
            if (ch == null) return null;
            Paint probe = paint(100f, color, STYLE_UP);
            android.graphics.Rect b = new android.graphics.Rect();
            probe.getTextBounds(ch, 0, ch.length(), b);
            float gh = Math.max(1f, b.height());
            float f = Math.max(size * 1.05f, (dy + size * 0.10f) * 100f / gh);
            return paint(f, color, STYLE_UP);
        }
        static void drawGlyph(Canvas c, String g, Paint p, float x, float cy) {
            Paint.FontMetrics fm = p.getFontMetrics();
            c.drawText(g, x, cy - (fm.ascent + fm.descent) / 2f, p);
        }
        public void draw(Canvas c, float x, float y) {
            float top = y - topExt, bottom = y + botExt, cy = (top + bottom) / 2f;
            float ix = x;
            if (left != null) {
                if (lp != null) drawGlyph(c, left, lp, x, cy);
                else drawPathDelim(c, left, x, lw, top, bottom);
                ix += lw + gap;
            }
            inner.draw(c, ix, y);
            if (right != null) {
                float rx = ix + inner.w + gap;
                if (rp != null) drawGlyph(c, right, rp, rx, cy);
                else drawPathDelim(c, right, rx, rw2, top, bottom);
            }
        }
        void drawPathDelim(Canvas c, String g, float x, float w, float top, float bottom) {
            float H = bottom - top;
            float pad = sw * 0.4f;
            Path p = new Path();
            if ("(".equals(g)) {
                p.moveTo(x + w - pad, top + pad);
                p.cubicTo(x + w * 0.12f, top + H * 0.20f, x + w * 0.12f, bottom - H * 0.20f, x + w - pad, bottom - pad);
            } else if (")".equals(g)) {
                p.moveTo(x + pad, top + pad);
                p.cubicTo(x + w * 0.88f, top + H * 0.20f, x + w * 0.88f, bottom - H * 0.20f, x + pad, bottom - pad);
            } else if ("[".equals(g)) {
                p.moveTo(x + w - pad, top + pad);
                p.lineTo(x + pad, top + pad);
                p.lineTo(x + pad, bottom - pad);
                p.lineTo(x + w - pad, bottom - pad);
            } else if ("]".equals(g)) {
                p.moveTo(x + pad, top + pad);
                p.lineTo(x + w - pad, top + pad);
                p.lineTo(x + w - pad, bottom - pad);
                p.lineTo(x + pad, bottom - pad);
            } else if ("|".equals(g)) {
                p.moveTo(x + w / 2f, top + pad);
                p.lineTo(x + w / 2f, bottom - pad);
            } else if ("‖".equals(g)) {
                p.moveTo(x + w * 0.28f, top + pad);
                p.lineTo(x + w * 0.28f, bottom - pad);
                p.moveTo(x + w * 0.72f, top + pad);
                p.lineTo(x + w * 0.72f, bottom - pad);
            }
            c.drawPath(p, stroke);
        }
    }

    /** 矩阵 / aligned / cases 的行列表。 */
    static final class Matrix extends Node {
        final List<List<Node>> rows; final float colGap, rowGap; final boolean leftAlign;
        Matrix(List<List<Node>> rows, float size, boolean leftAlign) {
            this.rows = rows; this.leftAlign = leftAlign;
            colGap = size * 0.55f; rowGap = size * 0.30f;
            int cols = 0;
            for (int i = 0; i < rows.size(); i++) cols = Math.max(cols, rows.get(i).size());
            float[] cw = new float[Math.max(1, cols)];
            float[] rh = new float[rows.size()], rd = new float[rows.size()];
            for (int i = 0; i < rows.size(); i++) {
                List<Node> row = rows.get(i);
                for (int j = 0; j < row.size(); j++) {
                    Node n = row.get(j);
                    if (n.w > cw[j]) cw[j] = n.w;
                    if (n.h > rh[i]) rh[i] = n.h;
                    if (n.d > rd[i]) rd[i] = n.d;
                }
            }
            float tw = Math.max(0, cols - 1) * colGap, th = 0;
            for (int j = 0; j < cols; j++) tw += cw[j];
            for (int i = 0; i < rows.size(); i++) th += rh[i] + rd[i] + (i > 0 ? rowGap : 0);
            w = tw;
            float axisOff = size * 0.28f;
            h = Math.min(th, th / 2f + axisOff);
            d = th - h;
        }
        public void draw(Canvas c, float x, float y) {
            float top = y - h;
            int cols = 0;
            for (int i = 0; i < rows.size(); i++) cols = Math.max(cols, rows.get(i).size());
            float[] cw = new float[Math.max(1, cols)];
            for (int i = 0; i < rows.size(); i++)
                for (int j = 0; j < rows.get(i).size(); j++) cw[j] = Math.max(cw[j], rows.get(i).get(j).w);
            float rowTop = top;
            for (int i = 0; i < rows.size(); i++) {
                List<Node> row = rows.get(i);
                float rh = 0;
                for (int j = 0; j < row.size(); j++) rh = Math.max(rh, row.get(j).h);
                float baseline = rowTop + rh;
                float cx = x;
                for (int j = 0; j < row.size(); j++) {
                    Node n = row.get(j);
                    n.draw(c, leftAlign ? cx : cx + (cw[j] - n.w) / 2f, baseline);
                    cx += cw[j] + colGap;
                }
                float rd = 0;
                for (int j = 0; j < row.size(); j++) rd = Math.max(rd, row.get(j).d);
                rowTop = baseline + rd + rowGap;
            }
        }
    }

    /** \vec \bar \hat \tilde \dot \ddot 之类的重音/向量箭头。 */
    static final class Accent extends Node {
        final Node body; final String kind; final float size; final Paint line;
        Accent(Node body, String kind, float size, int color) {
            this.body = body; this.kind = kind; this.size = size;
            line = paint(Math.max(1f, size * 0.055f), color, STYLE_UP);
            line.setStrokeWidth(Math.max(1f, size * 0.055f));
            line.setStrokeCap(Paint.Cap.ROUND);
            line.setStyle(Paint.Style.STROKE);
            w = body.w; h = body.h + size * 0.26f; d = body.d;
        }
        public void draw(Canvas c, float x, float y) {
            body.draw(c, x, y);
            float cx = x + w / 2f, top = y - body.h - size * 0.13f;
            float ww = Math.max(size * 0.35f, w * 0.86f), a = ww / 2f;
            if ("vec".equals(kind)) {
                c.drawLine(cx - a, top, cx + a, top, line);
                Path p = new Path();
                p.moveTo(cx + a - size * 0.16f, top - size * 0.09f);
                p.lineTo(cx + a, top);
                p.lineTo(cx + a - size * 0.16f, top + size * 0.09f);
                c.drawPath(p, line);
            } else if ("bar".equals(kind)) {
                c.drawLine(cx - a, top, cx + a, top, line);
            } else if ("hat".equals(kind)) {
                Path p = new Path();
                p.moveTo(cx - a * 0.55f, top + size * 0.08f);
                p.lineTo(cx, top - size * 0.06f);
                p.lineTo(cx + a * 0.55f, top + size * 0.08f);
                c.drawPath(p, line);
            } else if ("tilde".equals(kind)) {
                Path p = new Path();
                float ty = top;
                p.moveTo(cx - a * 0.6f, ty + size * 0.04f);
                p.cubicTo(cx - a * 0.25f, ty - size * 0.10f, cx + a * 0.25f, ty + size * 0.14f, cx + a * 0.6f, ty);
                c.drawPath(p, line);
            } else {
                c.drawCircle(cx, top, Math.max(1f, size * 0.045f), line);
                if ("ddot".equals(kind)) c.drawCircle(cx - size * 0.14f, top, Math.max(1f, size * 0.045f), line);
                if ("ddot".equals(kind)) c.drawCircle(cx + size * 0.14f, top, Math.max(1f, size * 0.045f), line);
            }
        }
    }

    // ------------------------------------------------------------ 符号表

    static final Map<String, String> SYM = new HashMap<String, String>();
    static final Map<String, String> BIG = new HashMap<String, String>();
    static final Map<String, String> FUNC = new HashMap<String, String>();
    static final int SYM_IT = 0, SYM_UP = 1;

    static void syms(String... p) {
        for (int i = 0; i + 1 < p.length; i += 2) SYM.put(p[i], p[i + 1]);
    }
    static void bigs(String... p) {
        for (int i = 0; i + 1 < p.length; i += 2) BIG.put(p[i], p[i + 1]);
    }
    static void funcs(String... p) {
        for (int i = 0; i < p.length; i++) FUNC.put(p[i], p[i]);
    }
    static {
        syms("alpha", "α", "beta", "β", "gamma", "γ", "delta", "δ", "epsilon", "ϵ", "varepsilon", "ε",
                "zeta", "ζ", "eta", "η", "theta", "θ", "vartheta", "ϑ", "iota", "ι", "kappa", "κ",
                "lambda", "λ", "mu", "μ", "nu", "ν", "xi", "ξ", "pi", "π", "varpi", "ϖ", "rho", "ρ",
                "varrho", "ϱ", "sigma", "σ", "varsigma", "ς", "tau", "τ", "upsilon", "υ", "phi", "ϕ",
                "varphi", "φ", "chi", "χ", "psi", "ψ", "omega", "ω",
                "Gamma", "Γ", "Delta", "Δ", "Theta", "Θ", "Lambda", "Λ", "Xi", "Ξ", "Pi", "Π",
                "Sigma", "Σ", "Upsilon", "Υ", "Phi", "Φ", "Psi", "Ψ", "Omega", "Ω");
        syms("times", "×", "div", "÷", "pm", "±", "mp", "∓", "cdot", "⋅", "cdots", "⋯", "ldots", "…",
                "dots", "…", "vdots", "⋮", "ddots", "⋱", "le", "≤", "leq", "≤", "ge", "≥", "geq", "≥",
                "ne", "≠", "neq", "≠", "approx", "≈", "sim", "∼", "simeq", "≃", "cong", "≅", "equiv", "≡",
                "propto", "∝", "ll", "≪", "gg", "≫", "infty", "∞", "partial", "∂", "nabla", "∇",
                "forall", "∀", "exists", "∃", "nexists", "∄", "in", "∈", "notin", "∉", "ni", "∋",
                "subset", "⊂", "subseteq", "⊆", "supset", "⊃", "supseteq", "⊇", "cup", "∪", "cap", "∩",
                "emptyset", "∅", "varnothing", "∅", "setminus", "∖", "land", "∧", "lor", "∨", "neg", "¬",
                "to", "→", "rightarrow", "→", "leftarrow", "←", "gets", "←", "leftrightarrow", "↔",
                "Rightarrow", "⇒", "Leftarrow", "⇐", "Leftrightarrow", "⇔", "implies", "⇒", "iff", "⇔",
                "mapsto", "↦", "uparrow", "↑", "downarrow", "↓", "angle", "∠", "triangle", "△",
                "hbar", "ℏ", "ell", "ℓ", "Re", "ℜ", "Im", "ℑ", "aleph", "ℵ", "perp", "⊥", "parallel", "∥",
                "mid", "∣", "circ", "∘", "bullet", "∙", "oplus", "⊕", "otimes", "⊗", "odot", "⊙");
        bigs("sum", "∑", "prod", "∏", "coprod", "∐", "int", "∫", "iint", "∬", "iiint", "∭", "oint", "∮",
                "bigcup", "⋃", "bigcap", "⋂", "bigoplus", "⨁", "bigotimes", "⨂", "bigvee", "⋁", "bigwedge", "⋀");
        funcs("sin", "cos", "tan", "cot", "sec", "csc", "arcsin", "arccos", "arctan", "sinh", "cosh",
                "tanh", "coth", "log", "ln", "lg", "exp", "lim", "max", "min", "sup", "inf", "det", "dim",
                "ker", "gcd", "Pr", "deg", "arg", "mod", "hom");
    }

    // ------------------------------------------------------------ 解析器

    static final class Parser {
        final String s; int pos; final float base; final int color; final boolean display;
        Parser(String s, float base, int color, boolean display) {
            this.s = s; this.base = base; this.color = color; this.display = display;
        }
        boolean atEnd() { return pos >= s.length(); }
        char peek() { return pos < s.length() ? s.charAt(pos) : 0; }
        boolean starts(String w) { return s.startsWith(w, pos); }

        static boolean isLatin(char c) { return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z'); }

        Row parseRow(char stop, float size) {
            List<Node> out = new ArrayList<Node>();
            while (!atEnd()) {
                char c = peek();
                if (stop != 0 && c == stop) break;
                if (c == '}' || c == '&') break;
                Node n = parseScript(size);
                if (n == null) break;
                out.add(n);
            }
            return new Row(out);
        }

        Node parseScript(float size) {
            Node baseNode = parseAtom(size);
            if (baseNode == null) return null;
            Node sup = null, sub = null;
            while (!atEnd()) {
                char c = peek();
                if (c == '^' || c == '_') {
                    pos++;
                    Node arg = parseArg(size * 0.66f);
                    if (c == '^') sup = arg; else sub = arg;
                } else if (c == '\'') {
                    pos++;
                    Node pr = new Text("\u2032", paint(size * 0.78f, color, STYLE_UP));
                    sup = sup == null ? pr : new Row(java.util.Arrays.asList(sup, pr));
                } else break;
            }
            if (sup == null && sub == null) return baseNode;
            return new Script(baseNode, sup, sub, size);
        }

        Node parseArg(float sz) {
            while (!atEnd() && peek() == ' ') pos++;
            if (atEnd()) return new Space(0);
            if (peek() == '{') {
                pos++;
                Row r = parseRow('}', sz);
                if (peek() == '}') pos++;
                return r;
            }
            return parseScript(sz);
        }

        Node parseAtom(float size) {
            if (atEnd()) return null;
            char c = peek();
            if (c == '{') {
                pos++;
                Row r = parseRow('}', size);
                if (peek() == '}') pos++;
                return r;
            }
            if (c == '\\') return parseCommand(size);
            if (c == '^' || c == '_' || c == '&' || c == '$') { pos++; return new Space(0); }
            if (c == ' ' || c == '\t' || c == '\n') { pos++; return new Space(size * 0.26f); }
            if (c == '~') { pos++; return new Space(size * 0.30f); }
            if (isLatin(c)) {
                int st = pos;
                while (!atEnd() && isLatin(peek())) pos++;
                return new Text(s.substring(st, pos), paint(size, color, STYLE_IT));
            }
            if (Character.isDigit(c) || c == '.') {
                int st = pos;
                while (!atEnd() && (Character.isDigit(peek()) || peek() == '.')) pos++;
                return new Text(s.substring(st, pos), paint(size, color, STYLE_UP));
            }
            pos++;
            if (c == '=' || c == '<' || c == '>' || c == ':' || c == ';') {
                String g = c == ':' ? ":" : c == ';' ? ";" : String.valueOf(c);
                return new Pad(new Text(g, paint(size, color, STYLE_UP)), size * 0.16f, size * 0.16f);
            }
            if (c == '+' || c == '-') {
                char prev = pos >= 2 ? s.charAt(pos - 2) : 0;
                boolean unary = prev == 0 || prev == '(' || prev == '[' || prev == '{' || prev == ',' || prev == '='
                        || prev == '^' || prev == '_' || prev == '&' || prev == '~';
                String g = c == '-' ? "\u2212" : "+";
                Text t = new Text(g, paint(size, color, STYLE_UP));
                return unary ? t : new Pad(t, size * 0.14f, size * 0.14f);
            }
            if (c == ',') {
                return new Pad(new Text(",", paint(size, color, STYLE_UP)), 0, size * 0.16f);
            }
            return new Text(String.valueOf(c), paint(size, color, STYLE_UP));
        }

        Node parseCommand(float size) {
            pos++; // 跳过反斜杠
            if (atEnd()) return new Text("\\", paint(size, color, STYLE_UP));
            char c = peek();
            if (!isLatin(c)) {
                pos++;
                switch (c) {
                    case ',': return new Space(size * 0.17f);
                    case ':': case '>': return new Space(size * 0.22f);
                    case ';': return new Space(size * 0.28f);
                    case '!': return new Space(-size * 0.12f);
                    case ' ': case '\n': return new Space(size * 0.30f);
                    case '{': return new Text("{", paint(size, color, STYLE_UP));
                    case '}': return new Text("}", paint(size, color, STYLE_UP));
                    case '|': return new Text("\u2016", paint(size, color, STYLE_UP));
                    case '(': case ')': case '[': case ']': case '$': return new Space(0);
                    default: return new Text(String.valueOf(c), paint(size, color, STYLE_UP));
                }
            }
            int st = pos;
            while (!atEnd() && isLatin(peek())) pos++;
            String name = s.substring(st, pos);

            if ("frac".equals(name) || "dfrac".equals(name) || "tfrac".equals(name)) {
                float fs = display ? 0.94f : 0.86f;
                Node num = parseArg(size * fs);
                Node den = parseArg(size * fs);
                return new Frac(num, den, size, color);
            }
            if ("sqrt".equals(name)) {
                Node deg = null;
                skipSpaces();
                if (peek() == '[') {
                    pos++;
                    int st2 = pos;
                    while (!atEnd() && peek() != ']') pos++;
                    String dg = s.substring(st2, pos);
                    if (peek() == ']') pos++;
                    Parser dp = new Parser(dg, base, color, display);
                    deg = dp.parseRow((char) 0, size * 0.55f);
                }
                Node body = parseArg(size);
                return new Sqrt(deg, body, size, color);
            }
            if ("text".equals(name) || "textrm".equals(name) || "mbox".equals(name) || "operatorname".equals(name)) {
                String txt = readGroupString();
                return new Text(txt, paint(size, color, STYLE_UP));
            }
            if ("mathbf".equals(name) || "boldsymbol".equals(name) || "bm".equals(name)) {
                String txt = readGroupString();
                return new Text(txt, paint(size, color, STYLE_BOLD));
            }
            if ("mathbb".equals(name)) {
                return new Text(mathbb(readGroupString()), paint(size, color, STYLE_UP));
            }
            if ("mathrm".equals(name) || "mathit".equals(name) || "mathcal".equals(name)
                    || "mathsf".equals(name) || "mathtt".equals(name)) {
                String txt = readGroupString();
                return new Text(plainNames(txt), paint(size, color, "mathit".equals(name) ? STYLE_IT : STYLE_UP));
            }
            if ("left".equals(name)) return parseLeft(size);
            if ("begin".equals(name)) {
                String env = readGroupString().trim();
                if (env.equals("array")) { skipSpaces(); if (peek() == '{') readGroupString(); }
                return parseEnv(env, size);
            }
            if ("right".equals(name)) { readDelim(); return new Space(0); }
            if ("quad".equals(name)) return new Space(size);
            if ("qquad".equals(name)) return new Space(size * 2f);
            if ("space".equals(name)) return new Space(size * 0.3f);
            if ("limits".equals(name) || "nolimits".equals(name) || "displaystyle".equals(name)
                    || "textstyle".equals(name) || "scriptstyle".equals(name) || "scriptscriptstyle".equals(name)
                    || "left.".equals(name) || "right.".equals(name) || "nonumber".equals(name) || "notag".equals(name)) {
                return new Space(0);
            }
            if ("vec".equals(name)) return new Accent(parseArg(size), "vec", size, color);
            if ("bar".equals(name) || "overline".equals(name)) return new Accent(parseArg(size), "bar", size, color);
            if ("hat".equals(name) || "widehat".equals(name)) return new Accent(parseArg(size), "hat", size, color);
            if ("tilde".equals(name) || "widetilde".equals(name)) return new Accent(parseArg(size), "tilde", size, color);
            if ("dot".equals(name)) return new Accent(parseArg(size), "dot", size, color);
            if ("ddot".equals(name)) return new Accent(parseArg(size), "ddot", size, color);
            String sym = SYM.get(name);
            if (sym != null) {
                boolean it = sym.length() == 1 && sym.charAt(0) >= 0x3b1 && sym.charAt(0) <= 0x3c9;
                return new Text(sym, paint(size, color, it ? STYLE_IT : STYLE_UP));
            }
            if (FUNC.containsKey(name)) {
                Text t = new Text(name, paint(size, color, STYLE_UP));
                return new Pad(t, 0, size * 0.06f);
            }
            String big = BIG.get(name);
            if (big != null) return parseBig(name, big, size);
            // 未知命令：按正体名字显示，避免出现反斜杠乱码
            return new Text(name, paint(size, color, STYLE_UP));
        }

        void skipSpaces() { while (!atEnd() && (peek() == ' ' || peek() == '\t')) pos++; }

        String readGroupString() {
            skipSpaces();
            if (atEnd()) return "";
            if (peek() != '{') { return String.valueOf(peek()); }
            pos++;
            int depth = 1;
            StringBuilder sb = new StringBuilder();
            while (!atEnd()) {
                char c = peek();
                if (c == '\\' && pos + 1 < s.length()) { sb.append(c).append(s.charAt(pos + 1)); pos += 2; continue; }
                pos++;
                if (c == '{') { depth++; sb.append(c); continue; }
                if (c == '}') { depth--; if (depth == 0) break; sb.append(c); continue; }
                sb.append(c);
            }
            return sb.toString();
        }

        String readDelim() {
            skipSpaces();
            if (atEnd()) return null;
            char c = peek();
            if (c == '\\') {
                pos++;
                if (atEnd()) return null;
                char d = peek();
                if (d == '{') { pos++; return "("; }
                if (d == '}') { pos++; return ")"; }
                if (d == '|') { pos++; return "\u2016"; }
                skipSpaces();
                if (starts("langle")) { pos += 6; return "\u27e8"; }
                if (starts("rangle")) { pos += 6; return "\u27e9"; }
                if (starts("lvert")) { pos += 5; return "|"; }
                if (starts("rvert")) { pos += 5; return "|"; }
                if (starts("lfloor")) { pos += 6; return "\u230a"; }
                if (starts("rfloor")) { pos += 6; return "\u230b"; }
                if (starts("lceil")) { pos += 5; return "\u2308"; }
                if (starts("rceil")) { pos += 5; return "\u2309"; }
                pos++;
                return String.valueOf(d);
            }
            pos++;
            if (c == '.') return null;
            return String.valueOf(c);
        }

        Node parseLeft(float size) {
            String left = readDelim();
            List<Node> list = new ArrayList<Node>();
            while (!atEnd()) {
                if (starts("\\right")) break;
                Node n = parseScript(size);
                if (n == null) break;
                list.add(n);
            }
            Row inner = new Row(list);
            String right = null;
            if (starts("\\right")) { pos += 6; right = readDelim(); }
            return new Delim(inner, left, right, size, color);
        }

        Node parseBig(String name, String glyph, float size) {
            boolean displayLimits = display;
            while (true) {
                skipSpaces();
                if (starts("\\limits")) { pos += 7; displayLimits = true; }
                else if (starts("\\nolimits")) { pos += 9; displayLimits = false; }
                else break;
            }
            Node baseNode = new Text(glyph, paint(size * (display ? 1.5f : 1.22f), color, STYLE_UP));
            Node sup = null, sub = null;
            while (!atEnd()) {
                char c = peek();
                if (c == '^' || c == '_') {
                    pos++;
                    Node arg = parseArg(size * 0.60f);
                    if (c == '^') sup = arg; else sub = arg;
                } else if (c == '\'') {
                    pos++;
                    sup = new Text("\u2032", paint(size * 0.6f, color, STYLE_UP));
                } else break;
            }
            boolean isInt = "int".equals(name) || "oint".equals(name) || "iint".equals(name) || "iiint".equals(name);
            boolean limits = displayLimits && !isInt;
            return new Op(baseNode, sup, sub, limits, size);
        }

        Node parseEnv(String env, float size) {
            String endTag = "\\end{" + env + "}";
            int e = s.indexOf(endTag, pos);
            String body = e >= 0 ? s.substring(pos, e) : s.substring(pos);
            pos = e >= 0 ? e + endTag.length() : s.length();
            List<List<Node>> rows = new ArrayList<List<Node>>();
            String[] rawRows = body.split("\\\\\\\\", -1);
            for (int ri = 0; ri < rawRows.length; ri++) {
                String rr = rawRows[ri];
                if (rr.trim().length() == 0) continue;
                List<Node> cells = new ArrayList<Node>();
                String[] rawCells = rr.split("&", -1);
                for (int ci = 0; ci < rawCells.length; ci++) {
                    Parser cp = new Parser(rawCells[ci], base, color, display);
                    cells.add(cp.parseRow((char) 0, size));
                }
                rows.add(cells);
            }
            if (rows.isEmpty()) {
                List<Node> empty = new ArrayList<Node>();
                empty.add(new Space(0));
                rows.add(empty);
            }
            boolean leftAlign = env.startsWith("align") || env.startsWith("split") || env.equals("cases")
                    || env.equals("array") || env.equals("gathered");
            Node m = new Matrix(rows, size, leftAlign);
            if (env.equals("pmatrix")) return new Delim(m, "(", ")", size, color);
            if (env.equals("bmatrix")) return new Delim(m, "[", "]", size, color);
            if (env.equals("Bmatrix")) return new Delim(m, "{", "}", size, color);
            if (env.equals("vmatrix")) return new Delim(m, "|", "|", size, color);
            if (env.equals("Vmatrix")) return new Delim(m, "\u2016", "\u2016", size, color);
            if (env.equals("cases")) return new Delim(m, "{", null, size, color);
            return m;
        }
    }

    static String plainNames(String s) {
        return s.replace("\\,", " ").replace("\\;", " ").replace("\\ ", " ").replace("~", " ");
    }

    static String mathbb(String s) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case 'R': sb.append('\u211d'); break;
                case 'Z': sb.append('\u2124'); break;
                case 'N': sb.append('\u2115'); break;
                case 'Q': sb.append('\u211a'); break;
                case 'C': sb.append('\u2102'); break;
                case 'P': sb.append('\u2119'); break;
                case 'H': sb.append('\u210d'); break;
                default: sb.append(c);
            }
        }
        return sb.toString();
    }

    /** 去掉模型偶尔多包一层的 $ / $$ / \( \) / \[ \] 定界符。 */
    private static String stripDelims(String t) {
        t = t.trim();
        boolean changed = true;
        String[] opens = {"$$", "$", "\\[", "\\("};
        String[] closes = {"$$", "$", "\\]", "\\)"};
        while (changed && t.length() > 0) {
            changed = false;
            for (int k = 0; k < opens.length; k++) {
                if (t.startsWith(opens[k]) && t.endsWith(closes[k])
                        && t.length() >= opens[k].length() + closes[k].length()) {
                    t = t.substring(opens[k].length(), t.length() - closes[k].length()).trim();
                    changed = true;
                    break;
                }
            }
        }
        return t;
    }

    // ------------------------------------------------------------ 对外接口

    /** 解析一段 TeX；失败返回 null。display=true 表示行间公式（大运算符上下限走上下布局）。 */
    public static Node parse(String tex, float sizePx, int color, boolean display) {
        try {
            if (tex == null) return null;
            String t = stripDelims(tex);
            if (t.length() == 0) return null;
            if (t.length() > 2000) t = t.substring(0, 2000);
            Parser p = new Parser(t, sizePx, color, display);
            Row r = p.parseRow((char) 0, sizePx);
            if (r == null || r.w <= 0 || r.items.isEmpty()) return null;
            return r;
        } catch (Throwable e) {
            return null;
        }
    }

    /** 粗糙判断 $...$ 之间的内容像不像公式（避免把 "$5 - $10" 之类金额/普通文本当公式）。 */
    public static boolean looksLikeMath(String t) {
        if (t == null) return false;
        String s = t.trim();
        if (s.length() == 0 || s.length() > 500) return false;
        boolean hasBackslash = s.indexOf('\\') >= 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\n' || c == '\r') return false;
            if (c >= 0x4e00 && c <= 0x9fff && !hasBackslash) return false;
        }
        if (hasBackslash || s.indexOf('^') >= 0 || s.indexOf('_') >= 0 || s.indexOf('=') >= 0
                || s.indexOf('+') >= 0 || s.indexOf('{') >= 0 || s.indexOf('<') >= 0 || s.indexOf('>') >= 0
                || s.indexOf('/') >= 0 || s.indexOf('*') >= 0 || s.indexOf('\u2211') >= 0
                || s.indexOf('\u222b') >= 0) return true;
        return s.matches("[A-Za-z]|[0-9]+(\\.[0-9]+)?|[A-Za-z][0-9]+|[0-9]+[A-Za-z]");
    }

    /** 行内公式：渲染成 Bitmap 并包成基线对齐的 ImageSpan；失败返回 null。 */
    public static ImageSpan inlineSpan(Context c, String tex, float sizeSp, int color) {
        try {
            float px = android.util.TypedValue.applyDimension(android.util.TypedValue.COMPLEX_UNIT_SP,
                    sizeSp, c.getResources().getDisplayMetrics());
            float S = 3f;
            Node n = parse(tex, px * S, color, false);
            if (n == null || n.w <= 0 || n.w > px * 160) return null;
            float pad = px * S * 0.10f;
            int w = Math.max(1, (int) Math.ceil(n.w + pad * 2f));
            int hgt = Math.max(1, (int) Math.ceil(n.h + n.d + pad * 2f));
            Bitmap big = Bitmap.createBitmap(w, hgt, Bitmap.Config.ARGB_8888);
            Canvas cv = new Canvas(big);
            n.draw(cv, pad, pad + n.h);
            int sw = Math.max(1, Math.round(w / S)), sh = Math.max(1, Math.round(hgt / S));
            Bitmap small = Bitmap.createScaledBitmap(big, sw, sh, true);
            big.recycle();
            small.setDensity(c.getResources().getDisplayMetrics().densityDpi);
            return new BaselineSpan(c, small, (n.h + pad) / S, (n.d + pad) / S, (n.d + pad) / S);
        } catch (Throwable e) {
            return null;
        }
    }

    /** 让图片底边落在文字基线下方 descent 处，公式里的分母/下标不会被基线截断。 */
    /** 按行内公式的实际高度/深度撑开所在行的行高，避免被 TextView 行框裁掉。 */
    public static final class SpacingSpan implements android.text.style.LineHeightSpan {
        final int up, down;
        public SpacingSpan(int up, int down) { this.up = up; this.down = down; }
        public void chooseHeight(CharSequence text, int start, int end, int spanstartv, int lineHeight, Paint.FontMetricsInt fm) {
            if (fm.ascent > -up) fm.ascent = -up;
            if (fm.top > -up) fm.top = -up;
            if (fm.descent < down) fm.descent = down;
            if (fm.bottom < down) fm.bottom = down;
        }
    }

    public static final class BaselineSpan extends ImageSpan {
        final float descent;
        public final float up, down;
        BaselineSpan(Context c, Bitmap b, float up, float down, float descent) {
            super(c, b, ImageSpan.ALIGN_BASELINE);
            this.up = up; this.down = down; this.descent = descent;
        }
        @Override
        public void draw(Canvas canvas, CharSequence text, int start, int end, float x,
                         int top, int y, int bottom, Paint paint) {
            android.graphics.drawable.Drawable d = getDrawable();
            int w = d.getIntrinsicWidth(), h = d.getIntrinsicHeight();
            if (w <= 0 || h <= 0) return;
            d.setBounds(0, 0, w, h);
            canvas.save();
            canvas.translate(x, y + descent - h);
            d.draw(canvas);
            canvas.restore();
        }
    }
}
