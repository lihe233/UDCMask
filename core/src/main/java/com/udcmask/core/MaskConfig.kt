package com.udcmask.core

import android.graphics.Color
import android.graphics.RectF
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** 遮罩形状 */
const val SHAPE_ELLIPSE = 0
const val SHAPE_ROUND_RECT = 1
const val SHAPE_RECT = 2

/** 羽化方向 */
const val FEATHER_OUTER = 0
const val FEATHER_INNER = 1
const val FEATHER_BOTH = 2

/** 测试底色的渲染方式 */
const val BACKDROP_SOLID = 0      // 纯色：整块铺满同一个颜色，硬边
const val BACKDROP_GRADIENT = 1   // 渐变：从屏幕顶到底部的渲染范围，颜色 → 透明

/** 换底色时怎么定不透明度 */

/**
 * 屏下摄像头遮罩的全部可调参数。
 *
 * 单位说明：
 *  - 所有几何量（centerX / centerY / width / height / edgeXxx / cornerRadius / feather）单位都是 **屏幕物理像素 (px)**。
 *  - 支持 0.5px（甚至更小）的精度，因为渲染在 Canvas 上用 float 直接绘制，不做像素取整。
 *
 * 几何模型（这是"任意机型通用"的核心）：
 *
 *      left   = centerX - width/2  - edgeLeft
 *      right  = centerX + width/2  + edgeRight
 *      top    = centerY - height/2 - edgeTop
 *      bottom = centerY + height/2 + edgeBottom
 *      然后整体绕 (centerX, centerY) 缩放 scale 倍
 *
 *  由于四条边可以各自独立向外/向内扩展 edgeXxx，圆形遮罩只把左边扩 0.5px 就会变成椭圆，
 *  上下左右任意组合即可拼出真实屏幕上的不规则色差区域。
 */
