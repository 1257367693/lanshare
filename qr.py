# -*- coding: utf-8 -*-
"""
极简二维码编码器（零依赖）

仅实现实际需要的子集：字节模式（UTF-8）、纠错等级 M、版本 1–6（最多 106 字节）。
输出 SVG 字符串，用于"扫一扫直接打开传输页"，避免手机手动输入地址。

算法依据 ISO/IEC 18004：数据编码 → 分块 RS 纠错 → 交织 → 矩阵布局 → 掩码择优 → 格式信息。
"""

from xml.sax.saxutils import escape

# 版本 -> (总码字数, 块数, 每块数据码字, 每块纠错码字)  纠错等级 M
_VERSION_M = {
    1: (26, 1, 16, 10),
    2: (44, 1, 28, 16),
    3: (70, 1, 44, 26),
    4: (100, 2, 32, 18),
    5: (134, 2, 43, 24),
    6: (172, 4, 27, 16),
}
# 字节模式在等级 M 下的最大数据量
_CAPACITY_M = {1: 14, 2: 26, 3: 42, 4: 62, 5: 84, 6: 106}
_ALIGN = {1: [], 2: [6, 18], 3: [6, 22], 4: [6, 26], 5: [6, 30], 6: [6, 34]}

# ---- GF(256) 运算 ----
_EXP = [0] * 512
_LOG = [0] * 256
_x = 1
for _i in range(255):
    _EXP[_i] = _x
    _LOG[_x] = _i
    _x <<= 1
    if _x & 0x100:
        _x ^= 0x11D
for _i in range(255, 512):
    _EXP[_i] = _EXP[_i - 255]


def _gf_mul(a, b):
    if a == 0 or b == 0:
        return 0
    return _EXP[_LOG[a] + _LOG[b]]


def _rs_ecc(data, ec_len):
    """计算 RS 纠错码字。"""
    # 生成多项式 (x - a^0)(x - a^1)...(x - a^(ec_len-1))，系数按高次在前
    gen = [1]
    for i in range(ec_len):
        gen = _poly_mul(gen, [1, _EXP[i]])
    res = list(data) + [0] * ec_len
    for i in range(len(data)):
        coef = res[i]
        if coef:
            for j in range(1, len(gen)):
                res[i + j] ^= _gf_mul(gen[j], coef)
    return res[len(data):]


def _poly_mul(p, q):
    out = [0] * (len(p) + len(q) - 1)
    for i, a in enumerate(p):
        if not a:
            continue
        for j, b in enumerate(q):
            out[i + j] ^= _gf_mul(a, b)
    return out


def _bit_len(n):
    return n.bit_length()


def _bch_type_info(data):
    d = data << 10
    while _bit_len(d) >= _bit_len(0x537):
        d ^= 0x537 << (_bit_len(d) - _bit_len(0x537))
    return ((data << 10) | d) ^ 0x5412


def _pick_version(nbytes):
    for v in sorted(_CAPACITY_M):
        if nbytes <= _CAPACITY_M[v]:
            return v
    raise ValueError(f"内容过长，无法编码（上限 {_CAPACITY_M[6]} 字节）")


def _bitstream(data, version):
    """字节模式数据位流 -> 数据码字列表。"""
    total, blocks, dlen, _ec = _VERSION_M[version]
    cap_bits = blocks * dlen * 8
    bits = []

    def push(value, n):
        for i in range(n - 1, -1, -1):
            bits.append((value >> i) & 1)

    push(0b0100, 4)              # 字节模式
    push(len(data), 8)           # 版本 1–9 用 8 位长度
    for b in data:
        push(b, 8)
    # 终止符
    push(0, min(4, cap_bits - len(bits)))
    # 补齐到字节
    while len(bits) % 8:
        bits.append(0)
    codewords = [int("".join(map(str, bits[i:i + 8])), 2) for i in range(0, len(bits), 8)]
    # 填充码字
    pad = [0xEC, 0x11]
    k = 0
    while len(codewords) < blocks * dlen:
        codewords.append(pad[k % 2])
        k += 1
    return codewords


def _interleave(codewords, version):
    _total, blocks, dlen, eclen = _VERSION_M[version]
    data_blocks = [codewords[i * dlen:(i + 1) * dlen] for i in range(blocks)]
    ecc_blocks = [_rs_ecc(b, eclen) for b in data_blocks]
    out = []
    for i in range(dlen):
        for b in data_blocks:
            out.append(b[i])
    for i in range(eclen):
        for b in ecc_blocks:
            out.append(b[i])
    return out


def _new_matrix(size):
    return [[0] * size for _ in range(size)]


def _finders(mat, reserved, size):
    for (r, c) in ((0, 0), (0, size - 7), (size - 7, 0)):
        for dr in range(-1, 8):
            for dc in range(-1, 8):
                rr, cc = r + dr, c + dc
                if not (0 <= rr < size and 0 <= cc < size):
                    continue
                reserved[rr][cc] = True
                inside = 0 <= dr <= 6 and 0 <= dc <= 6
                if not inside:
                    mat[rr][cc] = 0            # 分隔符
                elif dr in (0, 6) or dc in (0, 6) or (2 <= dr <= 4 and 2 <= dc <= 4):
                    mat[rr][cc] = 1
                else:
                    mat[rr][cc] = 0


def _timing(mat, reserved, size):
    for i in range(8, size - 8):
        v = 1 if i % 2 == 0 else 0
        if not reserved[6][i]:
            mat[6][i] = v
            reserved[6][i] = True
        if not reserved[i][6]:
            mat[i][6] = v
            reserved[i][6] = True


