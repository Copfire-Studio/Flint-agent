#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""界面文案翻译检查（纯 Python，无第三方依赖）。

规则：
  1. 界面源码里的中文文案必须写成 Tr.s("中文")，且 i18n/en.tsv 里有对应英文译文；
  2. 不翻译的（模型提示词、日志、比较用的键、JSON 协议字段等）必须登记在
     i18n/untranslated.tsv，写清原因；
  3. 占位符（%s / %d）不能丢；空译文、重复键都算错。

用法：python3 tools/i18n_check.py
"""
import glob
import os
import re
import sys

HERE = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
SRC_DIR = os.path.join(HERE, 'app', 'src', 'com', 'copfire', 'flint')
EN_TSV = os.path.join(HERE, 'i18n', 'en.tsv')
ALLOW_TSV = os.path.join(HERE, 'i18n', 'untranslated.tsv')

SCOPE = [
    'ui/*.java',
    'kernel/Updater.java',
    'kernel/Balance.java',
    'kernel/ChatImport.java',
    'llm/LlmClient.java',
    'service/AutoTaskService.java',
    'service/QqBotService.java',
    'kernel/SafeStart.java',
]
EXCLUDE = {'Texts.java', 'TextsData.java', 'Tr.java', 'TrData.java'}

CN = re.compile(u'[\u4e00-\u9fff]')
PH = re.compile(r'%(?:\d+\$)?[sd]')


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
            elif d == 'u' and i + 5 < len(s):
                out.append(chr(int(s[i + 2:i + 6], 16)))
                i += 6
                continue
            else:
                out.append(d)
            i += 2
            continue
        out.append(c)
        i += 1
    return ''.join(out)


def lex_strings(src):
    """返回 [(start, end, decoded_content)]，只含普通字符串字面量（跳过注释/字符常量）。"""
    out = []
    i, n = 0, len(src)
    while i < n:
        c = src[i]
        if c == '/' and i + 1 < n and src[i + 1] == '/':
            j = src.find('\n', i)
            i = n if j < 0 else j + 1
        elif c == '/' and i + 1 < n and src[i + 1] == '*':
            j = src.find('*/', i + 2)
            i = n if j < 0 else j + 2
        elif c == '"':
            j = i + 1
            while j < n:
                if src[j] == '\\':
                    j += 2
                    continue
                if src[j] == '"':
                    break
                j += 1
            out.append((i, j + 1, unescape(src[i + 1:j])))
            i = j + 1
        elif c == "'":
            j = i + 1
            while j < n:
                if src[j] == '\\':
                    j += 2
                    continue
                if src[j] == "'":
                    break
                j += 1
            i = j + 1
        else:
            i += 1
    return out


def load_tsv(path):
    rows = []
    with open(path, encoding='utf-8') as fh:
        for no, line in enumerate(fh, 1):
            line = line.rstrip('\n')
            if not line or line.startswith('#'):
                continue
            rows.append((no, line))
    return rows


def main():
    errors = []
    warns = []

    # 1) 读译文表
    en = {}
    for no, line in load_tsv(EN_TSV):
        if '\t' not in line:
            errors.append('en.tsv:%d 缺少制表符' % no)
            continue
        zh, tran = line.split('\t', 1)
        zh, tran = unescape(zh), unescape(tran)
        if zh in en:
            errors.append('en.tsv:%d 重复的简体原文：%r' % (no, zh))
        if tran == '':
            errors.append('en.tsv:%d 译文为空：%r' % (no, zh))
        missing = [p for p in PH.findall(zh) if p not in tran]
        if missing:
            errors.append('en.tsv:%d 占位符丢失 %s：%r -> %r' % (no, missing, zh, tran))
        en[zh] = tran

    # 2) 读不翻译白名单
    allow = {}
    for no, line in load_tsv(ALLOW_TSV):
        if '\t' not in line:
            errors.append('untranslated.tsv:%d 缺少制表符' % no)
            continue
        zh, why = line.split('\t', 1)
        allow[unescape(zh)] = why

    # 3) 扫源码
    used = set()
    unwrapped = {}
    scope_files = []
    for pat in SCOPE:
        scope_files.extend(sorted(glob.glob(os.path.join(SRC_DIR, pat))))
    for path in scope_files:
        if os.path.basename(path) in EXCLUDE:
            continue
        src = open(path, encoding='utf-8').read()
        rel = os.path.relpath(path, SRC_DIR)
        for (s, e, val) in lex_strings(src):
            if not CN.search(val):
                continue
            ln = src.count('\n', 0, s) + 1
            wrapped = src[max(0, s - 5):s] == 'Tr.s('
            if wrapped:
                used.add(val)
                if val not in en:
                    errors.append('%s:%d 缺少英文译文：%r' % (rel, ln, val))
            else:
                unwrapped.setdefault(val, []).append('%s:%d' % (rel, ln))

    for val, where in sorted(unwrapped.items()):
        if val not in allow:
            errors.append('%s 中文文案没有包成 Tr.s()，也没登记在 i18n/untranslated.tsv：%r'
                          % (', '.join(where[:3]), val))

    for zh in sorted(allow):
        if zh not in unwrapped:
            warns.append('untranslated.tsv 里的条目已不再出现（可以删掉）：%r' % zh)
    for zh in sorted(en):
        if zh not in used:
            warns.append('en.tsv 里的条目没有被源码使用：%r' % zh)

    # 4) 老表 Texts.TABLE：至少要有简体 / 繁体 / 英文三份
    tex = os.path.join(SRC_DIR, 'ui', 'Texts.java')
    ts = open(tex, encoding='utf-8').read()
    for m in re.finditer(r'\{"([a-z0-9_]+)", new String\[\]\{([^}]*)\}\}', ts):
        key, body = m.group(1), m.group(2)
        parts = re.findall(r'"((?:[^"\\]|\\.)*)"', body)
        if len(parts) < 3 or any(p.strip() == '' for p in parts[:3]):
            errors.append('Texts.TABLE 的 %s 缺少简体/繁体/英文' % key)

    for w in warns:
        print('warn:', w)
    for e in errors:
        print('error:', e)
    print('i18n_check: 译文 %d 条，已用 %d 条，白名单 %d 条，错误 %d，警告 %d'
          % (len(en), len(used), len(allow), len(errors), len(warns)))
    return 1 if errors else 0


if __name__ == '__main__':
    sys.exit(main())
