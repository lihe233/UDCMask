package com.udcmask.core

import org.json.JSONArray
import kotlin.math.roundToInt

/**
 * 一个亮度采样点。
 *
 * x = 屏幕亮度（0..1，0% ~ 100%）
 * r/g/b = 在这个亮度下肉眼觉得最合适的遮罩颜色
 * a = 在这个亮度下觉得最合适的不透明度（0..1）
 *
 * 人眼对不同亮度的感知不是线性的：屏幕越亮，摄像头那一小块"发白发绿"越明显，
 * 需要的遮罩就越浓；屏幕很暗时同样的遮罩又会显得一块黑斑。所以用法是
 * "在几个不同亮度下各调出一次舒服的值，然后让 App 在中间插值"。
 */
data class CurvePoint(
    val x: Float,
    val r: Int,
    val g: Int,
    val b: Int,
    val a: Float,
) {
    fun toArray(): JSONArray = JSONArray().apply {
        put(round3(x))
        put(r)
        put(g)
        put(b)
        put(round3(a))
    }

    /** 全 App 的亮度 / 不透明度读数统一两位小数，避免曲线点被截成整数 */
    fun describe(): String =
        "${String.format("%.2f", x * 100f)}%  →  R$r G$g B$b  α${String.format("%.2f", a * 100f)}%"

    companion object {
        private fun round3(v: Float): Double = (v * 1000f).roundToInt() / 1000.0

        fun fromArray(arr: JSONArray?): CurvePoint? {
            if (arr == null || arr.length() < 5) return null
            return CurvePoint(
                x = arr.optDouble(0, 0.0).toFloat().coerceIn(0f, 1f),
                r = arr.optInt(1, 0).coerceIn(0, 255),
                g = arr.optInt(2, 0).coerceIn(0, 255),
                b = arr.optInt(3, 0).coerceIn(0, 255),
                a = arr.optDouble(4, 0.0).toFloat().coerceIn(0f, 1f),
            )
        }
    }
}

/**
 * 曲线工具：排序 / 去重 / 线性插值 / JSON 互转。
 *
 * 之所以用"折线插值"而不是多项式拟合：采样点通常只有 3~6 个，多项式在两端容易
 * 过冲出离谱的值（比如暗处算出负 alpha）；折线单调、可预期，用户多采一个点就
 * 更贴合，符合"按自己的屏幕慢慢校"的使用方式。
 */
object BrightnessCurve {

    const val MAX_POINTS = 32

    /** 排序 + 同一亮度只保留最后一个 + 限制数量，保证插值输入是干净的 */
    fun normalize(points: List<CurvePoint>): List<CurvePoint> {
        if (points.isEmpty()) return emptyList()
        val cleaned = points
            .filter { it.x.isFinite() && it.a.isFinite() }
            .map {
                it.copy(
                    x = it.x.coerceIn(0f, 1f),
                    r = it.r.coerceIn(0, 255),
                    g = it.g.coerceIn(0, 255),
                    b = it.b.coerceIn(0, 255),
                    a = it.a.coerceIn(0f, 1f),
                )
            }
            .sortedBy { it.x }

        val out = ArrayList<CurvePoint>(cleaned.size)
        for (p in cleaned) {
            // 亮度差 < 0.5% 视为同一个点，后采的覆盖先采的
            if (out.isNotEmpty() && kotlin.math.abs(out.last().x - p.x) < 0.005f) {
                out[out.size - 1] = p
            } else {
                out.add(p)
            }
        }
        return if (out.size <= MAX_POINTS) out else out.subList(out.size - MAX_POINTS, out.size)
    }

    /**
     * normalize 的按引用缓存：配置里的 curve 列表一经生成就不再原地修改（改动都换新列表），
     * 渲染每帧（还可能一帧两次）都 normalize 会重复排序 + 分配。命中只认同一 List 实例，
     * 不会把内容已变的旧结果拿来用。
     */
    private class NormCache(val src: List<CurvePoint>, val out: List<CurvePoint>)
    @Volatile
    private var normCache: NormCache? = null

    private fun normalizeCached(points: List<CurvePoint>): List<CurvePoint> {
        if (points.isEmpty()) return emptyList()
        normCache?.let { if (it.src === points) return it.out }
        val out = normalize(points)
        normCache = NormCache(points, out)
        return out
    }

    /** 在 [x] 亮度处插值出一个完整的点；没有采样点时返回 null */
    fun sample(points: List<CurvePoint>, x: Float): CurvePoint? {
        // 亮度读不到时 x 可能是 NaN：不能让它落到「返回最后一个点」分支，
        // 否则会把最亮端 α 当成当前值；返回 null 让上层退回固定校色值
        if (!x.isFinite()) return null
        val p = normalizeCached(points)
        if (p.isEmpty()) return null
        val t = x.coerceIn(0f, 1f)
        if (t <= p.first().x) return p.first().copy(x = t)
        if (t >= p.last().x) return p.last().copy(x = t)
        for (i in 0 until p.size - 1) {
            val a = p[i]
            val b = p[i + 1]
            if (t >= a.x && t <= b.x) {
                val k = if (b.x - a.x < 1e-4f) 0f else (t - a.x) / (b.x - a.x)
                return CurvePoint(
                    x = t,
                    r = mix(a.r, b.r, k),
                    g = mix(a.g, b.g, k),
                    b = mix(a.b, b.b, k),
                    a = a.a + (b.a - a.a) * k,
                )
            }
        }
        return p.last()
    }

    fun toJsonArray(points: List<CurvePoint>): JSONArray = JSONArray().apply {
        for (p in normalize(points)) put(p.toArray())
    }

    fun fromJsonArray(arr: JSONArray?): List<CurvePoint> {
        if (arr == null || arr.length() == 0) return emptyList()
        val out = ArrayList<CurvePoint>(arr.length())
        for (i in 0 until arr.length()) {
            CurvePoint.fromArray(arr.optJSONArray(i))?.let { out.add(it) }
        }
        return normalize(out)
    }

    private fun mix(a: Int, b: Int, k: Float): Int =
        (a + (b - a) * k).roundToInt().coerceIn(0, 255)
}
