package com.udcmask.core

import android.graphics.Color
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 分通道校色：每通道一个 α（e_c）→ 一个公共 α → 一组补偿色。
 *
 * ## 三个 e_c 从哪来
 *
 * 单层半透明叠加里 α 确实是同一个数：
 *
 *     P_c = (1−α)·B_c + α·C_c        Δ_c = P_c − B_c = α·(C_c − B_c)
 *
 * 所以在代码域里「用截屏反推每通道 α」必然只解回 α 本身（e_c ≡ α）；
 * 三通道真正不同的地方在**发光**（UDC 区像素结构对 R/G/B 的透过率不同），
 * 屏下模组只读 Y 平面、又没有第二块参考区域可比，物理量不到。
 *
 * 但这不等于没有输入：三个 α 本来就可以各自给。用户在**纯红 / 纯绿 / 纯蓝**
 * 三档底色下各调一次「看不见接缝」，那三个数就是三通道各自的 e_c ——
 * 记录后经用户确认写入 [MaskConfig.needAlphas]，不用手填，也不需要额外开关。
 *
 * ## 用颜色换透明度
 *
 * 每通道给一个自己的 α（e_c），公共 α 取其中最大的，再逐通道反解遮罩色
 * （以参考底色白 B=255 为基准，结果不依赖实际底色）：
 *
 *     C_c = 255·(1 − e_c/α)
 *
 * 需求最大的那色 C=0（纯黑），其余通道 C>0 —— 也就是「往白退一点」，
 * 把那条通道原本被多压的光补回来。代回 SRC_OVER 得 `out_c = B_c(1 − e_c)`：
 * 三通道各自贴住自己的 e，α 被约掉。
 *
 * ## 口径不设选项，由式子唯一确定
 *
 * 一律 `α = max(e)`、`C_c = 255(1 − e_c/α)`：
 *
 * - α 再小，最难那色解出负 C（比黑更黑，物理不存在）；
 * - α 再大，三色一起更暗，纯黑画面上还会多做一块亮斑（P=α·C），没有收益。
 *
 * 注意渲染端 A 字节只有 8 位，α 只能落在 n/255 这一档上，所以实现里是**向上取整**
 * （`α ≥ max(e)` 是硬约束；四舍五入会让淡遮罩欠补偿 20% 以上，见 [recommend] 里的说明）。
 *
 * 三个 e_c 来自「纯红 / 纯绿 / 纯蓝三档底色下各自调出的不透明度」——
 * 记录后经用户确认写入 [MaskConfig.needAlphas]；三档 α 相同 ⇒ C 全 0（纯黑），
 * 那是「三色无差别」的正确结果，不需要任何开关。
 *
 * [recommend] 在可行区间里扫描，挑残余 ΔE 最小、且尽量低的 α₂；
 * 区间为空时如实报出撞的是哪个通道、需要多少，绝不假装有解。
 *
 * ## 灰阶单独走亮度曲线
 *
 * 白/浅灰/中灰/灰/深灰/黑三通道等比，不提供分通道信息，硬塞进最小二乘
 * 只会把红绿蓝的隔离读数稀释掉，所以这里只按 `gray` 标记把它们排除在外；
 * 灰阶自己的 e(亮度) 曲线由 `DualCurve` 的亮度曲线负责，不在这里重复算一遍。
 */
object ChannelCalib {


    /** 一档标定点反推出的「等效强度」与主通道 */
    data class Demand(
        val label: String,
        val bg: Int,
        val channel: Int,          // 主通道 0/1/2
        val alpha: Float,          // 当时调的 α
        val eff: Float,            // 等效强度 e_c（倍率口径，可 >1）
        val delta: FloatArray,     // 逐通道 Δ
        val mask: Int,             // 当时的遮罩色
        val gray: Boolean,         // 中性灰阶 → 走亮度曲线，不参与分通道
        val lum: Float,            // 0..1 相对亮度（从底色编码换算的理论值）
        /** 摄像头实测相对照度（NaN = 没测）。亮度曲线的纵轴只认它，不认 [lum] */
        val lux: Float = Float.NaN,
        /**
         * 记录这一档时的**系统屏幕亮度**（NaN = 读不到）。
         *
         * 色度配平必须先把三档折算到同一个亮度再比：屏幕暗的时候本来就要求更浓，
         * 若三档是在不同亮度下调的，e 的差值里就混进了「暗环境补充」这一项，
         * 全算成色偏会把补偿色配歪。
         */
        val bright: Float = Float.NaN,
    )

