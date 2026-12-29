package com.copfire.flint.ui;

import android.content.Context;
import android.content.SharedPreferences;

/**
 * DSH 设计系统（对齐 packages/client/ui-theme/src/styles/design-platform.css）。
 *
 * 颜色取自官方 design token：
 *   浅色：bg-base #FFFFFF、label-primary rgb(15,17,21)、label-secondary rgb(97,102,107)
 *   深色：bg-base rgb(21,21,23)、bg-layer-1 rgb(35,35,36)、label-primary rgb(249,250,251)
 * 主按钮：浅色=近黑底白字，深色=白底黑字（brand-primary 会反转）。
 * 圆角：xs4 / sm8 / md12 / lg16 / xl20 / panel28（docs/ui-radius.md）。
 */
public final class Theme {

    public static final int R_XS = 4;
    public static final int R_SM = 8;
    public static final int R_MD = 12;
    public static final int R_LG = 16;
    public static final int R_XL = 20;
    public static final int R_PANEL = 28;

    public static final String PREF_THEME = "theme_mode"; // system | light | dark
    public static final String MODE_SYSTEM = "system";
    public static final String MODE_LIGHT = "light";
    public static final String MODE_DARK = "dark";

    private static boolean dark = false;
    private static boolean inited = false;

    /** 用户自定义的强调色（RGB，无 alpha）；0 表示用默认配色。 */
    public static final String PREF_ACCENT = "accent_color";
    private static int customAccent = 0;
    private static int customAdjusted = 0;
    private static int customSoft = 0;

    private Theme() {}

    /** 在 Activity.onCreate 里最先调用。 */
    public static void init(Context ctx) {
        String mode = ctx.getSharedPreferences("dshandroid", Context.MODE_PRIVATE)
                .getString(PREF_THEME, MODE_SYSTEM);
        if (MODE_DARK.equals(mode)) {
            dark = true;
        } else if (MODE_LIGHT.equals(mode)) {
            dark = false;
        } else {
            int night = ctx.getResources().getConfiguration().uiMode
                    & android.content.res.Configuration.UI_MODE_NIGHT_MASK;
            dark = night == android.content.res.Configuration.UI_MODE_NIGHT_YES;
        }
        loadAccent(ctx);
        inited = true;
        applyDirection(ctx);
    }

    // ---------- 自定义强调色（调色盘） ----------
    private static void loadAccent(Context ctx) {
        try {
            customAccent = ctx.getSharedPreferences("dshandroid", Context.MODE_PRIVATE)
                    .getInt(PREF_ACCENT, 0) & 0x00FFFFFF;
        } catch (Throwable t) {
            customAccent = 0;
        }
        recomputeAccent();
    }

    private static void recomputeAccent() {
        if (customAccent == 0) {
            customAdjusted = 0;
            customSoft = 0;
            return;
        }
        customAdjusted = adjustAccent(customAccent, dark);
        customSoft = withAlpha(customAdjusted, dark ? 0x33 : 0x22);
    }

    /** 当前保存的自定义色（0 表示无）。 */
    public static int customAccent(Context ctx) {
        return ctx.getSharedPreferences("dshandroid", Context.MODE_PRIVATE).getInt(PREF_ACCENT, 0) & 0x00FFFFFF;
    }

    /** 保存 / 清除自定义强调色（传 0 恢复默认），并立刻生效。 */
    public static void setAccentColor(Context ctx, int rgb) {
        SharedPreferences.Editor e = ctx.getSharedPreferences("dshandroid", Context.MODE_PRIVATE).edit();
        if (rgb == 0) e.remove(PREF_ACCENT);
        else e.putInt(PREF_ACCENT, rgb & 0x00FFFFFF);
        e.apply();
        init(ctx);
    }

    /** 按背景深浅微调用户挑的颜色：深色背景太暗就提亮，浅色背景太浅就压暗，保证看得清。 */
    public static int adjustAccent(int rgb, boolean darkBg) {
        rgb &= 0x00FFFFFF;
        int r = (rgb >> 16) & 255, g = (rgb >> 8) & 255, b = rgb & 255;
        float l = (0.299f * r + 0.587f * g + 0.114f * b) / 255f;
        if (darkBg && l < 0.42f) {
            float t = Math.min(0.85f, (0.42f - l) / 0.42f * 0.72f);
            return blend(rgb, 0xFFFFFF, t);
        }
        if (!darkBg && l > 0.55f) {
            float t = Math.min(0.8f, (l - 0.55f) / 0.45f * 0.55f);
            return blend(rgb, 0x000000, t);
        }
        return rgb;
    }

