package com.udcmask.core

import android.graphics.Color
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * 真实（相对）亮度。
 *
 * ## 为什么必须单独有这个东西
 *
 * 以前各处算「亮度」都是直接对 sRGB **编码值**加权：
 *
 *     L = 0.2126·R + 0.7152·G + 0.0722·B      // R/G/B 是 0..255 的编码值
 *
 * 这是 **luma（Y′）**，是给人眼均匀感设计的，不是物理光强。sRGB 是带 gamma 的编码，
 * 编码值 128 实际只发出约 21.6% 的光，而上面这个式子会算成 50% —— 暗部被高估 2.3 倍。
 * 拿它当横轴做「亮度曲线」，暗端的形状必然是错的：曲线在暗部看起来平，
 * 实际光强却已经掉了一半。
 *
 * 真正对应「屏幕这一刻发出多少光」的是把编码值**线性化**之后的 Y：
 *
 *     c = v / 255
 *     c_lin = c ≤ 0.04045 ? c/12.92 : ((c+0.055)/1.055)^2.4
 *     Y = 0.2126729·R_lin + 0.7151522·G_lin + 0.0721750·B_lin
 *
 * 这套系数就是 sRGB → XYZ 的 Y 行（D65），[ColorCompare] 的 Lab 里用的是同一组，
 * 所以这里的 Y 和那儿的 L* 严格自洽。
 *
 * ## 它是「相对」的
 *
 * Y 只到 1.0（纯白 = 1.0），不是 nits。要换成绝对亮度得有屏幕峰值亮度这个外部参数，
 * Android 上并没有可靠接口（`Display.HdrCapabilities` 只在少数机器给得出数），
 * 所以这里只提供相对值 —— 它单调、可比较、能直接当曲线横轴，这就够用了。
 */
object Lum {

    /** sRGB 单通道（0..255）→ 线性光强（0..1） */
    fun linear(v: Int): Float {
        val c = v.coerceIn(0, 255) / 255.0
        return (if (c <= 0.04045) c / 12.92 else ((c + 0.055) / 1.055).pow(2.4)).toFloat()
    }

    /** 颜色 → 线性相对亮度 Y（0..1，纯白 = 1.0） */
    fun relY(color: Int): Float =
        relY(Color.red(color), Color.green(color), Color.blue(color))

    fun relY(r: Int, g: Int, b: Int): Float =
        0.2126729f * linear(r) + 0.7151522f * linear(g) + 0.0721750f * linear(b)

    /** 线性光强 → sRGB 编码值（0..255），用于反查「这个亮度对应多亮的灰」 */
    fun encode(y: Float): Int {
        if (!y.isFinite()) return 0
        val c = y.coerceIn(0f, 1f).toDouble()
        val s = if (c <= 0.0031308) c * 12.92 else 1.055 * c.pow(1.0 / 2.4) - 0.055
        // 与正向合成同一取整口径：四舍五入到最近码值，截断会整体偏暗 1 码
        return (s * 255.0).roundToInt().coerceIn(0, 255)
    }
}
