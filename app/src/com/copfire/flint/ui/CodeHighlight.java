package com.copfire.flint.ui;

import android.graphics.Typeface;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.style.ForegroundColorSpan;
import android.text.style.StyleSpan;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

/** 轻量代码语法高亮：按语言关键字 / 字符串 / 数字 / 注释着色，自动识不要未标注的语言。 */
public final class CodeHighlight {
    private CodeHighlight() {}

    /** 围栏未写语言时，按内容猜一个。 */
    public static String detect(String lang, String code) {
        String l = lang == null ? "" : lang.trim().toLowerCase();
        if (l.length() > 0) return normalize(l);
        String c = code == null ? "" : code;
        if (c.contains("def ") || c.contains("print(") || c.contains("self.")) return "python";
        if (c.contains("public class ") || c.contains("System.out") || c.contains("import java")) return "java";
        if (c.contains("fun ") || (c.contains("val ") && c.contains(": "))) return "kotlin";
        if (c.contains("function ") || c.contains("const ") || c.contains("=>") || c.contains("console.log")) return "javascript";
        String tr = c.trim();
        if (tr.startsWith("{") && c.contains("\":")) return "json";
        if (c.contains("<?xml") || c.contains("<html") || (c.contains("</") && c.contains(">"))) return "xml";
        if (tr.startsWith("#!") || c.contains("echo ") || c.contains("sudo ") || c.contains("apt ")) return "shell";
        if (c.toUpperCase().contains("SELECT ") && c.toUpperCase().contains(" FROM ")) return "sql";
        if (c.contains("#include") || c.contains("std::") || c.contains("printf(")) return "c";
        if (c.contains("package main") || c.contains("func ")) return "go";
        return "text";
    }

    static String normalize(String l) {
        if (l.equals("py") || l.equals("python3")) return "python";
        if (l.equals("js") || l.equals("jsx") || l.equals("node") || l.equals("ts") || l.equals("tsx") || l.equals("typescript")) return "javascript";
        if (l.equals("kt")) return "kotlin";
        if (l.equals("sh") || l.equals("bash") || l.equals("zsh") || l.equals("console")) return "shell";
        if (l.equals("c++") || l.equals("cpp") || l.equals("cc") || l.equals("cxx") || l.equals("h") || l.equals("hpp") || l.equals("cs") || l.equals("csharp") || l.equals("rs") || l.equals("rust")) return "c";
        if (l.equals("html") || l.equals("svg") || l.equals("xhtml")) return "xml";
        if (l.equals("json5")) return "json";
        if (l.equals("yml")) return "yaml";
        if (l.equals("golang")) return "go";
        return l;
    }
    private static final String[] PY = {"def", "class", "return", "if", "elif", "else", "for", "while", "in", "import", "from", "as", "with", "try", "except", "finally", "raise", "pass", "break", "continue", "lambda", "yield", "not", "and", "or", "is", "None", "True", "False", "global", "nonlocal", "assert", "del", "async", "await"};
    private static final String[] JAVA = {"public", "private", "protected", "class", "interface", "enum", "record", "extends", "implements", "return", "void", "int", "long", "double", "float", "boolean", "char", "byte", "short", "if", "else", "for", "while", "do", "switch", "case", "default", "break", "continue", "new", "try", "catch", "finally", "throw", "throws", "import", "package", "static", "final", "abstract", "synchronized", "volatile", "transient", "native", "this", "super", "null", "true", "false", "instanceof", "var"};
    private static final String[] JS = {"function", "return", "if", "else", "for", "while", "do", "switch", "case", "default", "break", "continue", "const", "let", "var", "new", "class", "extends", "super", "this", "null", "undefined", "true", "false", "typeof", "instanceof", "in", "of", "import", "export", "from", "async", "await", "try", "catch", "finally", "throw", "yield", "void", "delete"};
    private static final String[] KT = {"fun", "val", "var", "if", "else", "when", "for", "while", "return", "class", "object", "interface", "data", "override", "private", "public", "protected", "internal", "open", "abstract", "suspend", "import", "package", "true", "false", "null", "this", "super", "is", "in", "as", "by", "lateinit", "const"};
    private static final String[] SH = {"if", "then", "else", "elif", "fi", "for", "while", "do", "done", "case", "esac", "function", "local", "export", "echo", "cd", "ls", "cat", "grep", "sed", "awk", "curl", "wget", "apt", "apk", "pip", "python3", "sudo", "rm", "mkdir", "chmod", "chown", "git", "npm", "node", "true", "false", "set", "exit", "source"};
    private static final String[] C = {"int", "char", "float", "double", "void", "long", "short", "unsigned", "signed", "struct", "union", "enum", "typedef", "static", "const", "extern", "return", "if", "else", "for", "while", "do", "switch", "case", "break", "continue", "sizeof", "goto", "class", "public", "private", "protected", "template", "namespace", "using", "new", "delete", "this", "nullptr", "true", "false", "auto"};
    private static final String[] SQL = {"select", "from", "where", "insert", "into", "values", "update", "set", "delete", "create", "table", "drop", "alter", "join", "left", "right", "inner", "outer", "on", "group", "by", "order", "having", "limit", "as", "and", "or", "not", "null", "is", "in", "like", "distinct", "union", "primary", "key"};
    private static final String[] GO = {"package", "import", "func", "var", "const", "type", "struct", "interface", "map", "chan", "go", "defer", "return", "if", "else", "for", "range", "switch", "case", "default", "break", "continue", "select", "true", "false", "nil"};
    private static final String[] JSON = {"true", "false", "null"};

