package com.copfire.flint.ui;

import java.util.HashMap;

/**
 * 界面文案运行时翻译。
 *
 * <p>源码里所有写死的中文界面文案都写成 {@code Tr.s("中文原文")}：
 * <ul>
 *   <li>简体中文：原样返回中文原文（源码即简体稿）；</li>
 *   <li>中国台湾：返回繁体（台湾用词）；</li>
 *   <li>中国香港 / 中国澳门：返回繁体（港澳用词）；</li>
 *   <li>其它语言：返回英文（与 {@link Texts} 一致，不机翻）。</li>
 * </ul>
 *
 * <p>译文表由 {@code tools/gen_tr.py} 从 {@code i18n/en.tsv} 生成到
 * {@link TrData}；{@code tools/i18n_check.py} 会检查源码里新增的中文文案
 * 是否都已进表并有英文译文。
 */
public final class Tr {

    /** 简体原文 -> {台湾繁体, 港澳繁体, English} */
    private static final HashMap<String, String[]> MAP = new HashMap<String, String[]>(2048);

    static {
        for (int i = 0; i < TrData.DATA.length; i++) {
            String[] r = TrData.DATA[i];
            MAP.put(r[0], r);
        }
    }

    /** 当前界面语言（由 {@code Lang.applyTo / Lang.refresh} 写入）。 */
    private static volatile String LANG = "zh-Hans";

    private Tr() {}

    /** 记下当前界面语言代码（BCP-47，如 zh-Hans / zh-TW / zh-HK / en）。 */
    public static void setLang(String code) {
        LANG = code == null || code.length() == 0 ? "zh-Hans" : code;
    }

    /** 按当前界面语言翻译一条中文文案。 */
    public static String s(String zh) {
        if (zh == null) return null;
        String tag = LANG;
        if (tag == null || tag.length() == 0 || tag.startsWith("zh-Hans") || "zh".equals(tag)) {
            return zh;
        }
        String[] r = MAP.get(zh);
        if (r == null) return zh;   // 未进表：回退原文（i18n_check.py 会报错）
        if (tag.startsWith("zh-HK") || tag.startsWith("zh-MO")) return r[2];
        if (tag.startsWith("zh-TW") || tag.startsWith("zh-Hant")) return r[1];
        return r[3];                // 其它语言统一英文
    }

    /** 文案条目数（自检用）。 */
    public static int size() {
        return TrData.DATA.length;
    }
}
