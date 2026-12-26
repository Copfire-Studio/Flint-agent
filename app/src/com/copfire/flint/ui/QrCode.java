package com.copfire.flint.ui;

import android.graphics.Bitmap;

/**
 * 轻量二维码编码器（零依赖，纯 Java）。
 *
 * <p>字节模式，纠错等级 M，版本 1–10（最多约 216 字节）。
 * 输出黑码白底的位图，四周留 4 个模块的静区，手机扫码稳定。
 */
public final class QrCode {

    /** 版本 1–10、纠错等级 M 的分块表：{每块纠错码字数, 组1块数, 组1数据码字, 组2块数, 组2数据码字}。 */
    private static final int[][] M = {
            {10, 1, 16, 0, 0},
            {16, 1, 28, 0, 0},
            {26, 1, 44, 0, 0},
            {18, 2, 32, 0, 0},
            {24, 2, 43, 0, 0},
            {16, 4, 27, 0, 0},
            {18, 4, 31, 0, 0},
            {22, 2, 38, 2, 39},
            {22, 3, 36, 2, 37},
            {26, 4, 43, 1, 44},
    };

    /** 各版本校准图案中心坐标。 */
    private static final int[][] ALIGN = {
            {},
            {6, 18},
            {6, 22},
            {6, 26},
            {6, 30},
            {6, 34},
            {6, 22, 38},
            {6, 24, 42},
            {6, 26, 46},
            {6, 28, 50},
    };

    private static final int[] EXP = new int[512];
    private static final int[] LOG = new int[256];

    static {
        int x = 1;
        for (int i = 0; i < 255; i++) {
            EXP[i] = x;
            LOG[x] = i;
            x <<= 1;
            if (x >= 0x100) x ^= 0x11D;
        }
        for (int i = 255; i < 512; i++) EXP[i] = EXP[i - 255];
    }

    private QrCode() {}

    /** 渲染成 sizePx × sizePx 的黑白位图（白底黑码）。 */
    public static Bitmap render(String text, int sizePx) {
        boolean[][] m = encode(text, -1);
        int n = m.length;
        int total = n + 8;                      // 4 模块静区
        int scale = Math.max(1, sizePx / total);
        int img = total * scale;
        int[] px = new int[img * img];
        for (int y = 0; y < img; y++) {
            int my = y / scale - 4;
            for (int x = 0; x < img; x++) {
                int mx = x / scale - 4;
                boolean dark = mx >= 0 && mx < n && my >= 0 && my < n && m[my][mx];
                px[y * img + x] = dark ? 0xFF000000 : 0xFFFFFFFF;
            }
        }
        Bitmap bmp = Bitmap.createBitmap(img, img, Bitmap.Config.ARGB_8888);
        bmp.setPixels(px, 0, img, 0, 0, img, img);
        return bmp;
    }

    /** 生成二维码模块矩阵（true = 黑）。forcedMask < 0 时自动选最优掩码。 */
    public static boolean[][] encode(String text, int forcedMask) {
        byte[] data;
        try {
            data = text == null ? new byte[0] : text.getBytes("UTF-8");
        } catch (Exception e) {
            data = text == null ? new byte[0] : text.getBytes();
        }

        int ver = 1;
        for (; ver <= 10; ver++) {
            int cci = ver <= 9 ? 8 : 16;
            int need = (4 + cci + data.length * 8 + 7) / 8;
            if (need <= dataCodewords(ver)) break;
        }
        if (ver > 10) ver = 10;

        int cci = ver <= 9 ? 8 : 16;
        int cap = dataCodewords(ver);
        int maxBytes = (cap * 8 - 4 - cci) / 8;
        if (data.length > maxBytes) {
            byte[] cut = new byte[maxBytes];
            System.arraycopy(data, 0, cut, 0, maxBytes);
            data = cut;
        }

        // 比特流
        byte[] bits = new byte[cap * 8];
        int bl = 0;
        bl = append(bits, bl, 0x4, 4);
        bl = append(bits, bl, data.length, cci);
        for (byte b : data) bl = append(bits, bl, b & 0xFF, 8);
        int term = Math.min(4, bits.length - bl);
        bl = append(bits, bl, 0, term);
        if (bl % 8 != 0) bl = append(bits, bl, 0, 8 - bl % 8);
        for (int pad = 0xEC; bl < bits.length; pad ^= 0xEC ^ 0x11) bl = append(bits, bl, pad, 8);

        byte[] cw = new byte[cap];
        for (int i = 0; i < cap; i++) {
            int v = 0;
            for (int j = 0; j < 8; j++) v = (v << 1) | bits[i * 8 + j];
            cw[i] = (byte) v;
        }

        // 分块 + 纠错
        int[] t = M[ver - 1];
        int ecLen = t[0], g1 = t[1], g1d = t[2], g2 = t[3], g2d = t[4];
        int nb = g1 + g2;
        byte[][] dblk = new byte[nb][];
        byte[][] eblk = new byte[nb][];
        int pos = 0, bi = 0;
        for (int k = 0; k < g1; k++, bi++) {
            dblk[bi] = new byte[g1d];
            System.arraycopy(cw, pos, dblk[bi], 0, g1d);
            pos += g1d;
        }
        for (int k = 0; k < g2; k++, bi++) {
            dblk[bi] = new byte[g2d];
            System.arraycopy(cw, pos, dblk[bi], 0, g2d);
            pos += g2d;
        }
        for (bi = 0; bi < nb; bi++) eblk[bi] = rs(dblk[bi], ecLen);

        int totalCw = cap + ecLen * nb;
        byte[] all = new byte[totalCw];
        int idx = 0, maxd = Math.max(g1d, g2d);
        for (int i = 0; i < maxd; i++)
            for (bi = 0; bi < nb; bi++)
                if (i < dblk[bi].length) all[idx++] = dblk[bi][i];
        for (int i = 0; i < ecLen; i++)
            for (bi = 0; bi < nb; bi++) all[idx++] = eblk[bi][i];

        // 画矩阵
        int size = ver * 4 + 17;
        boolean[][] m = new boolean[size][size];
        boolean[][] fn = new boolean[size][size];
        drawFunction(m, fn, ver, size);
        drawData(m, fn, all, size);

        int best = forcedMask >= 0 ? forcedMask : -1;
        if (best < 0) {
            int bestScore = Integer.MAX_VALUE;
            for (int mask = 0; mask < 8; mask++) {
                boolean[][] cand = copy(m);
                applyMask(cand, fn, mask);
                drawFormat(cand, fn, size, mask);
                int s = penalty(cand, size);
                if (s < bestScore) { bestScore = s; best = mask; }
            }
        }
        applyMask(m, fn, best);
        drawFormat(m, fn, size, best);
        return m;
    }

