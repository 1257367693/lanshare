package com.lanshare.app;

/**
 * 极简二维码编码器（零依赖），与桌面端 qr.py 一致：
 * 字节模式（UTF-8）、纠错等级 M、版本 1–6（最多 106 字节），输出 SVG。
 */
final class Qr {

    /** 版本 -> {总码字, 块数, 每块数据码字, 每块纠错码字}（纠错等级 M） */
    private static final int[][] VER_M = {
            null,
            {26, 1, 16, 10},
            {44, 1, 28, 16},
            {70, 1, 44, 26},
            {100, 2, 32, 18},
            {134, 2, 43, 24},
            {172, 4, 27, 16},
    };
    private static final int[] CAP_M = {0, 14, 26, 42, 62, 84, 106};
    private static final int[][] ALIGN = {
            null,
            {},
            {6, 18},
            {6, 22},
            {6, 26},
            {6, 30},
            {6, 34},
    };

    private static final int[] EXP = new int[512];
    private static final int[] LOG = new int[256];

    static {
        int x = 1;
        for (int i = 0; i < 255; i++) {
            EXP[i] = x;
            LOG[x] = i;
            x <<= 1;
            if ((x & 0x100) != 0) x ^= 0x11D;
        }
        for (int i = 255; i < 512; i++) EXP[i] = EXP[i - 255];
    }

    private Qr() {
    }

    private static int mul(int a, int b) {
        if (a == 0 || b == 0) return 0;
        return EXP[LOG[a] + LOG[b]];
    }

    private static int[] polyMul(int[] p, int[] q) {
        int[] out = new int[p.length + q.length - 1];
        for (int i = 0; i < p.length; i++) {
            if (p[i] == 0) continue;
            for (int j = 0; j < q.length; j++) {
                out[i + j] ^= mul(p[i], q[j]);
            }
        }
        return out;
    }

    private static int[] rsEcc(int[] data, int ecLen) {
        int[] gen = {1};
        for (int i = 0; i < ecLen; i++) {
            gen = polyMul(gen, new int[]{1, EXP[i]});
        }
        int[] res = new int[data.length + ecLen];
        System.arraycopy(data, 0, res, 0, data.length);
        for (int i = 0; i < data.length; i++) {
            int coef = res[i];
            if (coef != 0) {
                for (int j = 1; j < gen.length; j++) {
                    res[i + j] ^= mul(gen[j], coef);
                }
            }
        }
        int[] out = new int[ecLen];
        System.arraycopy(res, data.length, out, 0, ecLen);
        return out;
    }

    private static int bitLen(int n) {
        return 32 - Integer.numberOfLeadingZeros(n);
    }

    private static int bchTypeInfo(int data) {
        int d = data << 10;
        while (bitLen(d) >= bitLen(0x537)) {
            d ^= 0x537 << (bitLen(d) - bitLen(0x537));
        }
        return ((data << 10) | d) ^ 0x5412;
    }

    private static int pickVersion(int nbytes) {
        for (int v = 1; v <= 6; v++) {
            if (nbytes <= CAP_M[v]) return v;
        }
        throw new IllegalArgumentException("内容过长，无法编码（上限 " + CAP_M[6] + " 字节）");
    }

    private static int[] bitstream(byte[] data, int version) {
        int blocks = VER_M[version][1];
        int dlen = VER_M[version][2];
        int capBits = blocks * dlen * 8;
        StringBuilder bits = new StringBuilder(capBits + 32);

        bits.append("0100");                       // 字节模式
        bits.append(toBits(data.length, 8));       // 版本 1–9 用 8 位长度
        for (byte b : data) {
            bits.append(toBits(b & 0xFF, 8));
        }
        int term = Math.min(4, capBits - bits.length());
        for (int i = 0; i < term; i++) bits.append('0');
        while (bits.length() % 8 != 0) bits.append('0');

        int[] cw = new int[bits.length() / 8];
        for (int i = 0; i < cw.length; i++) {
            cw[i] = Integer.parseInt(bits.substring(i * 8, i * 8 + 8), 2);
        }
        int[] pad = {0xEC, 0x11};
        int total = blocks * dlen;
        int[] out = new int[total];
        for (int i = 0; i < total; i++) {
            out[i] = i < cw.length ? cw[i] : pad[(i - cw.length) % 2];
        }
        return out;
    }

    private static String toBits(int value, int n) {
        StringBuilder b = new StringBuilder(n);
        for (int i = n - 1; i >= 0; i--) b.append((value >> i) & 1);
        return b.toString();
    }

