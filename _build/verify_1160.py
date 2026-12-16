#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
1.16.0 模型复算：不跑 App，只把 DualCurve.build 的关键算术复刻一遍，
检查曲线有没有饱和、记录带有没有越界、深度模式的通道倍率是否合理。
"""
import math


def bucket(points, tol=0.02):
    if not points:
        return []
    s = sorted(points, key=lambda p: p[0])
    out, start, acc, lo, hi, n = [], s[0][0], 0.0, 1e9, -1e9, 0
    for x, y in s:
        if n > 0 and x - start > tol:
            out.append((start, acc / n, lo, hi, n))
            start, acc, lo, hi, n = x, 0.0, 1e9, -1e9, 0
        acc += y
        lo = min(lo, y)
        hi = max(hi, y)
        n += 1
    if n > 0:
        out.append((start, acc / n, lo, hi, n))
    return out


def y_at(pts, x):
    if not pts:
        return 0.0
    x = min(1.0, max(0.0, x))
    if x <= pts[0][0]:
        return pts[0][1]
    if x >= pts[-1][0]:
        return pts[-1][1]
    for i in range(1, len(pts)):
        x0, y0 = pts[i - 1]
        x1, y1 = pts[i]
        if x0 <= x <= x1:
            k = 0.0 if x1 - x0 < 1e-4 else (x - x0) / (x1 - x0)
            return y0 + (y1 - y0) * k
    return pts[-1][1]


def x_for_y(pts, target):
    if not pts:
        return 0.5
    if target <= pts[0][1]:
        return pts[0][0]
    if target >= pts[-1][1]:
        return pts[-1][0]
    for i in range(1, len(pts)):
        x0, y0 = pts[i - 1]
        x1, y1 = pts[i]
        if y0 <= target <= y1 and y1 > y0 + 1e-6:
            return x0 + (x1 - x0) * (target - y0) / (y1 - y0)
    return pts[-1][0]


def run(name, neutrals, primaries, base_a, ref_b, deep=True, src=(8, 6, 5)):
    nb = bucket([(b, e) for b, e in neutrals])
    needed = sorted([(b[0], b[1]) for b in nb] + [(0.0, 0.0)])
    rec = [(b[0], b[1]) for b in nb]
    l_ref = x_for_y(rec, base_a)
    at_ref = max(0.002, y_at(needed, l_ref))
    scale = min(20.0, max(0.02, base_a / at_ref))

    def abs_at(x):
        return min(1.0, max(0.0, y_at(needed, x) * scale))

    def shape_master(x):
        return min(8.0, max(0.02, y_at(needed, x) / at_ref))

    ch_eff = [float("nan")] * 3
    ch_b = [[] for _ in range(3)]
    for ch, pts in primaries.items():
        if pts:
            ch_eff[ch] = sum(p[1] for p in pts) / len(pts)
            for b, e in pts:
                ch_b[ch].append((b, e))
    chb = [bucket(p) for p in ch_b]

    def ch_shape(ch, x):
        b = chb[ch]
        if not b:
            return 1.0
        base = max(0.02, y_at([(q[0], q[1]) for q in b], ref_b))
        return min(5.0, max(0.2, y_at([(q[0], q[1]) for q in b], x) / base))

    def color_at(x):
        ratios = [1.0, 1.0, 1.0]
        if not deep:
            return None, ratios, [False] * 3
        sm = shape_master(x)
        out, clamp = [], [False] * 3
        for ch in range(3):
            e = ch_eff[ch]
            if not math.isnan(e) and base_a > 0.002:
                r = min(8.0, max(0.0, e * ch_shape(ch, x) / (base_a * sm)))
            else:
                r = 1.0
            ratios[ch] = r
            rr = min(1.0, r)
            v = rr * src[ch] + (1 - rr) * 255.0
            clamp[ch] = r > 1.02
            out.append(int(min(255, max(0, v))))
        return tuple(out), ratios, clamp

    xs = sorted(set([0.0, 1.0, ref_b] + [b[0] for b in nb] + [p[0] for arr in ch_b for p in arr]))
    print(f"\n=== {name} ===")
    print(f"基准 α {base_a:.2f} · 基准亮度 {ref_b:.2f} · lRef {l_ref:.3f} · atRef {at_ref:.3f} · scale {scale:.3f}")
    print("记录带：" + " | ".join(f"{b[0]:.2f}:{b[1]:.3f}[{b[2]:.3f}~{b[3]:.3f}]" for b in nb))
    print("曲线：" + "  ".join(f"{x:.2f}→{abs_at(x):.3f}" for x in xs))
    if deep:
        c, r, cl = color_at(ref_b)
        print(f"深度@基准：ratio {r[0]:.2f}/{r[1]:.2f}/{r[2]:.2f} → #{c[0]:02X}{c[1]:02X}{c[2]:02X}"
              f" clamp={cl}")
        for x in (0.2, 0.5, 0.8, 1.0):
            c, r, cl = color_at(x)
            print(f"  亮度 {x:.1f}: ratio {r[0]:.2f}/{r[1]:.2f}/{r[2]:.2f}"
                  f" → #{c[0]:02X}{c[1]:02X}{c[2]:02X} clamp={cl}")
    ok = all(0.0 <= abs_at(x) <= 1.0 for x in xs) and scale < 5
    print("判定:", "OK" if ok else "!! 曲线异常")
    return ok


if __name__ == "__main__":
    # 场景 1：三档灰阶都记在 60% 亮度，α 依次 0.90 / 0.80 / 0.70（同一亮度 → 一段记录带）
    run(
        "同一亮度三档灰阶（形成记录带）",
        neutrals=[(0.60, 0.90), (0.60, 0.80), (0.60, 0.70)],
        primaries={0: [(0.60, 1.10)], 1: [(0.60, 0.95)], 2: [(0.60, 0.90)]},
        base_a=0.86, ref_b=0.60,
    )
    # 场景 2：四个亮度各记一档灰阶（曲线有形状）
    run(
        "四个亮度（20/40/70/100%）",
        neutrals=[(0.20, 0.35), (0.40, 0.62), (0.70, 0.82), (1.00, 0.95)],
        primaries={0: [(0.40, 0.80), (0.70, 1.02)], 1: [(0.40, 0.70), (0.70, 0.88)],
                   2: [(0.40, 0.66), (0.70, 0.84)]},
        base_a=0.86, ref_b=0.70,
    )
    # 场景 3：手动 α 比所有记录都低（以前会解到亮度 0、倍率顶上限）
    run(
        "手动 α 比最低记录还低",
        neutrals=[(0.30, 0.55), (0.60, 0.80), (0.90, 0.92)],
        primaries={0: [(0.60, 0.90)], 1: [(0.60, 0.85)], 2: [(0.60, 0.80)]},
        base_a=0.40, ref_b=0.60,
    )
    # 场景 4：只有两档灰阶、只有红通道记录（缺通道要退化为 1×）
    run(
        "数据不全（只有两档灰 + 只有红）",
        neutrals=[(0.50, 0.70), (0.85, 0.90)],
        primaries={0: [(0.50, 1.05)]},
        base_a=0.80, ref_b=0.50,
    )