    /** 亮度曲线上的一个灰阶点 */
    /** 自动推荐目标 α₂ 的完整决策 */
    data class Recommendation(
        val alpha: Float,           // 推荐 / 采用的目标 α₂
        val minEff: Float,          // 三档等效强度里的最小值（最省的那个通道 = 公共 α）
        /** 计算时主页正在用的不透明度：建议值跟它比，才知道是「降」还是「升」 */
        val currentAlpha: Float = 0.86f,
        val feasible: Boolean,      // 逐通道解是否全部落在色域内
        val color: Int,             // 通用折中色（默认应用，全部标定点残余最小）
        val base: Int,              // 补偿量的基准色（标定点遮罩色均值）
        val compensation: FloatArray,        // color − base，即 +12/+8/+9 那种读数
        /**
         * 每个通道要的浓度（缺档的通道按三档最高需求填 → C_c=0，不往画面加光）。
         * [DualCurve] 用它反解遮罩色，必须与本函数内解 C 的口径完全一致。
         */
        val needByCh: FloatArray,
        val demands: List<Demand>,
        val meanDE: Float,
        val maxDE: Float,
        val note: String,
    )

    /** 该标定点认可的观感色：有截屏实测就用实测，否则用理想合成值 */
    private fun observed(s: CalibSample): Int = s.observed()

    /**
     * 正向模型：真实渲染就这一条式子 —— 一个 α 乘在 C 上，没有分通道 α。
     *
     *     P_c = (1−α)·B_c + α·C_c
     */
    fun forward(bg: Int, fg: Int, alpha: Float): Int {
        val e = alpha.coerceIn(0f, 1f)
        // 与真实合成/ ColorCompare.composite 同一取整口径：四舍五入，而不是截断
        return Color.rgb(
            ((1f - e) * channel(bg, 0) + e * channel(fg, 0)).roundToInt().coerceIn(0, 255),
            ((1f - e) * channel(bg, 1) + e * channel(fg, 1)).roundToInt().coerceIn(0, 255),
            ((1f - e) * channel(bg, 2) + e * channel(fg, 2)).roundToInt().coerceIn(0, 255),
        )
    }

    // ------------------------------------------------------------------
    // ② 等效强度 / 灰阶分组
    // ------------------------------------------------------------------

    /**
     * 纯红 / 纯绿 / 纯蓝底色 → 主通道下标；其它（含灰阶）返回 -1。
     *
     * 这三档是唯一能"单通道标定"的底色：铺纯红时只有 R 子像素发光，记下来的
     * 不透明度就是红通道自己的需求 —— 记录后经用户确认写入 [MaskConfig.needAlphas]。
     */
    fun pureChannel(bg: Int): Int = (0..2).firstOrNull { ch ->
        channel(bg, ch) >= 200 && (0..2).all { it == ch || channel(bg, it) <= 30 }
    } ?: -1

    private fun isGray(bg: Int): Boolean {
        val r = channel(bg, 0); val g = channel(bg, 1); val b = channel(bg, 2)
        return abs(r - g) <= 3 && abs(g - b) <= 3 && abs(r - b) <= 3
    }

    /**
     * 底色 → 线性相对亮度（真实光强，去 gamma）。
     *
     * 以前这里是 `0.2126·R + 0.7152·G + 0.0722·B` 直接吃 sRGB 编码值，
     * 得到的是 luma（Y′）不是光强：编码 128 实际只有 21.6% 的光，却被算成 50%，
     * 暗部整体高估 2.3 倍。灰阶曲线和颜色曲线的横轴都吃这个值，
     * 所以暗端形状一直是错的。现在统一走 [Lum.relY]。
     */
    private fun lumOf(bg: Int): Float = Lum.relY(bg)

