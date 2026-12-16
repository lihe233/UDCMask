package com.udcmask.core

import android.graphics.Color
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * 双曲线校色引擎。
 *
 * ## 两件事，各管一层
 *
 * **① 基础补偿（算一次，之后固定）**
 * 纯红 / 纯绿 / 纯蓝三档各自只点亮一个子像素，量到的等效强度 `e_c` 就是那个通道
 * 需要的浓度。[ChannelCalib.recommend] 由三档反推出**公共不透明度 α**（取最高需求，
 * 最难那色 C=0、其余用颜色退回，参考底色上三色精确）和**逐通道颜色补偿** C。
 * 应用之后 C 不再随亮度变，只按底色等比缩放（[MaskConfig.effectiveColor]），
 * 于是任意底色上 `out_c = B_c(1−e_c)`，逐通道精确、α 只会一致压暗。
 *
 * **② 亮度曲线（只跟随屏幕实际发光）**
 * 白→浅灰→中灰→灰→深灰→黑这些中性底，每个点都记了「当时的屏幕亮度 + 调好的 α」。
 * 同一发光量下铺不同灰阶会得到一小段 α（记录带），曲线的值取这段带的中位，
 * 输出**限制在记录到的最低和最高之间**，绝不外插。
 *
 * 横轴是**这块实际发光的 Y = 系统亮度 × f(底色)**，不是单纯的亮度滑条值：
 * 同一屏幕亮度下，白底和黑底的发光差几倍，混在一个横坐标上就永远对不上。
 * 左端不给 (0,0) 锚点 —— 面板最暗也有 1/255 的发光，那是平台不是 0；
 * 画面纯黑（子像素全灭）导致的 α→0 归 [DarkScene] 暗场抑制，两条轴各管一件事。
 *
 * 运行时：`α = 主页 α × k(Y)`，在基准发光量处 k=1，
 * 所以它只在用户手调的那个值上下跟随，不会把遮罩整体加浓。
 *
 * ## 不设选项
 *
 * 「有实测就逐通道补偿、没实测就纯黑」「α = max(e)」「横轴用 Y」「先颜色后亮度」
 * 都是**由数据和物理唯一确定的**，不是偏好。所以这里没有开关，只有一条自动降级链。
 */
object DualCurve {

    /** 颜色曲线上的一个点：某彩色底在内容亮度 L 处的等效强度 */
    data class ColorPoint(
        val label: String,
        val bg: Int,
        val lum: Float,
        val eff: Float,
        val channel: Int,
        val delta: Float,
        /**
         * 记录这一刻的**系统屏幕亮度**。
         *
         * [lum] 是底色自身的（真实）亮度，[bright] 是屏幕亮度，两者不是一回事：
         * 同一个底色铺在 30% 和 90% 屏幕亮度下，lum 相同、bright 差三倍。
         * 图上的横轴统一用 bright，所以这条曲线必须带上它，否则会和亮度曲线不同轴。
         */
        val bright: Float = Float.NaN,
    )

    /** 亮度曲线上的一个记录：某中性底在屏幕亮度 [bright] 处调好的 α（含同亮度记录带） */
    data class BrightPoint(
        val label: String,
        val bg: Int,
        val lum: Float,
        val bright: Float,
        val alpha: Float,
        val lo: Float,
        val hi: Float,
    )

    /** 记录带：同一屏幕亮度下，不同灰阶记录出来的 α 区间 */
    data class BandPoint(val bright: Float, val lo: Float, val hi: Float)

    /** 一组通用的基础补偿值 */
    data class Universal(
        val color: Int,                 // 通用折中色（默认应用）
        val alpha: Float,               // 公共 α₀（默认 = 三档最高需求，最难那色 C=0）
        val minEff: Float,              // 三档需求里最低的那个（字段名沿用旧版，仅作展示）
        val feasible: Boolean,          // 推荐值是否落在色域可行区间
        val compensation: FloatArray,   // 折中色相对基准色的 R/G/B 补偿量
        val meanDE: Float,
        val maxDE: Float,
        val note: String,
        /** 主页当前在用的 α：建议值以它为参照，二者是同一个物理量 */
        val currentAlpha: Float = 0.86f,
        /** 三通道各自要的浓度 e（就是写进 α/C 的那三个数） */
        val channelEff: FloatArray = FloatArray(3) { Float.NaN },
        /** 纯色档记录时用的 α（只作报告展示；没记录就是 NaN） */
        val channelRecAlpha: FloatArray = FloatArray(3) { Float.NaN },
        /** 标定时用的原始遮罩色（补偿量相对它计算） */
    )