    private static Set<String> words(final String[] arr) {
        return new HashSet<String>(Arrays.asList(arr));
    }

    private static Set<String> keywords(String lang) {
        if (lang.equals("python")) return words(PY);
        if (lang.equals("java")) return words(JAVA);
        if (lang.equals("javascript")) return words(JS);
        if (lang.equals("kotlin")) return words(KT);
        if (lang.equals("shell")) return words(SH);
        if (lang.equals("c")) return words(C);
        if (lang.equals("sql")) return words(SQL);
        if (lang.equals("go")) return words(GO);
        if (lang.equals("json")) return words(JSON);
        return words(JSON);
    }
    /** 返回带颜色的代码（颜色跟随深浅主题）。 */
    public static CharSequence highlight(String code, String lang) {
        String src = code == null ? "" : code;
        SpannableStringBuilder sb = new SpannableStringBuilder(src);
        String l = normalize(lang == null ? "" : lang);
        boolean dark = Theme.isDark();
        int cKw = dark ? 0xFFFFB86C : 0xFFC2410C;
        int cStr = dark ? 0xFFA6E3A1 : 0xFF2E7D32;
        int cNum = dark ? 0xFFFFD866 : 0xFFB45309;
        int cCom = dark ? 0xFF8B857E : 0xFF8A8F98;
        int cFun = dark ? 0xFF82AAFF : 0xFF1D4ED8;
        int cTag = dark ? 0xFFFF8FA3 : 0xFFB91C1C;
        Set<String> kw = keywords(l);
        boolean hashCom = l.equals("python") || l.equals("shell") || l.equals("yaml");
        boolean slashCom = l.equals("java") || l.equals("javascript") || l.equals("kotlin") || l.equals("c") || l.equals("go");
        boolean blockCom = slashCom;
        boolean dashCom = l.equals("sql");
        boolean backtick = l.equals("javascript") || l.equals("go") || l.equals("shell");
        boolean xml = l.equals("xml");
        boolean ci = l.equals("sql");
        int n = sb.length();
        int i = 0;
        while (i < n) {
            char c = sb.charAt(i);
            if (hashCom && c == '#') {
                int j = i;
                while (j < n && sb.charAt(j) != '\n') j++;
                span(sb, cCom, i, j, true);
                i = j;
                continue;
            }
            if (slashCom && c == '/' && i + 1 < n && sb.charAt(i + 1) == '/') {
                int j = i;
                while (j < n && sb.charAt(j) != '\n') j++;
                span(sb, cCom, i, j, true);
                i = j;
                continue;
            }
            if (blockCom && c == '/' && i + 1 < n && sb.charAt(i + 1) == '*') {
                int j = src.indexOf("*/", i + 2);
                j = j < 0 ? n : j + 2;
                span(sb, cCom, i, j, true);
                i = j;
                continue;
            }
            if (dashCom && c == '-' && i + 1 < n && sb.charAt(i + 1) == '-') {
                int j = i;
                while (j < n && sb.charAt(j) != '\n') j++;
                span(sb, cCom, i, j, true);
                i = j;
                continue;
            }
            if (xml && c == '<' && src.startsWith("<!--", i)) {
                int j = src.indexOf("-->", i + 4);
                j = j < 0 ? n : j + 3;
                span(sb, cCom, i, j, true);
                i = j;
                continue;
            }
            if (xml && c == '<' && i + 1 < n && (Character.isLetter(sb.charAt(i + 1)) || sb.charAt(i + 1) == '/' || sb.charAt(i + 1) == '!')) {
                int j = i + 1;
                if (j < n && sb.charAt(j) == '/') j++;
                int st = j;
                while (j < n && (Character.isLetterOrDigit(sb.charAt(j)) || sb.charAt(j) == '-' || sb.charAt(j) == '_' || sb.charAt(j) == ':')) j++;
                span(sb, cTag, st, j, false);
                i = j;
                continue;
            }
            if (c == '"' || c == '\'' || (backtick && c == '`')) {
                boolean py = l.equals("python");
                int qlen = 1;
                if (py && i + 2 < n && sb.charAt(i + 1) == c && sb.charAt(i + 2) == c) qlen = 3;
                int j = i + qlen;
                while (j < n) {
                    char d = sb.charAt(j);
                    if (d == '\\') { j += 2; continue; }
                    if (qlen == 3) {
                        if (j + 2 < n && sb.charAt(j) == c && sb.charAt(j + 1) == c && sb.charAt(j + 2) == c) { j += 3; break; }
                    } else {
                        if (d == c) { j++; break; }
                        if (d == '\n') break;
                    }
                    j++;
                }
                if (j > n) j = n;
                // JSON 的键：字符串后面跟冒号 → 当函数/键名颜色
                int k = j;
                while (k < n && (sb.charAt(k) == ' ' || sb.charAt(k) == '\t')) k++;
                boolean isKey = l.equals("json") && k < n && sb.charAt(k) == ':';
                span(sb, isKey ? cFun : cStr, i, Math.min(j, n), false);
                i = Math.min(j, n);
                continue;
            }
            if (Character.isDigit(c) && !(i > 0 && (Character.isLetterOrDigit(sb.charAt(i - 1)) || sb.charAt(i - 1) == '_'))) {
                int j = i;
                while (j < n && (Character.isLetterOrDigit(sb.charAt(j)) || sb.charAt(j) == '.' || sb.charAt(j) == '_')) j++;
                span(sb, cNum, i, j, false);
                i = j;
                continue;
            }
            if (Character.isLetter(c) || c == '_' || c == '$' || c == '@') {
                int st = c == '@' ? i + 1 : i;
                int j = st;
                while (j < n && (Character.isLetterOrDigit(sb.charAt(j)) || sb.charAt(j) == '_' || sb.charAt(j) == '$')) j++;
                String w = src.substring(st, j);
                String cmp = ci ? w.toLowerCase() : w;
                int k = j;
                while (k < n && (sb.charAt(k) == ' ' || sb.charAt(k) == '\t')) k++;
                boolean isFunCall = k < n && sb.charAt(k) == '(';
                if (kw.contains(cmp)) span(sb, cKw, i, j, false);
                else if (c == '@' || isFunCall) span(sb, cFun, i, j, false);
                i = j;
                continue;
            }
            i++;
        }
        return sb;
    }

    private static void span(SpannableStringBuilder sb, int color, int start, int end, boolean italic) {
        if (end <= start) return;
        sb.setSpan(new ForegroundColorSpan(color), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        if (italic) sb.setSpan(new StyleSpan(Typeface.ITALIC), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
    }
}