    // ------------------------------------------------------------ 矩阵

    private static void drawFunction(boolean[][] m, boolean[][] fn, int ver, int size) {
        for (int i = 0; i < size; i++) {
            setFn(m, fn, 6, i, i % 2 == 0);
            setFn(m, fn, i, 6, i % 2 == 0);
        }
        drawFinder(m, fn, 3, 3, size);
        drawFinder(m, fn, size - 4, 3, size);
        drawFinder(m, fn, 3, size - 4, size);

        int[] al = ALIGN[ver - 1];
        for (int x : al) for (int y : al) {
            // 三个定位图案角落不画校准图案
            if ((x == 6 && y == 6) || (x == 6 && y == size - 7) || (x == size - 7 && y == 6)) continue;
            drawAlign(m, fn, x, y);
        }

        // 格式信息占位
        drawFormat(m, fn, size, 0);

        if (ver >= 7) {
            int rem = ver;
            for (int i = 0; i < 12; i++) rem = (rem << 1) ^ ((rem >>> 11) * 0x1F25);
            int bits = (ver << 12) | rem;
            for (int i = 0; i < 18; i++) {
                boolean b = ((bits >>> i) & 1) != 0;
                int a = size - 11 + i % 3, c = i / 3;
                setFn(m, fn, a, c, b);
                setFn(m, fn, c, a, b);
            }
        }
    }

    private static void drawFinder(boolean[][] m, boolean[][] fn, int cx, int cy, int size) {
        for (int dy = -4; dy <= 4; dy++) {
            for (int dx = -4; dx <= 4; dx++) {
                int x = cx + dx, y = cy + dy;
                if (x < 0 || x >= size || y < 0 || y >= size) continue;
                int d = Math.max(Math.abs(dx), Math.abs(dy));
                setFn(m, fn, x, y, d != 2 && d != 4);
            }
        }
    }

    private static void drawAlign(boolean[][] m, boolean[][] fn, int cx, int cy) {
        for (int dy = -2; dy <= 2; dy++)
            for (int dx = -2; dx <= 2; dx++)
                setFn(m, fn, cx + dx, cy + dy, Math.max(Math.abs(dx), Math.abs(dy)) != 1);
    }

    private static void drawFormat(boolean[][] m, boolean[][] fn, int size, int mask) {
        // 纠错等级 M：00
        int data = mask;
        int rem = data;
        for (int i = 0; i < 10; i++) rem = (rem << 1) ^ ((rem >>> 9) * 0x537);
        int bits = ((data << 10) | rem) ^ 0x5412;

        for (int i = 0; i <= 5; i++) setFn(m, fn, 8, i, bit(bits, i));
        setFn(m, fn, 8, 7, bit(bits, 6));
        setFn(m, fn, 8, 8, bit(bits, 7));
        setFn(m, fn, 7, 8, bit(bits, 8));
        for (int i = 9; i < 15; i++) setFn(m, fn, 14 - i, 8, bit(bits, i));

        for (int i = 0; i < 8; i++) setFn(m, fn, size - 1 - i, 8, bit(bits, i));
        for (int i = 8; i < 15; i++) setFn(m, fn, 8, size - 15 + i, bit(bits, i));
        setFn(m, fn, 8, size - 8, true);    // 固定深色模块
    }