    data class Model(
        val colorPoints: List<ColorPoint>,
        val brightPoints: List<BrightPoint>,
        /** 画图用：(屏幕亮度, 归一化等效强度) —— 颜色补偿需求，与主曲线同轴 */
        val colorLine: List<Pair<Float, Float>>,
        /** 画图用：(屏幕亮度, α) —— 主曲线 */
        val brightLine: List<Pair<Float, Float>>,
        /**
         * 画图用：(系统屏幕亮度, 摄像头实测相对光强，已归一化到本机峰值)。
         *
         * **只认摄像头实测**（[ScreenLum]）。以前这条线是拿底色 hex 的 relY 反算的，
         * 说白了只是"当时铺了多亮的底色"，跟屏幕真正发出多少光差着一整套面板响应，
         * 名字叫"实测"其实一天也没测过 —— 现在没测过就空着，不再画假线。
         *
         * 横轴是系统亮度：它是全屏唯一统一、唯一可比的标量（不同区域像素内容不同，
         * 分区亮度根本没法互相参照）。纵轴才是实测的光。
         */
        val lumLine: List<Pair<Float, Float>> = emptyList(),
        /** 实测点拟合出的面板 γ（`f(b)≈b^γ`）；点不够时为 NaN */
        val luxGamma: Float = Float.NaN,
        /** 记录带：曲线允许的波动区间 */
        val band: List<BandPoint>,
        /** 可直接写进 MaskConfig.curve；没有灰阶点时为空 */
        val curve: List<CurvePoint>,
        val universal: Universal?,
        val hasBrightnessCurve: Boolean,
        /** 有没有真正的色差信息（三通道 α 不同）。false = 颜色纯黑，一个码值的光都不加 */
        val hasColorInfo: Boolean,
        val note: String,
        /** 归一化基准发光量（曲线 k=1 的那一格） */
        val refBrightness: Float,
        /** 没有 universal（未做三原色校色）时展示用的当前遮罩色 */
        val fallbackColor: Int = 0xFF000000.toInt(),
    )

    /** 两位小数，统一所有 α / 亮度读数口径 */
    fun pct(v: Float): String = String.format("%.2f%%", v * 100f)

    private data class Bucket(val x: Float, val mean: Float, val lo: Float, val hi: Float, val n: Int)

