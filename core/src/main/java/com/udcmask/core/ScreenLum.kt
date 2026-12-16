package com.udcmask.core

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.pow

/**
 * 屏幕**真正发出多少光** —— 用正对屏幕的那颗摄像头去量。
 *
 * ## 为什么系统亮度不够
 *
 * `SCREEN_BRIGHTNESS`（0..1）只是**设定值**，不是光。同一档设定值，换面板、换 γ、
 * 换 UDC 区域的驱动补偿，实际光输出能差一大截；而且 UDC 区域像素密度低、
 * 还常年叠着一层软件补偿，它跟旁边正常区域的亮度**本来就不是一条线**。
 * 系统亮度唯一的好处是：它是全屏唯一统一、唯一可比的标量，所以它天然该当**横轴**。
 * 但它不能当纵轴 —— 纵轴必须是实测的光。
 *
 * ## 相机怎么才能读数
 *
 * 屏下模组正对着屏幕背面。屏幕亮起来时，自发光会漏进模组，形成一层"雾"，
 * 这层雾的强度就正比于屏幕这一刻发出的光。所以摄像头**能**测屏幕亮度 ——
 * 前提是别让它把这点光自动补偿掉：
 *
 *  1. `CONTROL_AE_LOCK = true`（关键）。AE 一开，屏幕变亮它就把曝光压下来，
 *     读数恒定，测出来永远是"一样亮"，等于没测。
 *  2. 立刻读回当帧的 `SENSOR_SENSITIVITY`（ISO）与 `SENSOR_EXPOSURE_TIME`（ns），
 *     用 `Y / (ISO × 曝光秒)` 归一化 —— 相机测光的标准做法，这样不同曝光下可比。
 *  3. 色块自身的颜色也要折进去：量到的是"这个颜色在这个亮度下发出的光"，
 *     除以它的相对亮度 [Lum.relY]，才是"同一亮度档下这块屏的能力"。
 *
 * 折完之后的量叫**相对照度**，只有相对意义（跨机型差一个镜头透过率常数），
 * 但在同一台机器上单调、可比较，正好用来拟合"系统亮度 → 实际光强"的响应曲线。
 *
 * ## 这条响应曲线有什么用
 *
 * 拟合出来的 `f(b)` 就是面板的亮度响应（近似 `b^γ`）。有了它，任何一档系统亮度下
 * "这块屏实际发出多少光"都能算，而不是拿设定值当光用。遮罩要压的是光，
 * 所以补偿量必须按 `f(b)` 折算 —— 这正是亮度曲线纵轴该有的东西。
 */
object ScreenLum {

    /** 一次测光的原始读数（相机侧填，core 只负责算） */
    data class Reading(
        /** 采样区 Y 均值（0..255，来自 YUV 的 Y 平面） */
        val y: Float,
        /** 当帧 ISO（SENSOR_SENSITIVITY） */
        val iso: Float,
        /** 当帧曝光时间，纳秒（SENSOR_EXPOSURE_TIME） */
        val exposureNs: Long,
        /** 采样时铺的色块颜色（ARGB） */
        val patch: Int,
        /** 采样那一刻的系统亮度 0..1（NaN = 读不到） */
        val brightness: Float = Float.NaN,
    ) {
        fun valid(): Boolean =
            y.isFinite() && y > 0f && iso.isFinite() && iso > 0f && exposureNs > 0L

        companion object {
            val NONE = Reading(Float.NaN, Float.NaN, 0L, 0, Float.NaN)
        }
    }

    /** 采样区太暗时不给值：除以接近 0 的 relY 会把噪声放大几千倍 */
    private const val MIN_PATCH_Y = 0.02f

    /**
     * 相对照度：`Y / (ISO × 曝光秒)`，再按色块自身亮度折算。
     *
     * 除以色块 relY 的用意：同样一档屏幕亮度，铺白块和铺中灰块，摄像头读到的 Y
     * 天然差好几倍，但那不是屏幕变了。折掉这层，剩下的才是"屏幕能力"。
     * 色块太暗（relY < 2%）直接返回 NaN —— 那种信噪比下算出来的数没有意义，
     * 宁可空着让人换个亮色块，也不给一个看着精确的假数。
     */
    fun relativeLux(r: Reading): Float {
        if (!r.valid()) return Float.NaN
        val gain = Lum.relY(r.patch)
        if (gain < MIN_PATCH_Y) return Float.NaN
        val t = r.exposureNs / 1e9f
        if (!(t > 0f)) return Float.NaN
        val v = r.y / (r.iso * t) / gain
        return if (v.isFinite() && v > 0f) v else Float.NaN
    }

    /**
     * 亮度响应曲线上的一个实测点。
     *
     * [bright] 是采样时的系统亮度，[lux] 是 [relativeLux]，[luxNorm] 是归一化到
     * 本机最亮那一档之后的值（0..1）—— 图上画的是它，因为没有跨设备的绝对基准。
     */
    data class Point(val bright: Float, val lux: Float, val luxNorm: Float, val label: String = "")