    private static int[] interleave(int[] codewords, int version) {
        int blocks = VER_M[version][1];
        int dlen = VER_M[version][2];
        int eclen = VER_M[version][3];
        int[][] dataBlocks = new int[blocks][dlen];
        int[][] eccBlocks = new int[blocks][eclen];
        for (int i = 0; i < blocks; i++) {
            System.arraycopy(codewords, i * dlen, dataBlocks[i], 0, dlen);
            eccBlocks[i] = rsEcc(dataBlocks[i], eclen);
        }
        int[] out = new int[blocks * (dlen + eclen)];
        int k = 0;
        for (int i = 0; i < dlen; i++) {
            for (int b = 0; b < blocks; b++) out[k++] = dataBlocks[b][i];
        }
        for (int i = 0; i < eclen; i++) {
            for (int b = 0; b < blocks; b++) out[k++] = eccBlocks[b][i];
        }
        return out;
    }

    private static void finders(int[][] m, boolean[][] r, int size) {
        int[][] corners = {{0, 0}, {0, size - 7}, {size - 7, 0}};
        for (int[] c : corners) {
            for (int dr = -1; dr <= 7; dr++) {
                for (int dc = -1; dc <= 7; dc++) {
                    int rr = c[0] + dr, cc = c[1] + dc;
                    if (rr < 0 || rr >= size || cc < 0 || cc >= size) continue;
                    r[rr][cc] = true;
                    boolean inside = dr >= 0 && dr <= 6 && dc >= 0 && dc <= 6;
                    if (!inside) {
                        m[rr][cc] = 0;
                    } else if (dr == 0 || dr == 6 || dc == 0 || dc == 6
                            || (dr >= 2 && dr <= 4 && dc >= 2 && dc <= 4)) {
                        m[rr][cc] = 1;
                    } else {
                        m[rr][cc] = 0;
                    }
                }
            }
        }
    }

    private static void timing(int[][] m, boolean[][] r, int size) {
        for (int i = 8; i < size - 8; i++) {
            int v = (i % 2 == 0) ? 1 : 0;
            if (!r[6][i]) {
                m[6][i] = v;
                r[6][i] = true;
            }
            if (!r[i][6]) {
                m[i][6] = v;
                r[i][6] = true;
            }
        }
    }

    private static void alignment(int[][] m, boolean[][] r, int version, int size) {
        int[] centers = ALIGN[version];
        for (int cr : centers) {
            for (int cc0 : centers) {
                if ((cr < 8 && cc0 < 8) || (cr < 8 && cc0 > size - 9) || (cr > size - 9 && cc0 < 8)) continue;
                for (int dr = -2; dr <= 2; dr++) {
                    for (int dc = -2; dc <= 2; dc++) {
                        int rr = cr + dr, cc = cc0 + dc;
                        if (rr >= 0 && rr < size && cc >= 0 && cc < size) {
                            r[rr][cc] = true;
                            m[rr][cc] = (Math.max(Math.abs(dr), Math.abs(dc)) != 1) ? 1 : 0;
                        }
                    }
                }
            }
        }
    }

    private static void reserveFormat(int[][] m, boolean[][] r, int size) {
        for (int i = 0; i < 9; i++) {
            r[8][i] = true;
            r[i][8] = true;
        }
        for (int i = 0; i < 8; i++) {
            r[8][size - 1 - i] = true;
            r[size - 1 - i][8] = true;
        }
        m[size - 8][8] = 1;
        r[size - 8][8] = true;
    }

    private static boolean mask(int id, int i, int j) {
        switch (id) {
            case 0: return (i + j) % 2 == 0;
            case 1: return i % 2 == 0;
            case 2: return j % 3 == 0;
            case 3: return (i + j) % 3 == 0;
            case 4: return (i / 2 + j / 3) % 2 == 0;
            case 5: return (i * j) % 2 + (i * j) % 3 == 0;
            case 6: return ((i * j) % 2 + (i * j) % 3) % 2 == 0;
            default: return ((i + j) % 2 + (i * j) % 3) % 2 == 0;
        }
    }

    private static void placeData(int[][] m, boolean[][] r, int[] bits, int size) {
        int idx = 0;
        int col = size - 1;
        boolean upward = true;
        while (col > 0) {
            if (col == 6) col--;
            for (int k = 0; k < size; k++) {
                int row = upward ? size - 1 - k : k;
                for (int c = col; c >= col - 1; c--) {
                    if (!r[row][c]) {
                        m[row][c] = idx < bits.length ? bits[idx] : 0;
                        idx++;
                    }
                }
            }
            col -= 2;
            upward = !upward;
        }
    }

