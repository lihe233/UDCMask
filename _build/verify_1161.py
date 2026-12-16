#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
1.16.1 公共 α 复算：验证「公共 α = 三档最高需求」、只降不升、以及逐通道补偿色。

公式：
    C'_c = 255 + (e_c/α)(C_c − 255)          # 主通道底色是 255
    要求 C'_c ≥ 0  ⇒  α ≥ e_c·(255 − C_c)/255
    公共 α = min(当前 α, max_c 该下限)
"""


def run(name, cur, eff, src=(0, 0, 0)):
    need = []
    for ch in range(3):
        e = eff[ch]
        need.append(float("nan") if e is None else e * (255.0 - src[ch]) / 255.0)
    valid = [x for x in need if x == x]
    need_max = max(valid) if valid else None
    target = cur if need_max is None or need_max < 0.01 else min(cur, need_max)
    raise_to = need_max if (need_max is not None and need_max > cur + 0.005) else None

    ratios = [1.0] * 3
    for ch in range(3):
        e = eff[ch]
        ratios[ch] = (e / target) if (e is not None and target > 0.002) else 1.0
    rgb, short = [], []
    for ch in range(3):
        v = ratios[ch] * src[ch] + (1 - ratios[ch]) * 255.0
        short.append(v < -0.5)
        rgb.append(int(min(255, max(0, v))))

    print(f"\n=== {name} ===")
    print(f"当前 α {cur:.3f} · 三档需求 {eff} · 遮罩色 #{src[0]:02X}{src[1]:02X}{src[2]:02X}")
    print("各通道 α 下限：" + " / ".join("—" if x != x else f"{x:.3f}" for x in need)
          + f" → 公共 α {target:.3f}")
    print("动作：" + ("降到 %.3f（只降不升）" % target if target < cur - 0.005
                     else ("建议提到 %.3f（需确认，不自动）" % raise_to if raise_to else "保持不动")))
    print("倍率 r：" + " / ".join(f"{r:.3f}" for r in ratios))
    print(f"补偿色 #{rgb[0]:02X}{rgb[1]:02X}{rgb[2]:02X} · 补偿量 "
          + " / ".join(f"{rgb[i]-src[i]:+d}" for i in range(3))
          + (" · 撞界补不满：" + ",".join("RGB"[i] for i in range(3) if short[i]) if any(short) else " · 全部落在色域内"))
    ok = target <= cur + 1e-6 and all(0 <= v <= 255 for v in rgb)
    print("判定:", "OK" if ok else "!! 异常")
    return ok


if __name__ == "__main__":
    # 1) 手调 95%，三档 90/80/70 → 应降到 90%，三通道全部补得回来
    run("手调高于最高需求（应降）", 0.95, [0.90, 0.80, 0.70])
    # 2) 手调 86%，需求 90/80/70 → 不许升，只把 80/70 补回来，R 标补不满
    run("手调低于最高需求（只降不升）", 0.86, [0.90, 0.80, 0.70])
    # 3) 遮罩不是纯黑（#141210）→ 下限略低于 e，α 能再低一点
    run("非纯黑遮罩（有下压余量）", 0.95, [0.90, 0.80, 0.70], src=(20, 18, 16))
    # 4) 三档相同 → 公共 α 就是它，颜色不动
    run("三档一致", 0.86, [0.86, 0.86, 0.86])
    # 5) 缺一档
    run("只记了红绿", 0.90, [0.88, 0.80, None])
