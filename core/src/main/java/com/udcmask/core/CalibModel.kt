package com.udcmask.core

import android.graphics.Color
import org.json.JSONArray
import org.json.JSONObject

/**
 * 一条校色标定点。
 *
 * 用户「手动调色」时，是**自己判断**在某个测试底色、某个屏幕亮度下，把遮罩颜色 C
 * 和不透明度 α 调到看着最舒服。这个判断是主观的，不能假设 ΔE→0，也不能假设
 * 各档底色要保持同一个 ΔE。所以一个标定点只忠实记录四件事：
 *
 *     (底色 B, 屏幕亮度 L, 遮罩色 C, 不透明度 α)
 *
 * 由此可以算出这个点认可的「最终观感色」：
 *
 *     P = (1−α)·B + α·C
 *
 * 如果这一刻还做了闭环截屏取色，会额外记下**屏幕实测的合成色** [comp]，
 * 它比公式算出来的 P 更可信（真机混合不是理想线性），
 * 分通道校色会用它反推每通道的有效不透明度，见 [ChannelCalib]。
 *
 * 1.19.0 起原先挂在这个文件里的拟合器（岭回归、固定值/仿射报告）已全部删除：
 * 现在只保留标定点这个数据结构，供 [DualCurve] 和持久化使用。
 */
data class CalibSample(
    val bg: Int,
    val brightness: Float,
    val r: Int,
    val g: Int,
    val b: Int,
    val alpha: Float,
    /** 截屏实测的合成色（ARGB）；0 = 没测过。黑色实测值是 0xFF000000，不会撞哨兵 */
    val comp: Int = 0,
    /**
     * 记录这一点时**摄像头实测**的相对照度（[ScreenLum.relativeLux]，NaN = 没测）。
     *
     * 注意它和 [lum] 那种"从底色换算出来的理论值"完全是两回事：
     * 理论值只说明"这块底色编码上多亮"，跟屏幕实际发出多少光差着一层面板响应；
     * 这个数是真让屏下模组读出来的。亮度曲线的纵轴只认它。
     */
    val lux: Float = Float.NaN,
) {
    val color: Int get() = Color.rgb(r, g, b)

    /** 这一点用户认可的最终观感色（公式推算） */
    fun target(): Int = ColorCompare.composite(bg, color, alpha)

    /** 有闭环实测就优先用实测观感，否则才退回公式推算值 */
    fun observed(): Int = if (hasMeasurement()) comp else target()

    fun hasMeasurement(): Boolean = comp != 0

    /** 有没有摄像头实测照度（决定亮度曲线能不能画出真实测的那条） */
    fun hasLux(): Boolean = lux.isFinite() && lux > 0f

    /** 亮度读不到时写 NaN，拟合会自动忽略这个维度 */
    fun hasBrightness(): Boolean = brightness.isFinite() && brightness in 0f..1f

    fun describe(): String {
        val l = if (hasBrightness()) "${(brightness * 100f).toInt()}%亮" else "亮度未知"
        val tag = if (hasMeasurement()) "P实测" else "P推算"
        val luxTxt = if (hasLux()) "  照度${String.format("%.3f", lux)}" else ""
        return "${ColorHex.of(bg)} @$l  →  C #${"%06X".format(color and 0xFFFFFF)}" +
            "  α${String.format("%.2f", alpha * 100f)}%  $tag ${ColorHex.of(observed())}$luxTxt"
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("bg", bg)
        put("l", if (hasBrightness()) brightness.toDouble() else "null")
        put("r", r); put("g", g); put("b", b)
        put("a", alpha.toDouble())
        if (hasMeasurement()) put("p", comp)
        if (hasLux()) put("lux", lux.toDouble())
    }

    companion object {
        fun fromJson(o: JSONObject?): CalibSample? {
            if (o == null) return null
            return try {
                val lv = o.opt("l")
                val l = if (lv is Number) lv.toFloat() else Float.NaN
                CalibSample(
                    bg = o.optInt("bg", 0),
                    brightness = l,
                    r = o.optInt("r", 0).coerceIn(0, 255),
                    g = o.optInt("g", 0).coerceIn(0, 255),
                    b = o.optInt("b", 0).coerceIn(0, 255),
                    alpha = o.optDouble("a", 0.86).toFloat().coerceIn(0f, 1f),
                    comp = o.optInt("p", 0),
                    lux = o.optDouble("lux", Double.NaN).toFloat(),
                )
            } catch (t: Throwable) {
                null
            }
        }

        fun toJsonArray(list: List<CalibSample>): JSONArray = JSONArray().apply {
            for (s in list) put(s.toJson())
        }

        fun fromJsonArray(arr: JSONArray?): List<CalibSample> {
            if (arr == null) return emptyList()
            val out = ArrayList<CalibSample>(arr.length())
            for (i in 0 until arr.length()) {
                fromJson(arr.optJSONObject(i))?.let { out += it }
            }
            return out
        }
    }
}