    fun build(
        samples: List<CalibSample>,
        /** 主页当前在用的不透明度：基础补偿与亮度曲线都以它为基准 */
        alphaBase: Float = 0.86f,
        darkSuppress: Boolean = true,
        /** 还没有基础补偿色时，曲线点上沿用哪一份遮罩色 */
        fallbackColor: Int = 0xFF000000.toInt(),
        /** 应用这一刻的屏幕亮度，作为 k=1 的基准 */
        refBrightness: Float = 0.5f,
        /**
         * 摄像头测光记录：(系统亮度, 相对照度)。
         *
         * 这是亮度曲线纵轴**唯一**的实测来源。标定点里也可能带 lux，但那是"记录那一档
         * 时顺手测的"，覆盖率取决于用户当时有没有点测光；独立记录是专门扫亮度扫出来的，
         * 更成体系。有独立记录就优先用它。
         */
        luxReadings: List<Pair<Float, Float>> = emptyList(),
        /**
         * 三通道各自的不透明度（红/绿/蓝，[MaskConfig.needAlphas]），0 = 未设。
         *
         * 由 [ChannelCalib.recommend] 一次算出公共 α 与三个 C：α = max(e)、
         * C_c = 255(1 − e_c/α)。三个都未设 ⇒ 三色同浓度 ⇒ C 全 0（纯黑）。
         */
        need: FloatArray? = null,
    ): Model {
        // 每档底色只认最后一次手动记录
        val latest = LinkedHashMap<Int, CalibSample>()
        for (s in samples) latest[s.bg and 0xFFFFFF] = s
        val list = latest.values.toList()

        // 这里**不设任何下限**：α 由标定数据算出，算出 0.2% 就是 0.2%。
        // 历史包袱：曾经兜底 2%（注释还写着 0.3%，两边都不对），用户手调到 0.3%
        // 一点「应用」就被抬回 2%，看上去就是"越往低拖、它反而越大"。
        val baseA = alphaBase.coerceIn(0f, 1f)

        // 底色 → 当时的屏幕亮度（NaN = 读不到）
        val brightOf = HashMap<Int, Float>()
        for (s in list) brightOf[s.bg and 0xFFFFFF] = if (s.hasBrightness()) s.brightness else Float.NaN

        /**
         * 曲线的横轴取值：**这块实际发光 Y = 系统亮度 × relY(底色)**。
         *
         * 以前整条链路的横轴都是系统亮度，于是"白底 80%"和"灰底 80%"被当成同一个点，
         * 实际发光差了 4 倍多，拟合只能取折中——这就是低亮度下怎么调都对不上的根。
         * 换成 Y 之后，所有 (内容, 亮度) 组合落在同一根轴上，一条曲线覆盖所有底色。
         *
         * 白底 relY=1 时 Y ≡ 亮度，所以纯白底的旧记录不受影响。
         */
        val axisOf: (Float, Int) -> Float = { b, bg -> LumAxis.yOf(bg, b) }

        // 参考亮度 = **记录时的中位亮度**，不是「点应用这一刻的实时亮度」。
        //
        // 以前用实时亮度，导致同一批标定点、同样的参数，在蓝色底和红色底上各点一次
        // 「生成曲线」，结果不一样：铺满整屏的蓝/红会让自动亮度、甚至环境光读数变一点，
        // 实时亮度一抖，折算基准就跟着抖。改成从数据里取，模型只由 (样本, α, 开关) 决定，
        // 同一批数据无论当前画面是什么颜色，生成出来的曲线必须逐字节相同。
        val dsAll = ChannelCalib.demands(list)
        // 优先用中性档（亮度曲线的主角）的亮度；没有中性档才退回全部样本
        val neutralB = dsAll.filter { it.gray && !DarkScene.isOff(it.bg) }
            .mapNotNull { d ->
                brightOf[d.bg and 0xFFFFFF]?.takeIf { it.isFinite() }?.let { axisOf(it, d.bg) }
            }
        val dataBright = (if (neutralB.isNotEmpty()) neutralB else
            list.mapNotNull {
                if (it.hasBrightness()) axisOf(it.brightness, it.bg) else null
            }).sorted()
        val refB = when {
            dataBright.isNotEmpty() -> dataBright[dataBright.size / 2]
            refBrightness.isFinite() -> refBrightness.coerceIn(0f, 1f)
            else -> 0.5f
        }

        // ---- ① 三档需求：先折算到同一屏幕亮度，再交给 recommend 定公共 α ----
        //
        // 三原色常常是在不同屏幕亮度下记的：暗光里红色记 40%、亮光下白色记 90%，
        // 直接比这两个数会把「亮度差」错当成「颜色差」。所以先用中性档的亮度曲线
        // 把每档需求折算到当前亮度，再横向比较。
        val rec = ChannelCalib.recommend(
            list, darkSuppress = darkSuppress, currentAlpha = baseA, need = need,
        )
        val ds = dsAll

        // 统一补偿色：后面「光强口径」反解 α 要用它当遮罩色，所以先定下来
        val srcColor = rec?.let { if (it.base != 0) it.base else fallbackColor } ?: fallbackColor

        // 中性档：屏幕亮度 → 需要多浓
        val neutrals = ds.filter { it.gray && !DarkScene.isOff(it.bg) }
        val neutRaw = neutrals.mapNotNull { d ->
            val b = brightOf[d.bg and 0xFFFFFF] ?: Float.NaN
            if (!b.isFinite()) null else Triple(axisOf(b, d.bg), d.eff.coerceIn(0f, 1f), d)
        }
        val buckets = bucket(neutRaw.map { it.first to it.second })
        val brightPts = neutRaw.map { (y, e, d) ->
            // 列表里仍然显示"当时的系统亮度"，但匹配区间用的是 Y —— 两者在白底上相同
            val b0 = brightOf[d.bg and 0xFFFFFF]?.takeIf { it.isFinite() } ?: y
            val g = buckets.firstOrNull { abs(it.x - y) <= 0.02f }
            BrightPoint(d.label, d.bg, d.lum, b0, e, g?.lo ?: e, g?.hi ?: e)
        }.sortedBy { it.bright }

        // 「需要多浓」折线。
        //
        // **不再加 (0,0) 锚点**：横轴是系统屏幕亮度，而亮度调到最低也不是全黑
        // （面板仍有最低发光，SCREEN_BRIGHTNESS 也只到 1/255）。把它当 0 会让
        // 最低亮度下遮罩被算得接近透明。真正的「零补偿」是画面纯黑（子像素全灭），
        // 那件事由 DarkScene 暗场抑制单独负责，不该混进亮度轴。
        // ---- 光强口径：先把每档 α 换算成"实际还剩多少光"，再在 ρ 空间取平均 ----
        //
        // 为什么不能直接对 α 取平均：同样 α=50% 的黑遮罩，压在 #FFFFFF 上剩光 21.6%，
        // 压在 #404040 上剩 28.1% —— 差了 6.5 个百分点。白底和灰底的标定点如果把 α
        // 直接混在一起，等于把"底色不一样"当成"亮度不一样"，曲线形状就是歪的。
        // 换算到 ρ 之后，这一维才和底色无关（f(b) 在比值里已经约掉，见 [LumDiff]）。
        val rhoRaw = neutRaw.mapNotNull { (y, _, d) ->
            val r = LumDiff.ratio(d.bg, d.mask, d.alpha)
            if (r.isFinite() && r > 0f) y to r else null
        }
        val rhoBuckets = bucket(rhoRaw)
        // ρ → α：按统一参考底色反解，曲线存的仍是 α（运行时不看屏幕内容，直接查表）
        val neededRho = rhoBuckets
            .map { it.x to LumDiff.alphaFor(LumDiff.REF_BG, srcColor, it.mean) }
            .filter { it.second.isFinite() }
            .sortedBy { it.first }
        val neededRaw = buckets.map { it.x to it.mean }.sortedBy { it.first }
        // 只有一个屏幕亮度的记录时，按「亮度越低越浓」模拟出一条可用的曲线：
        // 灰阶档给的是形状，方向由手调实测定（α ∝ (基准亮度/当前亮度)^0.6）。
        val needed = if (buckets.size <= 1) {
            val refA = (buckets.firstOrNull()?.mean ?: baseA).coerceAtLeast(0f)
            val rb = refB.coerceAtLeast(0.15f)
            listOf(0.01f, 0.05f, 0.12f, 0.2f, 0.35f, 0.5f, 0.65f, 0.8f, 0.93f, 1f).map { x ->
                // 最低亮度也只能到 1/255≈0.004，这里从 0.01 起算，不做 0 锚点
                val k = (rb / x.coerceAtLeast(0.01f)).pow(0.6f).coerceIn(1.0f, 2.6f)
                x to (refA * k).coerceIn(0f, 1f)
            }.sortedBy { it.first }
        } else if (neededRho.size >= 2 &&
            neededRho.any { it.second > 0.002f && it.second < 0.999f }
        ) {
            // 两个以上亮度档，且反解出的 α 不是一根贴在端点的死线：
            // 用光强口径算出来的 α（这是本算法的主体路径）。
            // 全贴在 0/1 说明遮罩色和参考底色的关系让 ρ 目标根本不可达
            // （例如补偿色比中灰还亮，怎么叠都只会更亮），这时宁可退回 α 口径也不给死线。
            neededRho
        } else {
            // 光强口径没凑够（底色太暗/全被量化吃掉）：退回 α 直接插值，但把话说清楚
            neededRaw
        }
        // 公共 α 只有**一个来源**：`ChannelCalib.recommend()` 算出的 `alpha2`
        // （= 量化后的 max(e)，唯一能同时满足三通道的 α）。
        // 这里只负责按这个 α 挂曲线，绝不再自算第二套 α。
        val baseTarget = rec?.alpha ?: baseA

        // 补偿色只有一份来源：recommend() 已经按 C_c = 255(1 − e_c/α) 解好。
        // 这里**不再自算第二遍** —— 以前报告「三色精确」而画面纯黑，就是因为
        // 两处各解一遍、一个用 needByCh、一个用 color。
        val compColor = rec?.color ?: 0xFF000000.toInt()
        val finalRgb = IntArray(3) { channel(compColor, it) }
        // 补偿色的实际残余：按补偿色（不是 recommend 的折中色）逐档算一遍
        // 同 ChannelCalib：没有实测合成色的点不参与 ΔE（否则一定得 0.00，是自证）
        val compDE = list.filter { !DarkScene.isOff(it.bg) && it.hasMeasurement() }.map { s ->
            ColorCompare.deltaE(ChannelCalib.forward(s.bg, compColor, baseTarget), s.observed())
        }
        val compMean = if (compDE.isEmpty()) Float.NaN else compDE.average().toFloat()
        val compMax = compDE.maxOrNull() ?: Float.NaN

        val uni = rec?.let {
            Universal(
                color = compColor,
                alpha = baseTarget,
                minEff = it.minEff,
                feasible = it.feasible,
                compensation = FloatArray(3) { ch -> (finalRgb[ch] - channel(srcColor, ch)).toFloat() },
                meanDE = compMean,
                maxDE = compMax,
                note = it.note,
                currentAlpha = baseA,
                channelEff = it.needByCh,
                channelRecAlpha = FloatArray(3) { ch ->
                    // 只在报告里显示「那一档记录时用的 α」，没有记录就是 NaN
                    ds.firstOrNull { d -> !d.gray && d.channel == ch }?.alpha ?: Float.NaN
                },
            )
        }

        val colorPts = ds.filter { !it.gray }.map { d ->
            ColorPoint(
                label = d.label,
                bg = d.bg,
                lum = d.lum,
                eff = d.eff,
                channel = d.channel,
                delta = d.delta[d.channel],
                bright = brightOf[d.bg and 0xFFFFFF] ?: Float.NaN,
            )
        }.sortedBy { if (it.bright.isFinite()) it.bright else it.lum }

        val curveUsable = buckets.isNotEmpty() && baseTarget > 1e-4f

        // 曲线的基准点：颜色补偿先把绝对值定死（公共 α 由 recommend 给出），
        // 亮度只贡献倍率 —— α(Y) = 公共 α × [中性档在 Y 处需要多浓 / 在基准 Y 处需要多浓]，
        // 基准发光量处正好 1 倍，不会把曲线顶回白色那一档的 90%。
        val lRef = refB
        val atRef = yAtX(needed, lRef).coerceAtLeast(1e-4f)
        val scale = (baseTarget / atRef).coerceIn(1e-4f, 20f)
        val absAt = { x: Float -> (yAtX(needed, x) * scale).coerceIn(0f, 1f) }
        // 遮罩色只有一份：逐通道口径由公共 α 反解，纯黑口径就是纯黑（compColor 已解好）。
        // 颜色不再随亮度变，所以曲线里每个点存的都是这同一份。
        val fixedColor = uni?.color ?: fallbackColor

        // ---- 运行时曲线：每个亮度一个 (颜色, α) ----
        val xs = LinkedHashSet<Float>()
        // 不把 0 当零点：屏幕亮度 0 在物理上不存在（最低也是 1/255），
        // 这里给一个平台值，避免曲线在左端被插值拉向 0
        xs += 0.004f
        for (b in buckets) xs += b.x.coerceIn(0f, 1f)
        xs += refB
        xs += 1f

        val curve = if (!curveUsable) emptyList() else {
            val pts = ArrayList<CurvePoint>()
            for (x in xs.sorted()) {
                val c = fixedColor
                pts += CurvePoint(
                    x = x,
                    r = Color.red(c), g = Color.green(c), b = Color.blue(c),
                    a = absAt(x),
                )
            }
            // 左端平台点已经在上面 xs += 0.004f 时生成（α 取该点亮度的计算结果），
            // 这里不要再补一遍：以前那段 `if (pts.none { it.x <= 0.005f })` 永远不会成立，
            // 因为 0.004 必定在 xs 里。
            BrightnessCurve.normalize(pts)
        }

        // 图上画的是运行时真正会用的 α（已经按基准 α 缩放过）。
        // 没有灰阶记录时给空表、不要塞 (0,0)：那会在图上画一个左下角的小圆点，
        // 看着像"曲线画歪了"或"什么都没了"，不如让绘图区自己说明缺什么。
        val brightLine = curve.map { it.x to it.a }
        val band = buckets.map {
            BandPoint(it.x, (it.lo * scale).coerceIn(0f, 1f), (it.hi * scale).coerceIn(0f, 1f))
        }

        val maxEff = colorPts.maxOfOrNull { max(1f, abs(it.eff)) } ?: 1f
        // 横轴与主曲线同为 Y（这块实际发光 = 系统亮度 × relY(底色)），
        // 不能再用系统亮度：纯红/纯蓝的 relY 只有 0.07~0.21，直接混在 Y 轴上会整体偏到左边。
        val colorLine = colorPts.mapNotNull { p ->
            val b = p.bright
            if (!b.isFinite()) null else axisOf(b, p.bg) to (abs(p.eff) / maxEff).coerceIn(0f, 1f)
        }.sortedBy { it.first }

        // ---- 实测光强映射：系统亮度 → 摄像头读到的真实光 ----
        // 数据源只有一个：标定点里的 lux（摄像头测出来的）。没有就是空表，
        // 图上什么都不画 —— 绝不再拿"底色的理论 relY"冒充实测。
        val luxRaw = if (luxReadings.isNotEmpty()) {
            luxReadings.filter { it.first.isFinite() && it.second.isFinite() && it.second > 0f }
        } else {
            neutRaw.mapNotNull { (_, _, d) ->
                // 实测照度的横轴是采样当时的**系统亮度**（与独立测光记录同口径），
                // 不是 neutRaw 首项那个已经乘过 relY 底色的 Y
                val b = d.bright
                if (b.isFinite() && d.lux.isFinite() && d.lux > 0f) b.coerceIn(0f, 1f) to d.lux else null
            }
        }
        // 同一亮度档测过多次只认最大那条：屏幕在某一档的光输出是定值，
        // 偏低的读数基本是采样框压到了暗部/对焦没稳，取大更接近真值。
        val luxByBucket = luxRaw
            .groupBy { Math.round(it.first * 200f) / 200f }
            .map { (b, g) -> b to g.maxOf { it.second } }
            .sortedBy { it.first }
        val luxPeak = luxByBucket.maxOfOrNull { it.second } ?: 0f
        val lumLine = if (luxPeak > 0f) {
            luxByBucket.map { it.first to (it.second / luxPeak).coerceIn(0f, 1f) }
        } else {
            emptyList()
        }
        // γ 用归一化后的点拟（绝对值取决于镜头透过率，不参与拟合）
        val luxGamma = ScreenLum.fitGamma(
            luxByBucket.map { ScreenLum.Point(it.first, it.second, (it.second / luxPeak).coerceIn(0f, 1f)) },
        )

        val note = buildString {
            if (list.isEmpty()) {
                append("还没有标定点。先铺「黑→白」灰阶各记录一次（亮度曲线），")
                append("再铺「纯红 / 纯绿 / 纯蓝」各记录一次（基础补偿）。")
            } else {
                append("彩色档 ${colorPts.size} 个 · 灰阶档 ${brightPts.size} 个")
                append(
                    " · 公共 α ${pct(baseTarget)}（" +
                        (if (compColor and 0xFFFFFF != 0) "逐通道：α=最高需求，三色同时精确"
                        else "纯黑：三档没有差异要补，只定 α") + "）",
                )
                if (!curveUsable) append(" · 灰阶数据不足，亮度曲线待命，遮罩用固定 α")
                else append(" · 亮度曲线以公共 α 为 1 倍、只在记录带内跟随，颜色不参与")
                // 只有一个亮度档时，曲线的"形状"不是测出来的：横轴没法拉开，
                // 只能按 α∝(基准/当前)^0.6 估一条。必须说清，不能让它冒充实测。
                if (buckets.size <= 1) {
                    append(" · 只记录了 1 个亮度档，曲线形状是估计值（多记几个亮度档才会变成实测）")
                }
            }
        }
        return Model(
            colorPoints = colorPts,
            brightPoints = brightPts,
            colorLine = colorLine,
            brightLine = brightLine,
            lumLine = lumLine,
            luxGamma = luxGamma,
            band = band,
            curve = curve,
            universal = uni,
            hasBrightnessCurve = curveUsable,
            // 「颜色有没有值」只看一个事实：解出来的 C 是不是全 0。
            // 三通道 α 相同 ⇒ C 全 0（纯黑）；有差值 ⇒ C 由 255(1 − e/α) 算出。
            // 以前这里看「有没有截屏实测」，那是错的：实测只影响亮度，不影响这三个数。
            hasColorInfo = rec != null &&
                (rec.color and 0xFFFFFF) != 0,
            note = note,
            refBrightness = refB,
            fallbackColor = fallbackColor,
        )
    }