data class MaskConfig(
    // ---- 总开关 ----
    var enabled: Boolean = true,

    // ---- 位置（中心点，px）----
    var centerX: Float = 540f,
    var centerY: Float = 55.5f,

    // ---- 基础尺寸（px）----
    var width: Float = 90f,
    var height: Float = 90f,

    // ---- 四边独立扩展量（px，可为负 = 向内收）----
    var edgeLeft: Float = 0f,
    var edgeRight: Float = 0f,
    var edgeTop: Float = 0f,
    var edgeBottom: Float = 0f,

    // ---- 整体缩放 / 旋转 ----
    var scale: Float = 1f,
    var rotation: Float = 0f,

    // ---- 形状 ----
    var shape: Int = SHAPE_ELLIPSE,
    var cornerRadius: Float = 0f,

    // ---- 颜色 / 不透明度 ----
    var red: Int = 0,
    var green: Int = 0,
    var blue: Int = 0,
    var alpha: Float = 0f,

    // ---- 边缘羽化（px）----
    var feather: Float = 0f,
    var featherMode: Int = FEATHER_OUTER,

    // ---- 亮度 / 颜色拟合曲线 ----
    var curveEnabled: Boolean = false,
    var curve: List<CurvePoint> = emptyList(),
    /**
     * 曲线生成时的「基准不透明度」。
     *
     * 曲线里存的是绝对 α，但它是在某个基准 α 下生成的（见 [DualCurve]）。
     * 运行时按 `曲线值 × (当前 α / 基准 α)` 缩放，这样在主页拖滑杆，
     * 亮度跟随会同比缩放，而不是把绝对 α 钉死在生成那一刻。
     */
    var curveBaseAlpha: Float = 0.86f,

    // ---- 辅助 ----
    var showGuides: Boolean = false,

    /**
     * 给遮罩描一圈 1px 的蓝边。
     *
     * 只是"看清遮罩边到底在哪"的辅助手段（原版没有这圈边），所以默认关；
     * 遮罩色和底色撞在一起看不清边界时，在主页打开它。
     */
    var showOutline: Boolean = false,

    /**
     * 遮罩「看不见」时，顶部实况条是否画虚线框标出它的位置。
     *
     * 只画一个虚线框、不写任何文字：文字会同时压住遮罩和底色，看接缝时最要不得。
     * 不透明度调得很低时虚线框仍会盖住对比色，这时关掉它就能干净地看底色和合成色的接缝。
     * 默认开；只影响 App 内预览，不参与补偿计算，也不影响点顶部一键恢复。
     */
    var showHiddenHint: Boolean = true,

    // ---- 色差对照（校准辅助，不参与遮罩本身）----
    /**
     * 测试底色的 ARGB，0 = 不铺底（保持屏幕原样）。
     *
     * 铺上之后底色会以遮罩为中心向外渐隐（和原版 `#test-background` 同一做法），
     * 颜色直接显示在摄像头位置上，靠接缝处的色差判断，不再需要单独的对比条。
     *
     * 这是**工具态、不落盘**：只在"正在调"的那段时间存在，免得常驻遮罩在状态栏上
     * 一直糊一圈底色。进校准/精调页会自动铺白，退出页面自动收掉。
     */
    var testBackdrop: Int = 0,

    /**
     * 测试底色怎么渲染：[BACKDROP_SOLID] 纯色 / [BACKDROP_GRADIENT] 渐变。
     *
     * 渲染范围两种模式都一样——**直接跟着遮罩走**：从屏幕最顶端到底边 = 遮罩下沿，
     * 遮罩上下左右一动，这块底色就跟着移动、跟着变大变小。
     *
     *  - 纯色：这一整块就是同一个颜色（硬边，方便量边界）；
     *  - 渐变：从这块的顶边（y=0）到底边，颜色 → 透明线性过渡（原版的观感）。
     */
    var backdropStyle: Int = BACKDROP_SOLID,

    /**
     * OLED 暗场抑制：当前画面接近纯黑时，把遮罩不透明度按发光量缩到 0。
     *
     * 屏下摄像头的色差只在子像素发光时出现（Δ ≈ (G−1)·B），纯黑 Δ=0；
     * 而常驻遮罩的 P=(1−α)B+αC 在 B=0 时会变成 P=αC，反而把黑画面点亮。
     * 开着这个开关才不会在纯黑画面上自己造出一块亮斑。见 [DarkScene]。
     *
     * 只在**常驻运行期**生效：校色页铺着测试底色时（[calibrating]）不抑制，
     * 否则纯黑档的 α 会被压成 0，那一档根本没法校。见 [suppressActive]。
     */
    var darkSuppress: Boolean = true,

    /**
     * 每通道自己的不透明度（红 / 绿 / 蓝）—— 也就是「RGB 三个颜色的不透明度参数」。
     *
     * 单位就是 α 本身（0..1），不是倍率；0 = 未设，该通道跟随公共 α。
     *
     *     e_c = need_c                    该通道要的浓度
     *     α   = max(e_c)                  一个能满足全部通道的公共 α
     *     C_c = 255 · (1 − e_c/α)         要维持这个浓度，遮罩色该退到多亮
     *
     * 代回 SRC_OVER 得 `out_c = B_c(1 − e_c)` —— α 被约掉，三通道各自贴住自己的 e。
     * 所以「浓度」与「颜色」是同一次计算的两半，不存在先算 α 再猜颜色。
     *
     * 三色相同 ⇒ C=(0,0,0) 纯黑（一个码值的光都不加）；
     * 红 0.90% / 绿 0.80% / 蓝 0.85% ⇒ 公共 α 0.90%，C=(0, 28, 17)。
     *
     * ## 这三个数从哪来
     *
     * 在纯红 / 纯绿 / 纯蓝三档底色下，各调一次「看不见接缝」的不透明度，
     * 那三个 α 就是三通道各自的 e —— **记录会自动把它们填进这三个字段**，
     * 也可以直接拖滑杆改。公共 α 与遮罩色由它们一次算出，不需要再选口径。
     */
    var needRed: Float = 0f,
    var needGreen: Float = 0f,
    var needBlue: Float = 0f,

    /**
     * 运行时「遮罩下面那一块屏幕现在是什么颜色」，[DarkScene.UNKNOWN_BG] = 未知。
     *
     * 优先级：无障碍截屏实测屏色 > 测试底色 > 未知。**不落盘**：这是随画面变化的
     * 瞬时状态，写进配置会让下次冷启动误用上一次的屏色；由 MaskState.set() 注入。
     */
    var sceneBg: Int = DarkScene.UNKNOWN_BG,

    /**
     * 标定工具态：校色页正铺着测试底色（[testBackdrop] != 0）。
     *
     * 工具态下**不做 OLED 暗场抑制**。原因很实际：抑制会把纯黑档的 α 直接缩到 0，
     * 用户在「黑」这一档怎么拖不透明度都不生效，也就无从校这一档 —— 而渐变底色下
     * 遮罩压在暗端是看得见的，纯黑档同样需要校色。
     *
     * 运行期（底色收掉之后）仍按 [darkSuppress] 正常抑制，纯黑画面不会被遮罩点亮。
     * **不落盘**：与 [sceneBg] 一样是瞬时工具态，只由 `MaskState` 注入。
     */
    var calibrating: Boolean = false,
) {

    /** 暗场抑制此刻是否生效：用户开关开着，且不在标定工具态 */
    fun suppressActive(): Boolean = darkSuppress && !calibrating

    /** 计算最终生效的矩形（已包含四边独立扩展与整体缩放），结果写入 [out]。 */
    fun rect(out: RectF = RectF()): RectF {
        val halfW = width / 2f
        val halfH = height / 2f
        var l = centerX - halfW - edgeLeft
        var r = centerX + halfW + edgeRight
        var t = centerY - halfH - edgeTop
        var b = centerY + halfH + edgeBottom

        val s = scale
        if (abs(s - 1f) > 0.0001f) {
            l = centerX + (l - centerX) * s
            r = centerX + (r - centerX) * s
            t = centerY + (t - centerY) * s
            b = centerY + (b - centerY) * s
        }
        out.set(l, t, r, b)
        return out
    }

    /** 水平方向的视觉宽度（含四边扩展与缩放） */
    fun effectiveWidth(): Float = (width + edgeLeft + edgeRight) * scale

    /** 垂直方向的视觉高度（含四边扩展与缩放） */
    fun effectiveHeight(): Float = (height + edgeTop + edgeBottom) * scale

    /**
     * 生效的遮罩颜色。
     *
     * 取色顺序：
     * 1. 曲线关 → 直接用 [red]/[green]/[blue]；
     * 2. 曲线开 → 按 [curveX] 采样曲线颜色。普通曲线每个点存的是同一份颜色，
     *    取样结果与原色一致（颜色本身不随亮度变，只有 α 变）。
     *
     * 换句话说：曲线开着的时侯颜色归曲线管，主页那三个滑杆写进去的值只是曲线的素材。
     * 采样不到（空曲线 / 越界）才退回 [red]/[green]/[blue]，保证渲染永远是确定值。
     */
    fun effectiveColor(brightness: Float = 0.5f, bg: Int = sceneColor()): Int =
        effectiveColorAndAlpha(brightness, bg).first

    /**
     * 一次算出生效的 (颜色, 不透明度)。
     *
     * 直接输出「曲线目标层」：颜色 = [baseMaskColor]（按底色等比缩放），α = 曲线目标 α
     * （经保守化处理，见 [targetAlpha]）。不再把差值反解成白/黑薄层再叠上去 ——
     * 那个模型在白底上与目标等价，但在非白底色上把「减淡遮罩」变成往画面掺白，
     * 背景越暗越明显，表现为屏幕上糊出一块发白的亮斑。
     */
    fun effectiveColorAndAlpha(brightness: Float = 0.5f, bg: Int = sceneColor()): Pair<Int, Float> {
        val baseC = baseMaskColor(bg)
        val baseA = baseMaskAlpha(bg)
        val at = targetAlpha(brightness, bg) ?: return Pair(baseC, baseA)
        return Pair(baseC, at)
    }

    /** 曲线原始目标 α（含 OLED 暗场系数）；没开曲线/没采样返回 null */
    private fun rawTargetAlpha(brightness: Float, bg: Int): Float? {
        if (!curveEnabled || curve.isEmpty()) return null
        val sampled = BrightnessCurve.sample(curve, curveX(brightness, bg)) ?: return null
        // 曲线存的是「生成时基准 α（curveBaseAlpha）下的绝对 α」；
        // 运行时按当前总不透明度 / 基准 α 同比缩放，手动改 α 后再开跟随不会被旧基准钉死
        val baseA = curveBaseAlpha.coerceIn(1e-4f, 1f)
        val k = alpha.coerceIn(0f, 1f) / baseA
        val absA = (sampled.a.coerceIn(0f, 1f) * k).coerceIn(0f, 1f)
        val factor = DarkScene.factorFor(bg, suppressActive())
        return (absA * factor).coerceIn(0f, 1f)
    }

    /**
     * 提亮方向的收敛系数。
     *
     * - 已拿到真实底色（铺了测试底色，或开了「实时取色精算」拿到实测屏色）：
     *   曲线本身就是按真实底色换算的，补偿是准的，**不再额外缩放（系数 1）**。
     * - 拿不到底色（默认不截图，UNKNOWN_BG）：曲线只能按纯白底估算，普通非白页面
     *   上会把提亮量算大、显得过亮；这里只补默认一半
     *   （[UNKNOWN_BRIGHTEN_RESTRAINT]），宁可补得不够，也不能补过头。
     */
    private fun brightenRestraint(bg: Int): Float {
        if (bg == DarkScene.UNKNOWN_BG) return UNKNOWN_BRIGHTEN_RESTRAINT
        return 1f
    }

    /** 未知底色（不截图时）提亮方向的默认保守系数：只补一半，宁少勿多 */
    private val UNKNOWN_BRIGHTEN_RESTRAINT = 0.5f

    /**
     * 实际用于渲染/读数的目标 α：
     *  - 目标比基准「更亮」（gauge > 0）时：有真实底色按曲线全量；无底色只补一半；
     *  - 目标比基准「更暗」时按曲线全量（同样不会越过目标）。
     * 所以任何底色下都不会比曲线目标更亮/更暗，不存在过冲。
     */
    private fun targetAlpha(brightness: Float, bg: Int): Float? {
        val raw = rawTargetAlpha(brightness, bg) ?: return null
        val baseA = baseMaskAlpha(bg)
        val g = gaugeOf(baseA, raw, bg)
        if (g <= 0f) return raw
        val k = brightenRestraint(bg)
        return (baseA + (raw - baseA) * k).coerceIn(0f, 1f)
    }

    /** 校色层（中性）的遮罩色：曲线接管时按底色比例压暗；曲线未接管用绝对 C₀。 */
    private fun baseMaskColor(bg: Int): Int {
        val c0 = Color.rgb(red, green, blue)
        if (!curveEnabled || curve.isEmpty() || bg == DarkScene.UNKNOWN_BG) return c0
        return Color.rgb(
            followBgCh(Color.red(c0), Color.red(bg)),
            followBgCh(Color.green(c0), Color.green(bg)),
            followBgCh(Color.blue(c0), Color.blue(bg)),
        )
    }

    /** 校色层（中性）的不透明度：真实 α₀ × OLED 暗场系数（标定工具态下不抑制）。 */
    private fun baseMaskAlpha(bg: Int): Float =
        DarkScene.apply(alpha.coerceIn(0f, 1f), bg, suppressActive())

    /**
     * 亮度补偿的 S 刻度（−50..+50）：把「曲线目标 α」相对「校色基准层 (Cb, ab)」的差值，
     * 反解成叠一层白/黑薄层的权重 w。
     *
     * 模型（见 [composeBrightness]）：在基准层上 SRC_OVER 叠一层权重 w 的纯白/纯黑，
     * 这一层**同时改变最终颜色和最终 α**：
     *
     *     P_base = (1−ab)·B + ab·Cb
     *     P_t    = (1−at)·B + at·Cb        at = 曲线采样 α × 暗场系数（与 baseMaskAlpha 同口径）
     *     P_out  = (1−w)·P_base + w·Cv     Cv = 255（提亮 w>0）或 0（压暗 w<0）
     *
     * 解一个统一的 w（最小二乘）让 P_out 精确等于 P_t，gauge = ±50·w。
     * 这样"α 变化 + 颜色掺白/掺黑"两个补偿合成一笔、合计等于差值：既不会像只掺色那样
     * 补不到（α_base 小时），也不会像既掺色又叠加浓度那样补过头。
     * 算出的 S 是多少就用多少，不设人为上限。
     *
     * 底色未知（默认不截图）时按白底 B=255 估算——与 [curveX] 的白底假设一致，
     * 所以无需截图也能随系统亮度跟随；开启「实时取色精算」后同一公式改用真实 B，更准。
     */
    fun autoGauge(brightness: Float = 0.5f, bg: Int = sceneColor()): Float {
        if (!curveEnabled || curve.isEmpty()) return 0f
        val at = targetAlpha(brightness, bg) ?: return 0f
        return gaugeOf(baseMaskAlpha(bg), at, bg)
    }

    /** 基准层 α=[baseA] 与目标 α=[at] 的等效白/黑薄层刻度（正 = 目标更亮） */
    private fun gaugeOf(baseA: Float, at: Float, bg: Int): Float {
        if (abs(at - baseA) < 1e-4f) return 0f
        val baseC = baseMaskColor(bg)
        val b = if (bg == DarkScene.UNKNOWN_BG) {
            intArrayOf(255, 255, 255)
        } else {
            intArrayOf(Color.red(bg), Color.green(bg), Color.blue(bg))
        }
        val cs = intArrayOf(Color.red(baseC), Color.green(baseC), Color.blue(baseC))
        val pb = FloatArray(3) { i -> (1f - baseA) * b[i] + baseA * cs[i] }
        val pt = FloatArray(3) { i -> (1f - at) * b[i] + at * cs[i] }
        var sum = 0f
        for (i in 0..2) sum += pt[i] - pb[i]
        if (abs(sum) < 1e-3f) return 0f
        return if (sum > 0f) {
            // 目标更亮 → 等效掺白：P' = P_base + w·(255 − P_base)
            var num = 0f
            var den = 0f
            for (i in 0..2) {
                val room = 255f - pb[i]
                num += (pt[i] - pb[i]) * room
                den += room * room
            }
            if (den <= 1e-6f) 0f else 50f * (num / den).coerceIn(0f, 1f)
        } else {
            // 目标更暗 → 等效掺黑：P' = (1 − w)·P_base
            var num = 0f
            var den = 0f
            for (i in 0..2) {
                num += (pb[i] - pt[i]) * pb[i]
                den += pb[i] * pb[i]
            }
            if (den <= 1e-6f) 0f else -50f * (num / den).coerceIn(0f, 1f)
        }
    }

    /**
     * 亮度补偿合成：把 S 刻度作用在**最终渲染结果**上——
     * 正 → 叠一层白（提亮），负 → 叠一层黑（压暗），0 → 校好的基准层原样。
     *
     *     w = |gauge|/50, C_v = 255（正）或 0（负）
     *     α_out = w + α_base·(1−w)                       // 这一层同时改浓度
     *     C_out = (w·C_v + (1−w)·α_base·C_base) / α_out  // 和颜色，SRC_OVER 精确合成结果
     *
     * 两个补偿（α 变化、颜色往白/黑推）由同一个 w 推出、合计成一笔，等于曲线目标输出
     * 与基准输出的差值（w 由 [autoGauge] 反解）；不是"只掺色"（α 恒定补不到），
     * 也不是"掺色 + 额外加浓"（补两遍过头）。没有人为上限，算到多少用到多少。
     *
     * 手动拖满 ±50 时 w=1 → α_out=1、C_out=纯白/纯黑（预览允许的主动探索）。
     */
    private fun composeBrightness(gauge: Float, bg: Int): Pair<Int, Float> {
        val baseC = baseMaskColor(bg)
        val baseA = baseMaskAlpha(bg)
        val w = (abs(gauge) / 50f).coerceIn(0f, 1f)
        if (w <= 1e-4f) return Pair(baseC, baseA)
        val cv = if (gauge > 0f) 255f else 0f
        val aOut = (w + baseA * (1f - w)).coerceIn(0f, 1f)
        if (aOut <= 1e-4f) return Pair(baseC, aOut)
        val b = intArrayOf(Color.red(baseC), Color.green(baseC), Color.blue(baseC))
        val out = IntArray(3)
        for (i in 0..2) {
            out[i] = ((w * cv + (1f - w) * baseA * b[i]) / aOut).roundToInt().coerceIn(0, 255)
        }
        return Pair(Color.rgb(out[0], out[1], out[2]), aOut)
    }

    /** 预览专用：给定刻度直接算这一刻的渲染色（不写配置，与正式渲染同一合成）。 */
    fun colorForGauge(gauge: Float, bg: Int = sceneColor()): Int =
        composeBrightness(gauge.coerceIn(-50f, 50f), bg).first

    /** 预览专用：给定刻度直接算这一刻的渲染 α（含暗场抑制与黑/白混合）。 */
    fun alphaForGauge(gauge: Float, bg: Int = sceneColor()): Float =
        composeBrightness(gauge.coerceIn(-50f, 50f), bg).second

    /**
     * C_c(B) = C_c(参考底色) × B_c/255
     *
     * 参考底色是 255（白），因为逐通道解 `C_c = 255(1 − e_c/α)` 就是以它为基准写的。
     * 代回混合式得 `out_c = B_c(1 − e_c)`：与底色无关、逐通道精确，而且因为
     * `C_c ≤ B_c` 恒成立，α 在三条通道上**一致压暗**，某通道反亮在数学上不可能。
     *
     * 这是固定口径，不提供「跟随比例」滑杆：任何小于 1 的混合都只是把漂移留一半。
     */
    private fun followBgCh(c0: Int, bgCh: Int): Int {
        val t = bgCh.coerceIn(0, 255) / 255f
        return (c0 * t).roundToInt().coerceIn(0, 255)
    }

    /**
     * 曲线横轴取值 —— **全 App 唯一的入口**。
     *
     * 曲线点的 x 不再是"系统亮度"，而是这块位置的实际发光 Y。任何地方要查曲线
     * （渲染、读数、预览、标定回填）都必须走这里，否则"看到的"和"算出来的"会分叉，
     * 这正是之前两套 α 口径打架的成因。
     *
     * 底色未知时退回系统亮度：等价于假设白底（relY=1），与旧行为一致。
     */
    fun curveX(brightness: Float, bg: Int = sceneColor()): Float {
        val b = brightness.coerceIn(0f, 1f)
        // 纯黑（bg=0）是合法底色：Y 必须算出 0，这是"黑画面不发光"的物理端点，
        // 不能像 UNKNOWN_BG 那样退回亮度 —— 那会把纯黑当成满额发光。
        return LumAxis.yOf(bg, b)
    }

    /** 暗场抑制取哪一份底色：实测屏色 > 铺的测试底色 > 未知（未知时不抑制） */
    fun sceneColor(): Int = when {
        sceneBg != DarkScene.UNKNOWN_BG -> sceneBg
        testBackdrop != 0 -> testBackdrop
        else -> DarkScene.UNKNOWN_BG
    }

    /**
     * 最终生效的不透明度（交给渲染层的单层 α）。
     *
     * = 校色层 α₀（× OLED 暗场系数）叠一层白/黑薄层按 SRC_OVER 的合成结果：
     *   a_out = w + α_base·(1−w)，w = |刻度|/50。
     * 刻度正 → 叠白（提亮）、负 → 叠黑（压暗）、0 → 纯校色层。
     * 与颜色一起由同一个 w 推出、合计等于曲线目标与基准的差值；真实 α₀ 永远不写回。
     */
    fun effectiveAlpha(brightness: Float = 0.5f, bg: Int = sceneColor()): Float =
        effectiveColorAndAlpha(brightness, bg).second

    /** 遮罩盖在 [bg] 上之后的最终观感颜色 */
    fun compositeOver(bg: Int, brightness: Float = 0.5f): Int =
        ColorCompare.composite(bg, effectiveColor(brightness, bg), effectiveAlpha(brightness, bg))

    /**
     * 半像素（或任意小步长）移动。
     * @param dx 水平位移 px（正 = 右）
     * @param dy 垂直位移 px（正 = 下）
     */
    fun nudge(dx: Float, dy: Float) {
        centerX += dx
        centerY += dy
    }

    /**
     * 对称地把遮罩放大/缩小 [delta] px（宽度和高度各增加 2*delta，即每边 [delta]）。
     */
    fun growBy(delta: Float) {
        width = max(0.5f, width + delta * 2f)
        height = max(0.5f, height + delta * 2f)
    }

    /** 单边扩展（px）。side: 0=左 1=上 2=右 3=下 */
    fun addEdge(side: Int, delta: Float) {
        when (side) {
            0 -> edgeLeft += delta
            1 -> edgeTop += delta
            2 -> edgeRight += delta
            else -> edgeBottom += delta
        }
    }

    /**
     * 三通道各自的不透明度（红 / 绿 / 蓝），0 = 未设（跟随公共 α）。
     *
     * [ChannelCalib] 只读这一处：e_c = need_c，公共 α = max(e_c)，C_c = 255(1 − e_c/α)。
     * 上层不再保留「配比」这一层中间量 —— 它只是 e/α，没必要单独存在。
     */
    fun needAlphas(): FloatArray {
        val v = floatArrayOf(needRed, needGreen, needBlue)
        return FloatArray(3) { if (v[it].isFinite() && v[it] > 0f) v[it].coerceAtMost(1.2f) else 0f }
    }

    /** 有没有通道被单独设过（都未设 ⇒ 三通道同浓度 ⇒ 颜色必然纯黑） */
    fun hasNeed(): Boolean = needAlphas().any { it > 0f }

    /** 把数值限制在合理范围内，避免出现 0 尺寸或 NaN。 */
    fun sanitized(): MaskConfig {
        val c = copy()
        c.width = clampF(c.width, 0.5f, 8000f)
        c.height = clampF(c.height, 0.5f, 8000f)
        c.scale = clampF(c.scale, 1e-4f, 20f)
        c.rotation = clampF(c.rotation, -180f, 180f)
        c.cornerRadius = clampF(c.cornerRadius, 0f, 4000f)
        c.alpha = clampF(c.alpha, 0f, 1f)
        c.needRed = clampF(c.needRed, 0f, 1.2f)
        c.needGreen = clampF(c.needGreen, 0f, 1.2f)
        c.needBlue = clampF(c.needBlue, 0f, 1.2f)
        c.feather = clampF(c.feather, 0f, 300f)
        c.curveBaseAlpha = clampF(c.curveBaseAlpha, 0.01f, 1f)
        c.curve = BrightnessCurve.normalize(c.curve)
        c.edgeLeft = clampF(c.edgeLeft, -4000f, 4000f)
        c.edgeRight = clampF(c.edgeRight, -4000f, 4000f)
        c.edgeTop = clampF(c.edgeTop, -4000f, 4000f)
        c.edgeBottom = clampF(c.edgeBottom, -4000f, 4000f)
        c.red = c.red.coerceIn(0, 255)
        c.green = c.green.coerceIn(0, 255)
        c.blue = c.blue.coerceIn(0, 255)
        if (c.shape !in SHAPE_ELLIPSE..SHAPE_RECT) c.shape = SHAPE_ELLIPSE
        if (c.featherMode !in FEATHER_OUTER..FEATHER_BOTH) c.featherMode = FEATHER_OUTER
        if (c.backdropStyle !in BACKDROP_SOLID..BACKDROP_GRADIENT) c.backdropStyle = BACKDROP_SOLID
        if (!c.centerX.isFinite()) c.centerX = 0f
        if (!c.centerY.isFinite()) c.centerY = 0f
        return c
    }

    /**
     * 这份配置画出来是不是"根本看不见"。
     *
     * 两种坏法：
     *  1. 被四边内收 / 缩放到宽高 ≤1.5px（画出来是亚像素点，肉眼等于没有）；
     *  2. 整块被挪到屏幕外（旧版本允许直接拖动，误触很容易把中心拖成负数并落盘）。
     *
     * 这种配置一旦存下来，下次进 App 顶部就是全空的——用户会以为 App 坏了。
     * 所以加载/落盘时用它做一次体检，坏了就拉回默认机位（颜色等其它参数保留）。
     */
    fun isInvisible(screenW: Int, screenH: Int): Boolean {
        val r = rect(RectF())
        if (r.width() <= 1.5f || r.height() <= 1.5f) return true
        if (r.right <= 1f || r.bottom <= 1f) return true
        if (r.left >= screenW - 1f || r.top >= screenH - 1f) return true
        return false
    }

    /**
     * 把坏掉的几何拉回默认机位：只重置「在哪、多大」相关的量，
     * 颜色/不透明度/曲线/形状/圆角/旋转/羽化/开关全部沿用（旧实现走 Presets.build，
     * 会把 shape、rotation、cornerRadius、feather 一起重置成默认值，与注释承诺不符）。
     */
    fun repairedFor(screenW: Int, screenH: Int, density: Float): MaskConfig {
        val def = Presets.list.first().build(screenW, screenH, density, this)
        return copy(
            centerX = def.centerX,
            centerY = def.centerY,
            width = def.width,
            height = def.height,
            edgeLeft = 0f,
            edgeRight = 0f,
            edgeTop = 0f,
            edgeBottom = 0f,
            scale = 1f,
            enabled = enabled,
        )
    }

    fun toJson(): String = toJsonInternal(includeRuntime = false)

    /**
     * 给跨进程渲染方（LSPosed 模块）的 JSON：在落盘字段之外带上运行时状态
     * `sceneBg`、`testBackdrop`。
     *
     * 不写这两个字段时，SystemUI 进程里读到的 `sceneBg` 永远是 UNKNOWN：
     * 按底色比例缩放 C、OLED 暗场抑制这两条都会失效（LSP 通道渲染与 A/B 不一致）。
     * 落盘仍用 [toJson]，避免把工具态/瞬时屏色写进磁盘。
     */
    fun toRuntimeJson(): String = toJsonInternal(includeRuntime = true)

    private fun toJsonInternal(includeRuntime: Boolean): String = JSONObject().apply {
        put("en", enabled)
        put("cx", f(centerX)); put("cy", f(centerY))
        put("w", f(width)); put("h", f(height))
        put("el", f(edgeLeft)); put("er", f(edgeRight))
        put("et", f(edgeTop)); put("eb", f(edgeBottom))
        put("sc", f(scale)); put("ro", f(rotation))
        put("sh", shape); put("cr", f(cornerRadius))
        put("r", red); put("g", green); put("b", blue)
        put("a", f(alpha))
        put("fe", f(feather)); put("fm", featherMode)
        put("ce", curveEnabled)
        put("cba", f(curveBaseAlpha))
        if (curve.isNotEmpty()) put("cv", BrightnessCurve.toJsonArray(curve))
        put("gd", showGuides)
        put("ol", showOutline)
        put("hh", showHiddenHint)
        put("bs", backdropStyle)
        put("ds", darkSuppress)
        if (hasNeed()) {
            put("nr", f(needRed)); put("ng", f(needGreen)); put("nb", f(needBlue))
        }
        if (includeRuntime) {
            put("sb", sceneBg)
            put("tb", testBackdrop)
            put("cal", calibrating)
        }
        // sceneBg 是运行时屏色，落盘时刻意不写（toJson -> includeRuntime=false）
    }.toString()

    /**
     * 把当前方向下的配置旋转 90° 到另一个方向，用于用户第一次转屏、还没有该方向历史配置时的兜底。
     *
     * @param fromLandscape 当前配置所属方向是否为横屏
     * @param sourceW       当前（源）方向的屏幕宽度 px
     * @param sourceH       当前（源）方向的屏幕高度 px
     *
     * 竖屏 1080x2400 且摄像头在顶部居中 (540,118) 时：
     *  - 顺时针转 → 落在右侧长边 (2282, 540)
     *  - 逆时针转 → 落在左侧长边 (118, 540)
     * 这里按"逆时针"处理（最常见：手机向左横置时 Home 键在右侧）。
     */
    fun rotatedTo(fromLandscape: Boolean, sourceW: Int, sourceH: Int): MaskConfig {
        val c = copy()
        return if (!fromLandscape) {
            // 竖屏 -> 横屏（逆时针 90°）：newX = y, newY = srcW - x
            c.centerX = centerY
            c.centerY = sourceW - centerX
            c.rotation = wrapDeg(rotation - 90f)
            c
        } else {
            // 横屏 -> 竖屏（顺时针 90°）：newX = srcH - y, newY = x
            c.centerX = sourceH - centerY
            c.centerY = centerX
            c.rotation = wrapDeg(rotation + 90f)
            c
        }
    }

    private fun wrapDeg(d: Float): Float {
        var v = d
        while (v > 180f) v -= 360f
        while (v < -180f) v += 360f
        return v
    }

    companion object {
        private fun f(v: Float): Double = (v * 1000.0).roundToInt() / 1000.0

        private fun clampF(v: Float, lo: Float, hi: Float): Float =
            if (!v.isFinite()) lo else min(hi, max(lo, v))

        fun fromJson(text: String?): MaskConfig {
            if (text.isNullOrBlank()) return MaskConfig()
            return try {
                val o = JSONObject(text)
                MaskConfig(
                    enabled = o.optBoolean("en", true),
                    centerX = o.optDouble("cx", 540.0).toFloat(),
                    centerY = o.optDouble("cy", 55.5).toFloat(),
                    width = o.optDouble("w", 90.0).toFloat(),
                    height = o.optDouble("h", 90.0).toFloat(),
                    edgeLeft = o.optDouble("el", 0.0).toFloat(),
                    edgeRight = o.optDouble("er", 0.0).toFloat(),
                    edgeTop = o.optDouble("et", 0.0).toFloat(),
                    edgeBottom = o.optDouble("eb", 0.0).toFloat(),
                    scale = o.optDouble("sc", 1.0).toFloat(),
                    rotation = o.optDouble("ro", 0.0).toFloat(),
                    shape = o.optInt("sh", SHAPE_ELLIPSE),
                    cornerRadius = o.optDouble("cr", 0.0).toFloat(),
                    red = o.optInt("r", 0),
                    green = o.optInt("g", 0),
                    blue = o.optInt("b", 0),
                    alpha = o.optDouble("a", 0.0).toFloat(),
                    feather = o.optDouble("fe", 0.0).toFloat(),
                    featherMode = o.optInt("fm", FEATHER_OUTER),
                    curveEnabled = o.optBoolean("ce", false),
                    curve = BrightnessCurve.fromJsonArray(o.optJSONArray("cv")),
                    // 旧配置没有这个字段：回到默认 0.86，等价于「曲线值即绝对 α」
                    curveBaseAlpha = o.optDouble("cba", 0.86).toFloat().coerceIn(0f, 1f),
                    showGuides = o.optBoolean("gd", false),
                    showOutline = o.optBoolean("ol", false),
                    // 旧配置没有这个字段：默认开，行为与以前一致
                    showHiddenHint = o.optBoolean("hh", true),
                    backdropStyle = o.optInt("bs", BACKDROP_SOLID),
                    darkSuppress = o.optBoolean("ds", true),
                    needRed = o.optDouble("nr", 0.0).toFloat(),
                    needGreen = o.optDouble("ng", 0.0).toFloat(),
                    needBlue = o.optDouble("nb", 0.0).toFloat(),
                    // 运行时字段只在跨进程 provider 的 toRuntimeJson 里存在；落盘 JSON 没有，
                    // 冷启动保持 UNKNOWN_BG / 不铺，不能沿用上一次的屏色。
                    sceneBg = if (o.has("sb")) o.optInt("sb", DarkScene.UNKNOWN_BG) else DarkScene.UNKNOWN_BG,
                    testBackdrop = if (o.has("tb")) o.optInt("tb", 0) else 0,
                    calibrating = o.optBoolean("cal", false),
                ).sanitized()
            } catch (t: Throwable) {
                MaskConfig()
            }
        }
    }
}