    /** 每档底色只保留最后一次记录；纯色底归到主通道，灰阶归到亮度组 */
    fun demands(samples: List<CalibSample>): List<Demand> {
        val latest = LinkedHashMap<Int, CalibSample>()
        for (s in samples) latest[s.bg and 0xFFFFFF] = s
        return latest.values.map { s ->
            val b = s.bg
            val c = s.color
            // 纯黑档不再被特殊对待：它就是灰阶最暗的一档，和其它档一样按记录值反推。
            // （标定工具态下不做暗场抑制，这一档的 α 是用户实打实调出来的。）
            val p = observed(s)
            val d = FloatArray(3) { (channel(p, it) - channel(b, it)).toFloat() }
            val pure = pureChannel(b).takeIf { it >= 0 }
            val ch = pure ?: (0..2).maxByOrNull { abs(d[it]) } ?: 0
            val denom = (channel(b, ch) - channel(c, ch)).toFloat()
            val eff = when {
                abs(denom) > 8f -> (-d[ch] / denom).coerceIn(0f, 4f)
                else -> s.alpha
            }
            Demand(
                label = TestBackdrop.nameOf(b),
                bg = b,
                channel = ch,
                alpha = s.alpha,
                eff = eff,
                delta = d,
                mask = c,
                gray = isGray(b),
                lum = lumOf(b),
                lux = if (s.hasLux()) s.lux else Float.NaN,
                bright = s.brightness,
            )
        }
    }

    // ------------------------------------------------------------------
    // ③ 基准色
    // ------------------------------------------------------------------

    /** 基准色：所有彩色标定点当时用的遮罩色均值，补偿量就是相对它调了多少 */
    private fun baseColor(ds: List<Demand>): Int {
        val c = ds.filter { !it.gray }
        if (c.isEmpty()) return 0
        return Color.rgb(
            (c.sumOf { channel(it.mask, 0) } / c.size).coerceIn(0, 255),
            (c.sumOf { channel(it.mask, 1) } / c.size).coerceIn(0, 255),
            (c.sumOf { channel(it.mask, 2) } / c.size).coerceIn(0, 255),
        )
    }

    // ------------------------------------------------------------------
    // ④ 自动推荐 α₂
    // ------------------------------------------------------------------