    private fun channel(c: Int, ch: Int): Int = when (ch) {
        0 -> Color.red(c); 1 -> Color.green(c); else -> Color.blue(c)
    }

    /** 把同一亮度附近的记录合并成一段：值取中位均值，同时记下最低/最高 */
    private fun bucket(points: List<Pair<Float, Float>>, tol: Float = 0.02f): List<Bucket> {
        if (points.isEmpty()) return emptyList()
        val s = points.sortedBy { it.first }
        val out = ArrayList<Bucket>()
        var start = s[0].first
        var sum = 0f
        var lo = Float.MAX_VALUE
        var hi = -Float.MAX_VALUE
        var n = 0
        fun flush() {
            if (n > 0) out += Bucket(start, sum / n, lo, hi, n)
            sum = 0f
            lo = Float.MAX_VALUE
            hi = -Float.MAX_VALUE
            n = 0
        }
        for ((x, y) in s) {
            if (n > 0 && x - start > tol) {
                flush()
                start = x
            }
            sum += y
            if (y < lo) lo = y
            if (y > hi) hi = y
            n++
        }
        flush()
        return out
    }

    /**
     * 在「亮度 → 需要强度」折线上反解：需要强度等于 [target] 时对应哪个亮度。
     *
     * 用作亮度曲线的归一化基准点（k=1 的位置）。单调递增是常态（越亮越浓），
     * 记录点非单调时取第一个跨越点，保证结果稳定、不外插。
     */
    /** 「亮度 → 需要强度」折线在 [x] 处的线性插值（端点外不延续斜率） */
    private fun yAtX(needed: List<Pair<Float, Float>>, x: Float): Float {
        if (needed.isEmpty()) return 0f
        val t = x.coerceIn(0f, 1f)
        if (t <= needed.first().first) return needed.first().second
        if (t >= needed.last().first) return needed.last().second
        for (i in 1 until needed.size) {
            val (x0, y0) = needed[i - 1]
            val (x1, y1) = needed[i]
            if (t in x0..x1) {
                val k = if (x1 - x0 < 1e-4f) 0f else (t - x0) / (x1 - x0)
                return y0 + (y1 - y0) * k
            }
        }
        return needed.last().second
    }

