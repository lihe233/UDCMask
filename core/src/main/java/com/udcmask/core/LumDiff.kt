package com.udcmask.core

import kotlin.math.abs

/**
 * 遮罩盖上去之后，这块位置**还剩原来多少光**。
 *
 * ## 链路
 *
 * 屏幕上的每一层混合都是在**编码域**做的（8bit sRGB 直接加权，不是线性光加权）：
 *
 *     P = (1−α)·B + α·C            ← 系统真正干的事，[ColorCompare.composite]
 *
 * 人眼看到的是 P 发出来的光，所以要把 P **线性化**之后才是在比"亮不亮"：
 *
 *     Y_B = f(b) · relY(B)
 *     Y_P = f(b) · relY(P)
 *
 * `f(b)` 是"系统亮度 b 对应面板发多少光"的响应，**没有任何接口能读到**。
 * 但它同时出现在分子分母上，比值里直接约掉：
 *
 *     ρ = Y_P / Y_B = relY(P) / relY(B)        ← 与 f(b) 无关，纯可算
 *
 * 这一点是整条算法的地基：**绝对光强算不出，相对衰减比可以精确算出**。
 * 所以这里一切口径都是比值 [ratio]，不提供任何"多少 nits"的数 —— 那种数只能靠
 * 色度计，靠公式硬算出来的一定是错的。
 *
 * ## 为什么必须过这一步
 *
 * 同样 α=0.5、同样的黑遮罩，压在不同底色上，**相对衰减完全不同**：
 *
 *     B=#FFFFFF → P=#808080 → ρ=0.216（衰减 78.4%）
 *     B=#404040 → P=#202020 → ρ=0.281（衰减 71.9%）
 *
 * 差 6.5 个百分点。把白底和灰底标定点的 α 直接混在一起插值，等于把
 * "底色不一样"错当成"亮度不一样"，曲线形状必然是歪的。先统一换算到 ρ，
 * 再拟合，才是在比同一件事。
 *
 * ## 反解
 *
 * [alphaFor] 是上面那个式子的逆：给定目标 ρ 和遮罩色，二分求出需要多大的 α。
 * 单调性由"遮罩比底色暗还是亮"决定，两种方向都处理。
 */
object LumDiff {

    /**
     * 统一换算用的参考底色：中灰 #808080。
     *
     * 不选纯白：纯白 relY=1，ρ 会变成"合成光的绝对值"，暗一点的遮罩瞬间把 ρ 压到 0.05
     * 以下，反解时对 8bit 量化极其敏感；也不选纯黑：relY=0，直接除零。
     * 中灰 relY≈0.216，分子分母都在同一个数量级，反解最稳，也最接近 UI 内容的平均亮度。
     */
    const val REF_BG: Int = 0xFF808080.toInt()

    /** 底色太暗就没有"相对"可言：relY 接近 0 时比值会被量化噪声放大到无意义 */
    private const val MIN_Y = 1e-4f

    /**
     * 遮罩叠在 [bg] 上、不透明度 [alpha] 时，这块位置还剩多少比例的光。
     *
     * 返回 1.0 = 一点没压暗；0.5 = 只剩一半光；NaN = 底色太暗算不了。
     * 注意它只反映**亮度**这一维，色偏不在这里（那是 [ColorCompare.deltaE] 的活）。
     */
    fun ratio(bg: Int, mask: Int, alpha: Float): Float {
        val yb = Lum.relY(bg)
        if (!(yb > MIN_Y)) return Float.NaN
        val p = ColorCompare.composite(bg, mask, alpha.coerceIn(0f, 1f))
        val yp = Lum.relY(p)
        val r = yp / yb
        return if (r.isFinite()) r else Float.NaN
    }

    /** 相对亮度差：−0.216 = 比原来暗了两成出头。正数 = 反而变亮了（遮罩比底色亮） */
    fun delta(bg: Int, mask: Int, alpha: Float): Float {
        val r = ratio(bg, mask, alpha)
        return if (r.isFinite()) r - 1f else Float.NaN
    }

    /**
     * 反解 α：让这块位置的光剩 [target] 比例。
     *
     * [ratio] 对 α 是单调的（遮罩比底色暗就单调降，比底色亮就单调升），所以二分可靠。
     * 目标超出可调范围时如实夹到端点，不假装有解：
     *  - 遮罩比底色暗时，target 接近 1 需要 α≈0，target 低于端点值说明**单层压不到那么暗**；
     *  - 遮罩比底色亮时方向反过来。
     */
    fun alphaFor(bg: Int, mask: Int, target: Float): Float {
        if (!target.isFinite()) return Float.NaN
        if (!(Lum.relY(bg) > MIN_Y)) return Float.NaN
        val r0 = ratio(bg, mask, 0f)
        val r1 = ratio(bg, mask, 1f)
        if (!r0.isFinite() || !r1.isFinite()) return Float.NaN
        val t = target.coerceIn(0f, 4f)
        // 目标已经在 α=0 之外：不用压（或压了也没意义）
        if ((r1 <= r0 && t >= r0) || (r1 > r0 && t <= r0)) return 0f
        // 目标比"全不透明"还极端：单层做不到，给满
        if ((r1 <= r0 && t <= r1) || (r1 > r0 && t >= r1)) return 1f
        var lo = 0f
        var hi = 1f
        // 24 次二分：区间压到 6e-8，远小于 8bit 一个码值对应的 α 分辨率
        for (i in 0 until 24) {
            val mid = (lo + hi) * 0.5f
            val r = ratio(bg, mask, mid)
            if (!r.isFinite()) return Float.NaN
            val below = if (r1 <= r0) r > t else r < t
            if (below) lo = mid else hi = mid
        }
        return ((lo + hi) * 0.5f).coerceIn(0f, 1f)
    }

    /**
     * 8bit 量化意义上"这个 α 到底还能不能分辨"。
     *
     * 遮罩和底色差得少、α 又极小时，合成结果可能四舍五入回原色（ρ 正好 = 1），
     * 曲线在这里会出现一段假的平台。这个函数给 UI 判断"值虽小但确实有效"用。
     */
    /** 诊断文案：把一条标定点在光强口径上摊开，曲线看着不对时能一眼定位 */
    fun describe(bg: Int, mask: Int, alpha: Float): String {
        val r = ratio(bg, mask, alpha)
        if (!r.isFinite()) return "底色 ${ColorHex.of(bg)} 太暗，算不出相对光强"
        val p = ColorCompare.composite(bg, mask, alpha)
        return "${ColorHex.of(bg)} + ${ColorHex.of(mask)}@${String.format("%.2f%%", alpha * 100f)}" +
            " → ${ColorHex.of(p)} · 剩光 ${String.format("%.1f%%", r * 100f)}"
    }
}
