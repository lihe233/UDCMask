#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""1.16.2：颜色补偿先行 → 公共 α 取三档最低 → 亮度曲线以(当前亮度, 公共α)为 1 倍基准。"""

def interp(pts, x):
    if not pts: return 0.0
    x = min(1.0, max(0.0, x))
    if x <= pts[0][0]: return pts[0][1]
    if x >= pts[-1][0]: return pts[-1][1]
    for i in range(1, len(pts)):
        x0, y0 = pts[i-1]; x1, y1 = pts[i]
        if x0 <= x <= x1:
            k = 0 if x1-x0 < 1e-4 else (x-x0)/(x1-x0)
            return y0 + (y1-y0)*k
    return pts[-1][1]

def run(name, neutrals, primaries, cur, ref_b, src=(0,0,0)):
    # neutrals: [(bright, alpha)]；primaries: [(ch, bright, eff)]
    needed = sorted(neutrals + [(0.0, 0.0)])
    ref_needed = max(0.02, interp(needed, ref_b))
    ch = {}
    for c, b, e in primaries:
        norm = e if b is None else e * ref_needed / max(0.02, interp(needed, b))
        ch.setdefault(c, []).append(norm)
    ch_eff = {c: sum(v)/len(v) for c, v in ch.items()}
    need = {c: e * (255 - src[c]) / 255 for c, e in ch_eff.items()}
    base = min(cur, max(0.02, min(need.values()))) if need else cur
    ratios = {c: (need_c/base if base > 0.002 else 1.0) for c, need_c in need.items()}
    cols = {}
    for c, e in ch_eff.items():
        v = (e/base)*src[c] + (1-e/base)*255
        cols[c] = int(min(255, max(0, v)))
    alpha_at = lambda b: base * interp(needed, b) / ref_needed

    print(f"\n=== {name} ===")
    print(f"当前 α {cur:.2f} @亮度{ref_b:.0%} · 中性档需要 {ref_needed:.2f}")
    print("三档浓度(归一化到当前亮度)：" + " ".join(f"{'RGB'[c]} {ch_eff[c]:.2f}" for c in sorted(ch_eff)))
    print("各通道 α 下限：" + " ".join(f"{'RGB'[c]} {need[c]:.3f}" for c in sorted(need)) + f" → 公共 α {base:.3f}")
    print("补偿色：" + " ".join(f"{'RGB'[c]} {cols[c]}({(cols[c]-src[c]):+d})" for c in sorted(cols)))
    print("曲线采样：" + "  ".join(f"{b:.0%}→{alpha_at(b):.3f}" for b in (0.1,0.3,0.6,0.9,1.0)))
    print("判定:", "OK" if base <= cur + 1e-6 else "!! 高于手调")

if __name__ == "__main__":
    # 用户场景：都在 60% 亮度记；白 0.9，红 0.4，绿 0.85，蓝 0.8
    run("白0.9 / 红0.4（同亮度）", [(0.6,0.9)], [(0,0.6,0.4),(1,0.6,0.85),(2,0.6,0.8)], 0.9, 0.6)
    # 红是在暗光(20%)下记的 0.4：归一化后应该被抬到 0.9 附近，不再误判
    run("红在20%亮度记的0.4（应被归一化）", [(0.2,0.35),(0.6,0.9)],
        [(0,0.2,0.4),(1,0.6,0.85),(2,0.6,0.8)], 0.9, 0.6)
    # 三档接近
    run("三档接近 0.88/0.86/0.85", [(0.6,0.9)], [(0,0.6,0.88),(1,0.6,0.86),(2,0.6,0.85)], 0.9, 0.6)
    # 非纯黑遮罩有下压余量
    run("遮罩 #141210", [(0.6,0.9)], [(0,0.6,0.88),(1,0.6,0.86),(2,0.6,0.85)], 0.9, 0.6, (20,18,16))