def _alignment(mat, reserved, version, size):
    centers = _ALIGN[version]
    for r in centers:
        for c in centers:
            if (r < 8 and c < 8) or (r < 8 and c > size - 9) or (r > size - 9 and c < 8):
                continue
            for dr in range(-2, 3):
                for dc in range(-2, 3):
                    rr, cc = r + dr, c + dc
                    if 0 <= rr < size and 0 <= cc < size:
                        reserved[rr][cc] = True
                        mat[rr][cc] = 1 if (max(abs(dr), abs(dc)) != 1) else 0


def _reserve_format(mat, reserved, size):
    # 左上角
    for i in range(9):
        reserved[8][i] = True
        reserved[i][8] = True
    # 右下与右上
    for i in range(8):
        reserved[8][size - 1 - i] = True
        reserved[size - 1 - i][8] = True
    mat[size - 8][8] = 1
    reserved[size - 8][8] = True


_MASKS = [
    lambda i, j: (i + j) % 2 == 0,
    lambda i, j: i % 2 == 0,
    lambda i, j: j % 3 == 0,
    lambda i, j: (i + j) % 3 == 0,
    lambda i, j: (i // 2 + j // 3) % 2 == 0,
    lambda i, j: (i * j) % 2 + (i * j) % 3 == 0,
    lambda i, j: ((i * j) % 2 + (i * j) % 3) % 2 == 0,
    lambda i, j: ((i + j) % 2 + (i * j) % 3) % 2 == 0,
]


def _place_data(mat, reserved, bits, size):
    idx = 0
    col = size - 1
    upward = True
    positions = []
    while col > 0:
        if col == 6:
            col -= 1
        rows = range(size - 1, -1, -1) if upward else range(size)
        for row in rows:
            for c in (col, col - 1):
                if not reserved[row][c]:
                    mat[row][c] = bits[idx] if idx < len(bits) else 0
                    positions.append((row, c))
                    idx += 1
        col -= 2
        upward = not upward
    return positions


def _penalty(mat):
    size = len(mat)
    score = 0
    # 规则 1：连续同色
    for line in list(mat) + [list(col) for col in zip(*mat)]:
        run = 1
        for i in range(1, size):
            if line[i] == line[i - 1]:
                run += 1
            else:
                if run >= 5:
                    score += 3 + (run - 5)
                run = 1
        if run >= 5:
            score += 3 + (run - 5)
    # 规则 2：2x2 同色块
    for r in range(size - 1):
        for c in range(size - 1):
            v = mat[r][c]
            if v == mat[r][c + 1] == mat[r + 1][c] == mat[r + 1][c + 1]:
                score += 3
    # 规则 3：类似定位图形
    pat_a = [1, 0, 1, 1, 1, 0, 1, 0, 0, 0, 0]
    pat_b = pat_a[::-1]
    for line in list(mat) + [list(col) for col in zip(*mat)]:
        for i in range(size - 10):
            seg = line[i:i + 11]
            if seg == pat_a or seg == pat_b:
                score += 40
    # 规则 4：黑白比例
    dark = sum(sum(row) for row in mat)
    ratio = dark * 100 // (size * size)
    score += 10 * (abs(ratio - 50) // 5)
    return score


def encode(text):
    """返回 0/1 矩阵（不含静默区）。"""
    data = text.encode("utf-8")
    version = _pick_version(len(data))
    size = 21 + (version - 1) * 4

    base = _new_matrix(size)
    reserved = [[False] * size for _ in range(size)]
    _finders(base, reserved, size)
    _timing(base, reserved, size)
    _alignment(base, reserved, version, size)
    _reserve_format(base, reserved, size)

    codewords = _interleave(_bitstream(data, version), version)
    bits = []
    for cw in codewords:
        for i in range(7, -1, -1):
            bits.append((cw >> i) & 1)

    positions = _place_data(base, reserved, bits, size)

    best = None
    best_score = None
    for mask_id in range(8):
        mat = [row[:] for row in base]
        fn = _MASKS[mask_id]
        for (r, c) in positions:
            if fn(r, c):
                mat[r][c] ^= 1
        _apply_format(mat, size, mask_id)
        s = _penalty(mat)
        if best_score is None or s < best_score:
            best, best_score = mat, s
    return best


def _apply_format(mat, size, mask_id):
    data = (0b00 << 3) | mask_id          # 纠错等级 M = 00
    bits = _bch_type_info(data)
    for i in range(15):
        bit = (bits >> i) & 1
        if i < 6:
            mat[i][8] = bit
        elif i < 8:
            mat[i + 1][8] = bit
        else:
            mat[size - 15 + i][8] = bit
    for i in range(15):
        bit = (bits >> i) & 1
        if i < 8:
            mat[8][size - i - 1] = bit
        elif i == 8:
            mat[8][7] = bit
        else:
            mat[8][14 - i] = bit
    mat[size - 8][8] = 1


def to_svg(text, module=6, border=3, dark="#111827", light="#ffffff", radius=0):
    """生成 SVG 二维码字符串。"""
    mat = encode(text)
    n = len(mat)
    dim = (n + border * 2) * module
    parts = []
    for r in range(n):
        c = 0
        while c < n:
            if mat[r][c]:
                start = c
                while c < n and mat[r][c]:
                    c += 1
                parts.append(
                    f"M{(start + border) * module} {(r + border) * module}h{(c - start) * module}v{module}h{-(c - start) * module}z"
                )
            else:
                c += 1
    return (
        f'<svg xmlns="http://www.w3.org/2000/svg" width="{dim}" height="{dim}" '
        f'viewBox="0 0 {dim} {dim}" shape-rendering="crispEdges" role="img" aria-label="二维码">'
        f'<rect width="{dim}" height="{dim}" fill="{light}" rx="{radius}"/>'
        f'<path d="{"".join(parts)}" fill="{dark}"/></svg>'
    )