    /** 亮度是否偏亮（决定按钮上用深色字还是白字）。 */
    public static boolean isBright(int rgb) {
        int r = (rgb >> 16) & 255, g = (rgb >> 8) & 255, b = rgb & 255;
        return (0.299f * r + 0.587f * g + 0.114f * b) > 155f;
    }

    static int blend(int a, int b, float t) {
        int ar = (a >> 16) & 255, ag = (a >> 8) & 255, ab = a & 255;
        int br = (b >> 16) & 255, bg = (b >> 8) & 255, bb = b & 255;
        int r = Math.round(ar + (br - ar) * t), g = Math.round(ag + (bg - ag) * t), bl = Math.round(ab + (bb - ab) * t);
        return 0xFF000000 | (r << 16) | (g << 8) | bl;
    }

    private static int withAlpha(int color, int alpha) {
        return (color & 0x00FFFFFF) | (alpha << 24);
    }

    /** 让状态栏 / 导航栏颜色与图标明暗跟随应用主题（深色 → 白图标，浅色 → 黑图标）。 */
    public static void applySystemBars(android.app.Activity a) {
        if (a == null) return;
        try {
            android.view.Window w = a.getWindow();
            int bg = bg();
            w.setStatusBarColor(bg);
            w.setNavigationBarColor(bg);
            android.view.View dv = w.getDecorView();
            int flags = dv.getSystemUiVisibility();
            if (dark) {
                flags &= ~android.view.View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
            } else {
                flags |= android.view.View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
            }
            if (android.os.Build.VERSION.SDK_INT >= 26) {
                if (dark) {
                    flags &= ~android.view.View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
                } else {
                    flags |= android.view.View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
                }
            }
            dv.setSystemUiVisibility(flags);
        } catch (Throwable ignored) {}
    }

    public static boolean isDark() { return dark; }

    /**
     * 按当前语言设置布局方向：阿拉伯语、希伯来语等 RTL 语言会把整个界面镜像。
     * 对 Activity 直接作用在窗口根视图上，这样所有页面一次性生效。
     */
    public static void applyDirection(Context ctx) {
        try {
            boolean rtl = com.copfire.flint.kernel.Lang.isRtl(ctx);
            int dir = rtl ? android.view.View.LAYOUT_DIRECTION_RTL
                    : android.view.View.LAYOUT_DIRECTION_LTR;
            if (ctx instanceof android.app.Activity) {
                android.app.Activity a = (android.app.Activity) ctx;
                android.view.Window w = a.getWindow();
                if (w != null) w.getDecorView().setLayoutDirection(dir);
                // 内容根视图单独设一次：部分机型上 decor 的方向不会传给 inflate 出来的层级
                android.view.View content = a.findViewById(android.R.id.content);
                if (content != null) content.setLayoutDirection(dir);
            }
        } catch (Throwable ignored) {}
    }

    public static void setMode(Context ctx, String mode) {
        SharedPreferences.Editor e = ctx.getSharedPreferences("dshandroid", Context.MODE_PRIVATE).edit();
        e.putString(PREF_THEME, mode).apply();
        init(ctx);
    }

    public static String mode(Context ctx) {
        return ctx.getSharedPreferences("dshandroid", Context.MODE_PRIVATE)
                .getString(PREF_THEME, MODE_SYSTEM);
    }

    // ---------- 背景 ----------
    /** 页面底色。 */
    public static int bg() { return dark ? 0xFF151517 : 0xFFFFFFFF; }
    /** 卡片 / 次级表面。 */
    public static int surface() { return dark ? 0xFF232324 : 0xFFF9FAFB; }
    /** 更浅一层的表面（输入框、条目）。 */
    public static int surface2() { return dark ? 0xFF2C2C2E : 0xFFF1F3F5; }
    /** 悬浮面板（抽屉、弹层）。 */
    public static int panel() { return dark ? 0xFF232324 : 0xFFFFFFFF; }
    /** 悬停 / 选中态。 */
    public static int hover() { return dark ? 0x14FFFFFF : 0x0F263148; }
    /** 实心悬停底。 */
    public static int hoverSolid() { return dark ? 0xFF353638 : 0xFFF1F3F5; }
    /** 遮罩。 */
    public static int scrim() { return dark ? 0x99000000 : 0x66000000; }