    /**
     * 把一组实测读数整理成曲线点，并归一化。
     *
     * 归一化基准取**本组里最大的那个 lux**，不是固定值：绝对值取决于镜头透过率，
     * 换机型就变，拿它当 1.0 没有意义。归一化之后纵轴是"这台机器这一档能发出
     * 满亮度的百分之多少"，跨档可比，也能直接和 α 曲线放同一张图里读趋势。
     */
    fun points(readings: List<Reading>): List<Point> {
        val raw = readings.mapNotNull { r ->
            val l = relativeLux(r)
            if (!l.isFinite() || !r.brightness.isFinite()) null else r.brightness to l
        }
        if (raw.isEmpty()) return emptyList()
        val peak = raw.maxOf { it.second }
        if (!(peak > 0f)) return emptyList()
        // 同一亮度档测过多次（比如换了色块复核）只留最后一条，和标定点同一套规矩
        val latest = LinkedHashMap<Int, Pair<Float, Float>>()
        for ((b, l) in raw) latest[(b * 200f).toInt()] = b to l
        return latest.values
            .map { (b, l) -> Point(b, l, (l / peak).coerceIn(0f, 1f)) }
            .sortedBy { it.bright }
    }

    /**
     * 用幂律 `f(b) = b^γ` 拟合实测点，返回 γ。
     *
     * 面板响应在中间段基本是幂律，所以这是最省参数、也最不容易过拟合的描述；
     * 点数 < 2 或全在同一个亮度档时返回 NaN（拟不出斜率，别硬给）。
     */
    fun fitGamma(pts: List<Point>): Float {
        // 只取归一化后不太暗的点：暗端信噪比差，且幂律在极暗处本来就不准
        val use = pts.filter { it.bright > 0.02f && it.luxNorm > 1e-4f }
        if (use.size < 2) return Float.NaN
        if (use.maxOf { it.bright } - use.minOf { it.bright } < 0.05f) return Float.NaN
        // 对 ln f = γ ln b 做最小二乘（过原点）
        var num = 0.0
        var den = 0.0
        for (p in use) {
            val x = kotlin.math.ln(p.bright.toDouble())
            val y = kotlin.math.ln(p.luxNorm.toDouble())
            num += x * y
            den += x * x
        }
        if (den <= 1e-9) return Float.NaN
        val g = (num / den).toFloat()
        return if (g.isFinite()) g.coerceIn(0.5f, 4f) else Float.NaN
    }

    /** 采样框内 Y 均值：先按行累加再除，避免大图一次乘溢出 */
    fun meanY(
        yPlane: ByteArray,
        rowStride: Int,
        width: Int,
        height: Int,
        pixelStride: Int = 1,
    ): Float {
        if (width <= 0 || height <= 0 || yPlane.isEmpty() || pixelStride <= 0) return Float.NaN
        val size = yPlane.size
        var sum = 0.0
        var n = 0
        for (row in 0 until height) {
            val base = row * rowStride
            // 逐行按像素步长读；pixelStride > 1 时相邻 Y 之间有 padding，不能当连续数组
            if (base < 0 || base + (width - 1) * pixelStride >= size) break
            var idx = base
            for (col in 0 until width) {
                sum += (yPlane[idx].toInt() and 0xFF)
                idx += pixelStride
            }
            n += width
        }
        return if (n > 0) (sum / n).toFloat() else Float.NaN
    }

    /**
     * 采样框内 Y 的**中位数**。
     *
     * 比均值抗干扰：开相机时屏下那块像素被驱动关掉，画面正中是一个稳定的纯黑块，
     * 它会按面积把均值往下拉。黑块面积占比固定时，均值被拉低的**比例**也固定，
     * 跨亮度档比比值其实还成立；但一旦黑块大小随预览分辨率变化，比例就变了。
     * 中位数只要黑块不占到一半以上，读数就完全不受它影响 —— 屏幕正常区域占绝大多数，
     * 所以这里直接用中位数，比任何"扣掉黑块"的补丁都稳。
     */
    fun medianY(
        yPlane: ByteArray,
        rowStride: Int,
        width: Int,
        height: Int,
        pixelStride: Int = 1,
    ): Float {
        if (width <= 0 || height <= 0 || yPlane.isEmpty() || pixelStride <= 0) return Float.NaN
        val size = yPlane.size
        val hist = IntArray(256)
        var n = 0
        for (row in 0 until height) {
            val base = row * rowStride
            if (base < 0 || base + (width - 1) * pixelStride >= size) break
            var idx = base
            for (col in 0 until width) {
                hist[yPlane[idx].toInt() and 0xFF]++
                idx += pixelStride
            }
            n += width
        }
        if (n == 0) return Float.NaN
        val half = n / 2
        var acc = 0
        for (v in 0 until 256) {
            acc += hist[v]
            // 严格大于：n=1 时 half=0，用 >= 会在 hist[0]=0 处直接返回 0
            if (acc > half) return v.toFloat()
        }
        return 255f
    }

    /** 诊断文案：把一次读数原样摊开，数值不对时能一眼看出是哪一项崩了 */
    fun describe(r: Reading): String {
        if (!r.valid()) return "读数无效（Y=${fmt(r.y)} ISO=${fmt(r.iso)} t=${r.exposureNs}ns）"
        val l = relativeLux(r)
        val g = Lum.relY(r.patch)
        val pct = if (l.isFinite()) String.format("%.3f", l) else "—"
        return "Y ${String.format("%.1f", r.y)} · ISO ${String.format("%.0f", r.iso)}" +
            " · t ${String.format("%.2f", r.exposureNs / 1e6f)}ms" +
            " · 色块 relY ${String.format("%.3f", g)}" +
            " · 照度 $pct"
    }

    private fun fmt(v: Float): String = if (v.isFinite()) String.format("%.1f", v) else "—"
}