    /**
     * 运行时：按曲线横轴取值 [axisX] 查亮度曲线，得到这一刻该用的 α。
     *
     * [axisX] 是 **Y（这块实际发光）** 或旧口径的亮度 —— 由 `MaskConfig.curveX()`
     * 统一折算，调用方不要自己乘 `relY`，否则口径又分叉。
     */
    fun alphaAt(curve: List<CurvePoint>, axisX: Float): Float? =
        if (curve.isEmpty()) null
        else BrightnessCurve.sample(curve, axisX.coerceIn(0f, 1f))?.a


    /**
     * 当前该用的补偿色。
     *
     * 颜色是**一个定值**：只有 α 随亮度走，C 不随亮度变（跟底色走的部分在
     * `MaskConfig.effectiveColor()` 里做，按 B_c/255 等比缩放）。
     */
    fun colorNow(model: Model): Int =
        model.universal?.color ?: model.fallbackColor

    // ------------------------------------------------------------------
    // 报告
    // ------------------------------------------------------------------

    fun report(
        model: Model,
        screenBrightness: Float,
        brightnessAvailable: Boolean,
        curveOn: Boolean,
        baseAlpha: Float,
        /**
         * 曲线横轴上的当前取值（Y）。不给就退回 [screenBrightness]（白底假设）。
         * 显示仍然用 [screenBrightness]，两者只在深色内容上才分得开。
         */
        axisX: Float = Float.NaN,
    ): String {
        val ax = if (axisX.isFinite()) axisX.coerceIn(0f, 1f) else screenBrightness.coerceIn(0f, 1f)
        val u = model.universal
        val colorText = if (u == null) {
            "三通道 α 还一格都没填，算不出颜色。" +
                "在纯红 / 纯绿 / 纯蓝底色下各调一次「看不见接缝」并记录，或在「校色」页直接拖那三格。"
        } else {
            val hex = String.format("%06X", u.color and 0xFFFFFF)
            val comp = { a: FloatArray ->
                "红 ${String.format("%+.1f", a[0])} / 绿 ${String.format("%+.1f", a[1])} / 蓝 ${String.format("%+.1f", a[2])}"
            }
            val effTxt = (0..2).joinToString(" / ") { ch ->
                "RGB"[ch] + " " + if (u.channelEff[ch].isFinite())
                    String.format("%.2f", u.channelEff[ch]) else "—"
            }
            val pts = model.colorPoints.joinToString("\n") { p ->
                "  ${p.label.padEnd(5)} L=${pct(p.lum)} · e=${String.format("%.2f", p.eff)}" +
                    " · 主通道 ${"RGB"[p.channel]} 的 Δ ${String.format("%+.1f", p.delta)}"
            }
            val mode = if (u.color and 0xFFFFFF != 0) {
                "逐通道：α = 最高需求、最难那色 C=0，其余往白退 → 参考底色三色同时精确"
            } else {
                "纯黑：三档用的 α 相同、没有要补的差异，C 保持 0（一个码值的光都不加）"
            }
            "三档需要的浓度（e）：$effTxt\n" +
                "记录点（e = −Δ_c/(B_c−C_c)）：\n" +
                (if (pts.isEmpty()) "  （暂无纯色档）\n" else "$pts\n") +
                "逐通道（记录 α → e → 相对公共 α 的倍率 / 补偿量）：\n" +
                (0..2).joinToString("\n") { ch ->
                    val rec = u.channelRecAlpha[ch]
                    val e = u.channelEff[ch]
                    val r = if (e.isFinite() && u.alpha > 1e-4f) e / u.alpha else 1f
                    "  ${"RGB"[ch]}  记录 " + (if (rec.isFinite()) pct(rec) else "—") +
                        " → " + (if (e.isFinite()) String.format("%.3f", e) else "—") +
                        " → " + String.format("%.2f×", r) +
                        " / " + String.format("%+.1f", u.compensation[ch])
                } + "\n" +
                "公共 α ${pct(u.alpha)}（当前手调 ${pct(u.currentAlpha)}）· $mode\n" +
                "遮罩色 #$hex · R/G/B 相对记录色的偏移：${comp(u.compensation)}\n" +
                "  （负值 = 往回压，正值 = 往白提；写进配置的就是这个色，运行时再按底色等比缩放）\n" +
                (if (u.meanDE.isNaN()) "残余 ΔE：没有实测合成色的标定点，算不出（这组 α/C 是直接按三格解的）；"
                 else "残余 ΔE 平均 ${String.format("%.2f", u.meanDE)} / 最差 ${String.format("%.2f", u.maxDE)}；") +
                "色域${if (u.feasible) "全部压得到位" else "有通道压不到位（只会偏亮）"}"
        }

        val brightText = buildString {
            append("横轴 = 这块实际发光 Y = 系统亮度 × f(底色)。白→黑每档记一次，")
            append("同一发光量下不同灰阶会形成一段记录带，\n")
            append("曲线取带内中值、只在记录到的最低~最高之间波动，绝不外插。\n")
            append("基准发光 Y ${pct(model.refBrightness)}（取记录 Y 的中位，与当前画面无关）\n")
            append("颜色补偿先定公共 α，本曲线只提供倍率（基准发光量处 = 1 倍）。\n")
            val pts = model.brightPoints.joinToString("\n") { p ->
                "  ${p.label.padEnd(5)} 亮度 ${pct(p.bright)} → α ${pct(p.alpha)}" +
                    if (p.hi - p.lo > 0.01f) "（带 ${pct(p.lo)}~${pct(p.hi)}）" else ""
            }
            append(if (pts.isEmpty()) "  （暂无灰阶档）\n" else "$pts\n")
            append("  注：纯黑内容 Y=0；Y=0 时「画面纯黑 → α=0」由暗场抑制单独负责，曲线不做零锚点。\n")
            when {
                !brightnessAvailable -> append(
                    "亮度不可用 → 整组置灰降级，曲线不生效，遮罩固定用 α ${pct(baseAlpha)}。",
                )

                !model.hasBrightnessCurve -> append(
                    "灰阶数据不足 → 曲线待命，遮罩固定用 α ${pct(baseAlpha)}。" +
                        "补记白/灰/黑任意两档即可生成。",
                )

                !curveOn -> append(
                    "手动改过颜色或不透明度 → 曲线让位，遮罩固定用 α ${pct(baseAlpha)}。",
                )

                else -> {
                    val a = alphaAt(model.curve, ax) ?: baseAlpha
                    val k = if (baseAlpha > 0.001f) a / baseAlpha else 1f
                    append(
                        "基准 α ${pct(baseAlpha)} 处倍率记为 1；当前屏幕亮度 ${pct(screenBrightness)}" +
                            "（这块实际发光 Y ${pct(ax)}）" +
                            " → 倍率 ${String.format("%.2f", k)} → α ${pct(a)}。",
                    )
                }
            }
        }

        // ChannelCalib.recommend() 算好的那一段说明（当前 α → 建议、口径取舍、逐通道验算、
        // 跨内容漂移、串色诊断、亮度偏差警告）以前只存进模型、没有任何地方显示过 ——
        // 等于每次刷新都白算一遍。这里把它挂到报告末尾，让诊断有出口。
        val noteText = u?.note?.takeIf { it.isNotBlank() }
            ?: "还没有纯色档标定点，暂时没有建议可给。"

        return "【① 基础补偿 · 算一次固定】\n$colorText\n\n" +
            "【② 亮度曲线 · 只跟随屏幕亮度】\n$brightText\n\n" +
            "【③ 建议与诊断】\n$noteText"
    }
}