    // ---------- 描边 ----------
    public static int border() { return dark ? 0x1FFFFFFF : 0x1A000000; }
    public static int borderStrong() { return dark ? 0x29FFFFFF : 0x1F000000; }

    // ---------- 文字 ----------
    public static int text() { return dark ? 0xFFF9FAFB : 0xFF0F1115; }
    public static int text2() { return dark ? 0xFFCFD3D6 : 0xFF61666B; }
    public static int text3() { return dark ? 0xFFADB2B8 : 0xFF81858C; }
    /** 滚动指示条：深色下要够亮，浅色下不能太扎眼。 */
    public static int scrollbar() {
        return dark ? 0x66FFFFFF : 0x33000000;
    }

    public static int caption() {
        // 这一档常用于 11sp 小字，深色下太暗会读不出来
        return dark ? 0xFF9AA0A6 : 0xFF9BA1A8;
    }

    // ---------- 主色 / 状态 ----------
    /** 主按钮底：浅色近黑，深色近白（brand-primary 反转）。 */
    /** 主色的极浅底（选择题选中态用）。 */
    public static int primarySoft() {
        if (customSoft != 0) return customSoft;
        return dark ? 0x1FF9FAFB : 0x0F0F1115;
    }

    public static int primary() {
        // 主按钮默认近黑/近白；设置了自定义强调色则用它
        if (customAdjusted != 0) return customAdjusted;
        return dark ? 0xFFF9FAFB : 0xFF0F1115;
    }
    /** 主按钮上的文字。 */
    public static int onPrimary() {
        if (customAdjusted != 0) return isBright(customAdjusted) ? 0xFF151517 : 0xFFFFFFFF;
        return dark ? 0xFF151517 : 0xFFFFFFFF;
    }
    public static int link() {
        // 深色底上深蓝读不清，暗色模式用更亮的蓝
        return dark ? 0xFF7FB0FF : 0xFF4176E6;
    }
    public static int linkDark() { return 0xFF561E5E; }
    public static int success() { return 0xFF22C55E; }
    public static int warning() { return 0xFFF59E0B; }
    public static int danger() {
        // 深色底上深红几乎看不见（对比度 ~2.5），暗色模式换亮红
        return dark ? 0xFFFF7B72 : 0xFFD92D20;
    }

    /** 危险色作为背景时（如红色按钮）上面的文字颜色。 */
    public static int onDanger() {
        return dark ? 0xFF2A0B09 : 0xFFFFFFFF;
    }
    /** 强调蓝（深色下更亮）。 */
    public static int accent() {
        if (customAdjusted != 0) return customAdjusted;
        return dark ? 0xFF8AB4FF : 0xFF4176E6;
    }

    /** 行内代码底色。 */
    public static int inlineCodeBg() { return dark ? 0x24FFFFFF : 0x14263048; }
    /** 代码块底色。 */
    public static int codeBg() { return dark ? 0xFF2C2C2E : 0xFFF4F5F7; }

    // ---------- 便捷 ----------
    public static int dp(Context c, float v) {
        return Math.round(v * c.getResources().getDisplayMetrics().density);
    }

    public static android.graphics.drawable.GradientDrawable round(int color, float radiusDp, Context c) {
        android.graphics.drawable.GradientDrawable gd = new android.graphics.drawable.GradientDrawable();
        gd.setColor(color);
        gd.setCornerRadius(dp(c, radiusDp));
        return gd;
    }

    public static android.graphics.drawable.GradientDrawable roundOutlined(
            int fill, float radiusDp, int stroke, Context c) {
        android.graphics.drawable.GradientDrawable gd = new android.graphics.drawable.GradientDrawable();
        gd.setColor(fill);
        gd.setCornerRadius(dp(c, radiusDp));
        gd.setStroke(Math.max(1, dp(c, 1)), stroke);
        return gd;
    }
}