    /**
     * 三通道各自的 e_c → 一个公共 α → 三个遮罩色 C_c，**一次算完**。
     *
     *     e_c = need_c                   该通道要的浓度（未设的跟随公共 α）
     *     α   = max(e_c)                 唯一能同时满足三通道的 α
     *     C_c = 255·(1 − e_c/α)          需求最大那色 C=0，其余往白退
     *
     * 为什么 α 只能是 max(e)：单层遮罩只有一个透射系数 (1−α) 供三通道共用。
     * 比 max(e) 小 → 最难那色解出负 C（比黑更黑，物理不存在）；比它大 → 三色一起
     * 更暗、黑底上还会多做出一块亮斑（P=α·C），没有任何收益。所以这不是"选一个口径"，
     * 是唯一解。
     *
     * 三色相同 ⇒ C=(0,0,0)、α 保持当前值：**「没有色差」的正确结果**，不是算失败。
     * 有差值 ⇒ 三个颜色值与 α 同时写进配置，代回 SRC_OVER 得 `out_c = B_c(1−e_c)`，
     * 三通道各自贴住自己的需求（α 在式子里被约掉）。
     */
    fun recommend(
        samples: List<CalibSample>,
        darkSuppress: Boolean = true,
        /** 主页当前实际在用的不透明度：未设通道拿它顶上，等于「三色一样狠」 */
        currentAlpha: Float = 0.86f,
        /** 三通道各自的不透明度（红/绿/蓝），0 = 未设。见 [MaskConfig.needAlphas] */
        need: FloatArray? = null,
    ): Recommendation? {
        val used = samples
        val ds = demands(used)
        // 公共 α 与 C 都要用「真正写得进像素」的那一档：A 字节只有 8 位，
        // 按 90.2% 解、按 230/255=90.196% 画，三色会一起偏零点几个码值。
        val cur = ((currentAlpha.coerceIn(0f, 1f) * 255f).roundToInt().coerceIn(0, 255)) / 255f
        val want = FloatArray(3) { c ->
            val v = need?.getOrNull(c) ?: 0f
            if (v.isFinite() && v > 1e-4f) v.coerceIn(0f, 1.2f) else 0f
        }
        val set = want.filter { it > 0f }
        // 没有任何通道压暗量（没记录过纯红/纯绿/纯蓝）⇒ 没有三原色色差信息。
        // 必须返回 null：以前这里照常返回「α=当前 α、C=0」的伪结果，导致
        // DualCurve.universal 永远非空、applyUniversal 的「只有灰阶不接管曲线」分支成为死代码。
        if (set.isEmpty()) return null
        val maxW = set.max()
        val cappedByOne = maxW > 1f
        // 要压得比全黑还狠（e>1）物理上不存在：α 顶到 100%，该通道 C=0 已经是极限。
        //
        // α 必须**向上**取整到 n/255，绝不能四舍五入：渲染端的 A 字节只有 8 位
        // （MaskRenderer.withAlpha 按 roundToInt 量化），而 C_c = 255(1−e_c/α) 要求 α ≥ max(e)
        // 才解得出非负 C。四舍五入会把 0.5%（=1.275 码）砍成 1 码 = 0.392%，比需求小 21.6%，
        // 绿/蓝两档解出负 C 被钳成 0、实际只压到 α —— 表现就是「切到绿色明显补偿不够」。
        // α 越淡这个相对误差越大（1 码时最多差一半），所以只能进、不能舍。
        // 减 1e-4 是躲浮点误差：0.2×255 = 51.0000008 不能被抬成 52 码。
        val alpha2 = (ceil(min(1f, maxW) * 255f - 1e-4f).toInt().coerceIn(1, 255)) / 255f
        // 未设的通道用公共 α 顶上 → C=0，一个码值的光都不加。
        //
        // e 保留原值不裁：α 向上取整后恒 ≥ max(e)，C_c = 255(1−e_c/α) 不会为负，
        // 三通道各自贴住自己的需求。唯一会解出负 C 的是「要压得比全黑还狠」（e>1、α 顶到
        // 100%）那一档，被钳成 0 —— 那是物理极限，如实保留。
        val e = FloatArray(3) { c -> if (want[c] > 0f) want[c] else alpha2 }
        val ex = FloatArray(3) { c -> 255f * (1f - e[c] / alpha2) }
        val color = rgb(ex)
        val base = baseColor(ds)

        // ΔE 只在**有实测合成色**的标定点上算。没有实测时 observed() 就是按记录参数
        // 自洽算出来的值，拿它比一定是 0.00 —— 那是自证，不是"校得完美"。
        val deList = used.filter { it.hasMeasurement() }
            .map { s -> ColorCompare.deltaE(forward(s.bg, color, alpha2), observed(s)) }
        val mean = if (deList.isEmpty()) Float.NaN else deList.average().toFloat()
        val mx = deList.maxOrNull() ?: Float.NaN

        val names = charArrayOf('R', 'G', 'B')
        // ---- 逐通道验算：目标（实测/记录） vs 这组 (α, C) 的预测 ----
        val chTable = used.filter { !isGray(it.bg) && it.hasMeasurement() }.joinToString("\n") { sm ->
            val t = observed(sm)
            val p = forward(sm.bg, color, alpha2)
            "  " + TestBackdrop.nameOf(sm.bg) + "  " + (0..2).joinToString("  ") { c ->
                val d = channel(p, c) - channel(t, c)
                names[c] + " " + channel(t, c) + "→" + channel(p, c) +
                    if (abs(d) < 0.5f) "(精确)" else "(偏" + d + ")"
            }
        }
        val chTxt = if (chTable.isNotEmpty()) "\n【逐通道验算】目标 → 这组 α/C\n" + chTable else ""

        // ---- 跨内容亮度对照：C 固定不动时会偏多少 ----
        //     实际 out_c = g(1−α) + C_c·α,  目标 out_c = g(1−e_c),  偏差 = (255−g)(α−e_c)
        // 白底恒 0，底色越暗偏得越多。运行时 effectiveColor() 会把 C_c 按 B_c/255 缩放，
        // 代回得 out_c = B_c(1−e_c)，这些偏差全部归零 —— 本表只是「不跟随会有多糟」的对照。
        val effCh = FloatArray(3) { c -> ds.firstOrNull { !it.gray && it.channel == c }?.eff ?: Float.NaN }
        val driftTxt = if (effCh.any { it.isNaN() }) "" else {
            "\n【跨内容亮度】同一组 α/颜色，换不同亮度的中性底会偏多少（目标 = 逐通道需求）\n" +
                listOf(255, 128, 64, 0).joinToString("\n") { g ->
                    val bg = Color.rgb(g, g, g)
                    val got = forward(bg, color, alpha2)
                    "  " + String.format("%3d 灰  ", g) + (0..2).joinToString("  ") { c ->
                        val d = channel(got, c) - g * (1f - effCh[c])
                        names[c] + if (abs(d) < 0.5f) "  精确" else String.format(" %+5.1f", d)
                    }
                } +
                "\n  → 这是「C 固定不动」的对照值；实际 C 按 B 等比缩放，" +
                "out=B(1−e)、各档归零"
        }

        val bs = ds.map { it.bright }.filter { it.isFinite() && it > 0.01f }
        val spread = if (bs.size >= 2) bs.max() - bs.min() else 0f
        val brightWarn = if (bs.size >= 2 && spread >= 0.05f) {
            "\n注意：标定时的屏幕亮度不一致（" +
                bs.joinToString("/") { "${(it * 100f).toInt()}%" } +
                "，跨度 ${(spread * 100f).toInt()}%）。差值里混了亮度因子，不全是色偏 —— " +
                "想单独看色度，请在同一个亮度下重调这三档。"
        } else ""

        val compare = when {
            alpha2 < cur - 0.005f -> "公共 α ${pct(alpha2)}（比当前 ${pct(cur)} 浅：三色都够用，不必更浓）"
            alpha2 > cur + 0.005f -> "公共 α ${pct(alpha2)}（比当前 ${pct(cur)} 浓：最狠那色本来就要这么多）"
            else -> "公共 α ${pct(alpha2)}（与当前一致）"
        }
        val note = buildString {
            append(compare).append("\n")
            for (c in 0..2) {
                append("  ").append(names[c]).append("  ")
                append(if (want[c] > 0f) "你要 " else "未设·跟随 ")
                append(pct(e[c])).append("  →  C ").append(channel(color, c))
                if (want[c] > 1f) append("   （要 ").append(pct(want[c])).append("，α 顶到 100% 仍是极限）")
                append("\n")
            }
            append("α = max(e)、C_c = 255(1−e_c/α)：公共不透明度与三个颜色值是同一次算出的。")
            // α 向上取整后比 max(e) 多出来的那一截：淡遮罩时一码占比很大，必须说清楚，
            // 否则用户看到「我要 0.50% → α 0.78%」会以为补偿变浓了（其实颜色已同步反解）
            val up = alpha2 - min(1f, maxW)
            if (up > 1e-4f) {
                append(
                    "\nα 按 8bit 向上取整到 ${(alpha2 * 255f).roundToInt()}/255 = ${pct(alpha2)}" +
                        "（max(e) = ${pct(maxW)}）：渲染端 A 字节只有 8 位，取整只能进不能舍，" +
                        "否则最难那色解出负 C、补偿不够。颜色已按这个 α 反解，三通道实际补偿量不变。",
                )
            }
            if (color and 0xFFFFFF == 0) {
                append("\n三色一样 ⇒ C 全 0（纯黑）、一个码值的光都不加。")
                append("要让颜色出来，就在纯红/纯绿/纯蓝三档底色下各调一次不透明度并记录。")
            }
            if (cappedByOne) append("\n注意：有通道要求 >100%，单层遮罩做不到，只能顶到 100%。")
        } + chTxt + driftTxt + brightWarn + "\n" + if (darkSuppress) {
            "OLED 暗场：常驻运行期纯黑画面会把 α 缩到 0；校色页铺着底色时不抑制，纯黑档照常校色。"
        } else {
            "OLED 暗场抑制已关闭：纯黑画面会出现 P=α·C 的亮斑，这不是屏幕本身的色差。"
        }

        return Recommendation(
            alpha = alpha2,
            minEff = e.minOrNull() ?: 0f,
            currentAlpha = cur,
            // 可行区间只看需求是否超过 100%：α 已向上取整到 n/255、恒 ≥ max(e)，
            // 三通道都解得出非负 C，不存在「8bit 取整导致压不到位」这回事
            feasible = !cappedByOne,
            color = color,
            base = base,
            compensation = FloatArray(3) { (channel(color, it) - channel(base, it)).toFloat() },
            needByCh = e,
            demands = ds,
            meanDE = mean,
            maxDE = mx,
            note = note,
        )
    }




    // ------------------------------------------------------------------







    private fun rgb(v: FloatArray): Int = Color.rgb(
        v[0].roundToInt().coerceIn(0, 255),
        v[1].roundToInt().coerceIn(0, 255),
        v[2].roundToInt().coerceIn(0, 255),
    )




    private fun channel(c: Int, ch: Int): Int = when (ch) {
        0 -> Color.red(c); 1 -> Color.green(c); else -> Color.blue(c)
    }

    fun pct(a: Float): String = String.format("%.2f%%", a * 100f)

}