    private static void applyFormat(int[][] m, int size, int maskId) {
        int data = maskId;                 // 纠错等级 M = 00
        int bits = bchTypeInfo(data);
        for (int i = 0; i < 15; i++) {
            int bit = (bits >> i) & 1;
            if (i < 6) {
                m[i][8] = bit;
            } else if (i < 8) {
                m[i + 1][8] = bit;
            } else {
                m[size - 15 + i][8] = bit;
            }
        }
        for (int i = 0; i < 15; i++) {
            int bit = (bits >> i) & 1;
            if (i < 8) {
                m[8][size - i - 1] = bit;
            } else if (i == 8) {
                m[8][7] = bit;
            } else {
                m[8][14 - i] = bit;
            }
        }
        m[size - 8][8] = 1;
    }

    private static int penalty(int[][] m) {
        int size = m.length;
        int score = 0;
        int[] patA = {1, 0, 1, 1, 1, 0, 1, 0, 0, 0, 0};

        for (int dir = 0; dir < 2; dir++) {
            for (int a = 0; a < size; a++) {
                int run = 1;
                int[] line = new int[size];
                for (int b = 0; b < size; b++) {
                    line[b] = dir == 0 ? m[a][b] : m[b][a];
                }
                for (int b = 1; b < size; b++) {
                    if (line[b] == line[b - 1]) {
                        run++;
                    } else {
                        if (run >= 5) score += 3 + (run - 5);
                        run = 1;
                    }
                }
                if (run >= 5) score += 3 + (run - 5);

                for (int b = 0; b + 11 <= size; b++) {
                    boolean fwd = true, rev = true;
                    for (int t = 0; t < 11; t++) {
                        if (line[b + t] != patA[t]) fwd = false;
                        if (line[b + t] != patA[10 - t]) rev = false;
                    }
                    if (fwd || rev) score += 40;
                }
            }
        }

        for (int r = 0; r < size - 1; r++) {
            for (int c = 0; c < size - 1; c++) {
                int v = m[r][c];
                if (v == m[r][c + 1] && v == m[r + 1][c] && v == m[r + 1][c + 1]) score += 3;
            }
        }

        int dark = 0;
        for (int[] row : m) {
            for (int v : row) dark += v;
        }
        int ratio = dark * 100 / (size * size);
        score += 10 * (Math.abs(ratio - 50) / 5);
        return score;
    }

    static int[][] encode(String text) {
        byte[] data = text.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        int version = pickVersion(data.length);
        int size = 21 + (version - 1) * 4;

        int[][] base = new int[size][size];
        boolean[][] reserved = new boolean[size][size];
        finders(base, reserved, size);
        timing(base, reserved, size);
        alignment(base, reserved, version, size);
        reserveFormat(base, reserved, size);

        int[] codewords = interleave(bitstream(data, version), version);
        int[] bits = new int[codewords.length * 8];
        int k = 0;
        for (int cw : codewords) {
            for (int i = 7; i >= 0; i--) bits[k++] = (cw >> i) & 1;
        }
        placeData(base, reserved, bits, size);

        int[][] best = null;
        int bestScore = Integer.MAX_VALUE;
        for (int maskId = 0; maskId < 8; maskId++) {
            int[][] m = new int[size][];
            for (int i = 0; i < size; i++) m[i] = base[i].clone();
            for (int r = 0; r < size; r++) {
                for (int c = 0; c < size; c++) {
                    if (!reserved[r][c] && mask(maskId, r, c)) m[r][c] ^= 1;
                }
            }
            applyFormat(m, size, maskId);
            int s = penalty(m);
            if (s < bestScore) {
                bestScore = s;
                best = m;
            }
        }
        return best;
    }

    /** 生成 SVG 二维码；module 为单模块像素，border 为静默区模块数。 */
    static String toSvg(String text, int module, int border) throws IllegalArgumentException {
        int[][] mat = encode(text);
        int n = mat.length;
        int dim = (n + border * 2) * module;
        StringBuilder parts = new StringBuilder();
        for (int r = 0; r < n; r++) {
            int c = 0;
            while (c < n) {
                if (mat[r][c] == 1) {
                    int start = c;
                    while (c < n && mat[r][c] == 1) c++;
                    int w = (c - start) * module;
                    parts.append('M').append((start + border) * module).append(' ')
                            .append((r + border) * module).append('h').append(w)
                            .append('v').append(module).append('h').append(-w).append('z');
                } else {
                    c++;
                }
            }
        }
        return "<svg xmlns=\"http://www.w3.org/2000/svg\" width=\"" + dim + "\" height=\"" + dim
                + "\" viewBox=\"0 0 " + dim + " " + dim + "\" shape-rendering=\"crispEdges\" role=\"img\" aria-label=\"二维码\">"
                + "<rect width=\"" + dim + "\" height=\"" + dim + "\" fill=\"#ffffff\" rx=\"0\"/>"
                + "<path d=\"" + parts + "\" fill=\"#111827\"/></svg>";
    }
}