    private static void drawData(boolean[][] m, boolean[][] fn, byte[] data, int size) {
        int bi = 0;
        for (int right = size - 1; right >= 1; right -= 2) {
            if (right == 6) right = 5;
            boolean upward = ((right + 1) & 2) == 0;
            for (int vert = 0; vert < size; vert++) {
                int y = upward ? size - 1 - vert : vert;
                for (int j = 0; j < 2; j++) {
                    int x = right - j;
                    if (fn[y][x]) continue;
                    if (bi < data.length * 8) {
                        m[y][x] = ((data[bi >>> 3] >>> (7 - (bi & 7))) & 1) != 0;
                        bi++;
                    }
                }
            }
        }
    }

    private static void applyMask(boolean[][] m, boolean[][] fn, int mask) {
        for (int y = 0; y < m.length; y++) {
            for (int x = 0; x < m.length; x++) {
                if (fn[y][x]) continue;
                boolean inv;
                switch (mask) {
                    case 0: inv = (x + y) % 2 == 0; break;
                    case 1: inv = y % 2 == 0; break;
                    case 2: inv = x % 3 == 0; break;
                    case 3: inv = (x + y) % 3 == 0; break;
                    case 4: inv = (x / 3 + y / 2) % 2 == 0; break;
                    case 5: inv = x * y % 2 + x * y % 3 == 0; break;
                    case 6: inv = (x * y % 2 + x * y % 3) % 2 == 0; break;
                    default: inv = ((x + y) % 2 + x * y % 3) % 2 == 0; break;
                }
                if (inv) m[y][x] = !m[y][x];
            }
        }
    }

    private static int penalty(boolean[][] m, int size) {
        int score = 0;
        // 同色连续（行/列）
        for (int y = 0; y < size; y++) {
            int run = 1;
            for (int x = 1; x < size; x++) {
                if (m[y][x] == m[y][x - 1]) {
                    run++;
                    if (run == 5) score += 3;
                    else if (run > 5) score++;
                } else run = 1;
            }
        }
        for (int x = 0; x < size; x++) {
            int run = 1;
            for (int y = 1; y < size; y++) {
                if (m[y][x] == m[y - 1][x]) {
                    run++;
                    if (run == 5) score += 3;
                    else if (run > 5) score++;
                } else run = 1;
            }
        }
        // 2x2 同色块
        for (int y = 0; y < size - 1; y++) {
            for (int x = 0; x < size - 1; x++) {
                boolean c = m[y][x];
                if (c == m[y][x + 1] && c == m[y + 1][x] && c == m[y + 1][x + 1]) score += 3;
            }
        }
        // 黑白比例
        int dark = 0;
        for (boolean[] row : m) for (boolean b : row) if (b) dark++;
        int total = size * size;
        int k = Math.abs(dark * 20 - total * 10) / total;
        score += k * 10;
        return score;
    }

    // ------------------------------------------------------------ 工具

    private static int dataCodewords(int ver) {
        int[] t = M[ver - 1];
        return t[1] * t[2] + t[3] * t[4];
    }

    private static int append(byte[] out, int len, int val, int n) {
        for (int i = n - 1; i >= 0; i--) out[len++] = (byte) ((val >>> i) & 1);
        return len;
    }

    private static boolean bit(int x, int i) {
        return ((x >>> i) & 1) != 0;
    }

    private static void setFn(boolean[][] m, boolean[][] fn, int x, int y, boolean dark) {
        if (x < 0 || y < 0 || x >= m.length || y >= m.length) return;
        m[y][x] = dark;
        fn[y][x] = true;
    }

    private static boolean[][] copy(boolean[][] src) {
        boolean[][] out = new boolean[src.length][];
        for (int i = 0; i < src.length; i++) out[i] = src[i].clone();
        return out;
    }

    private static int mul(int a, int b) {
        return (a == 0 || b == 0) ? 0 : EXP[LOG[a] + LOG[b]];
    }

    /** Reed–Solomon 纠错码字（GF(256)，生成多项式 ∏(x - 2^i)）。 */
    private static byte[] rs(byte[] data, int ecLen) {
        int[] gen = new int[ecLen + 1];
        gen[0] = 1;
        int glen = 1, root = 1;
        for (int i = 0; i < ecLen; i++) {
            for (int j = glen; j >= 1; j--) gen[j] = gen[j - 1] ^ mul(gen[j], root);
            gen[0] = mul(gen[0], root);
            glen++;
            root = mul(root, 2);
        }
        int[] rem = new int[ecLen];
        for (byte b : data) {
            int factor = (b & 0xFF) ^ rem[ecLen - 1];
            for (int j = ecLen - 1; j >= 1; j--) rem[j] = rem[j - 1] ^ mul(gen[j], factor);
            rem[0] = mul(gen[0], factor);
        }
        byte[] out = new byte[ecLen];
        for (int i = 0; i < ecLen; i++) out[i] = (byte) rem[ecLen - 1 - i];
        return out;
    }
}
