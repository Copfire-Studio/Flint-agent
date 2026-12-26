#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""从 i18n/en.tsv 生成 TrData.java（界面文案的简体/繁體台灣/繁體港澳/English 对照表）。

依赖：pip install opencc-python-reimplemented
用法：python3 tools/gen_tr.py
"""
import os
import re

HERE = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
SRC = os.path.join(HERE, 'i18n', 'en.tsv')
OUT = os.path.join(HERE, 'app', 'src', 'com', 'copfire', 'flint', 'ui', 'TrData.java')

# 港澳用词与台湾不同（与 Texts.hkTyped 一致，再补几项常见差异）
HK_TERMS = [
    ('資料夾', '\u0001'),
    ('軟體', '軟件'),
    ('網路', '網絡'),
    ('使用者', '用戶'),
    ('資料', '數據'),
    ('地址', '位址'),
]
# 台湾用词微调
TW_TERMS = [
    ('地址', '位址'),
]
# OpenCC 在界面文案里的误转，逐项修回
TW_FIXES = [
    ('賬', '帳'),
    ('許可權', '權限'),
    ('驗證透過', '驗證通過'),
    ('引數', '參數'),
    ('配置檔案', '設定檔'),
]


def unescape(s):
    out = []
    i = 0
    while i < len(s):
        c = s[i]
        if c == '\\' and i + 1 < len(s):
            d = s[i + 1]
            if d == 'n':
                out.append('\n')
            elif d == 'r':
                out.append('\r')
            elif d == 't':
                out.append('\t')
            elif d == '\\':
                out.append('\\')
            else:
                out.append(d)
            i += 2
            continue
        out.append(c)
        i += 1
    return ''.join(out)


def esc_tsv(s):
    return s.replace('\\', '\\\\').replace('\n', '\\n').replace('\r', '\\r').replace('\t', '\\t')


def load_rows():
    rows = []
    with open(SRC, encoding='utf-8') as fh:
        for line in fh:
            line = line.rstrip('\n')
            if not line or line.startswith('#'):
                continue
            zh, en = line.split('\t', 1)
            rows.append((unescape(zh), unescape(en)))
    return rows


def to_tw(s, cc):
    t = cc.convert(s)
    for a, b in TW_FIXES:
        t = t.replace(a, b)
    t = re.sub(u'隻(?!一|兩|三|四|五|六|七|八|九|十|幾|身|手|腳|鞋|襪|耳|眼|片|字|的)', u'只', t)
    for a, b in TW_TERMS:
        t = t.replace(a, b)
    return t


def to_hk(tw_text):
    t = tw_text
    for a, b in HK_TERMS:
        t = t.replace(a, b)
    return t.replace('\u0001', '資料夾')


def java_str(s):
    out = []
    for ch in s:
        if ch == '\\':
            out.append('\\\\')
        elif ch == '"':
            out.append('\\"')
        elif ch == '\n':
            out.append('\\n')
        elif ch == '\r':
            out.append('\\r')
        elif ch == '\t':
            out.append('\\t')
        else:
            out.append(ch)
    return '"' + ''.join(out) + '"'


def main():
    try:
        import opencc
    except ImportError:
        raise SystemExit('缺少 opencc：pip install opencc-python-reimplemented')
    cc = opencc.OpenCC('s2twp')
    rows = load_rows()
    lines = []
    lines.append('package com.copfire.flint.ui;')
    lines.append('')
    lines.append('/**')
    lines.append(' * 界面文案对照表，由 {@code tools/gen_tr.py} 从 {@code i18n/en.tsv} 生成，不要手改。')
    lines.append(' *')
    lines.append(' * <p>每行：{简体原文, 繁體（台灣）, 繁體（香港/澳門）, English}。')
    lines.append(' * 简体就是源码里写的原文；台湾用词用 OpenCC s2twp；港澳在台湾稿基础上换成港澳惯用词。')
    lines.append(' */')
    lines.append('public final class TrData {')
    lines.append('')
    lines.append('    private TrData() {}')
    lines.append('')
    lines.append('    public static final String[][] DATA = {')
    for zh, en in rows:
        tw = to_tw(zh, cc)
        hk = to_hk(tw)
        lines.append('        {%s, %s, %s, %s},' % (java_str(zh), java_str(tw), java_str(hk), java_str(en)))
    lines.append('    };')
    lines.append('}')
    lines.append('')
    with open(OUT, 'w', encoding='utf-8') as fh:
        fh.write('\n'.join(lines))
    print('gen_tr: %d rows -> %s' % (len(rows), OUT))


if __name__ == '__main__':
    main()
