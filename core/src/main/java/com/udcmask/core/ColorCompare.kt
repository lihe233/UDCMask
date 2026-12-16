package com.udcmask.core

import android.graphics.Color
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * 色差计算。
 *
 * 遮罩是半透明叠加，用户真正看到的是
 *
 *     合成色 = 底色 × (1 - α) + 遮罩色 × α
 *
 * 所以「遮罩到底把这一块往哪个方向拉了多少」是可以算出来的。
 * 这里提供两样东西：
 *
 *  1. [composite]：给定底色和遮罩色算合成色；
 *  2. [deltaE]：合成色与底色的色差（CIE76，ΔE），
 *     以及 [deltaLabel] 给出人话方向（偏绿 / 偏品红 / 整体偏暗…）。
 *
 * 读数含义要说清楚：Δ 是**遮罩引入的偏移量**，也就是你加的补偿量。
 * 它不一定越小越好——要中和屏幕偏绿就得主动往品红拉；
 * 它的作用是让"我到底调了多少、往哪个方向调"变成可读的数字，而不是盲调。
 */
object ColorCompare {

    /** 把遮罩色按 α 叠到底色上，得到实际观感颜色 */
    fun composite(bg: Int, fg: Int, alpha: Float): Int {
        val a = alpha.coerceIn(0f, 1f)
        val r = (Color.red(fg) * a + Color.red(bg) * (1f - a)).roundToInt().coerceIn(0, 255)
        val g = (Color.green(fg) * a + Color.green(bg) * (1f - a)).roundToInt().coerceIn(0, 255)
        val b = (Color.blue(fg) * a + Color.blue(bg) * (1f - a)).roundToInt().coerceIn(0, 255)
        return Color.rgb(r, g, b)
    }

    /**
     * 从「实测底色 B + 实测合成色 P + 遮罩色 C」反解等效不透明度。
     *
     * P = B·(1−α) + C·α ⇒ (P−B) = α·(C−B)，三通道做最小二乘：
     *
     *     α = Σ(P−B)(C−B) / Σ(C−B)²
     *
     * 屏幕的实际混合不一定是理想 sRGB 线性叠加，所以这个「实测 α」和配置里
     * 写的 α 往往有差；差值就是闭环校色要修正的那部分偏差。
     * 遮罩色与底色太接近（分母 ≈ 0）时无解，返回 NaN。
     */
    /** CIE76 色差（sRGB → XYZ → Lab，D65 白点） */
    fun deltaE(r1: Int, g1: Int, b1: Int, r2: Int, g2: Int, b2: Int): Float {
        val p = lab(r1, g1, b1)
        val q = lab(r2, g2, b2)
        val dl = p[0] - q[0]
        val da = p[1] - q[1]
        val db = p[2] - q[2]
        return sqrt(dl * dl + da * da + db * db).toFloat()
    }

    fun deltaE(c1: Int, c2: Int): Float =
        deltaE(Color.red(c1), Color.green(c1), Color.blue(c1), Color.red(c2), Color.green(c2), Color.blue(c2))

    /** ΔE 的人话分级 */
    fun deltaLevel(deltaE: Float): String = when {
        deltaE < 1f -> "肉眼基本看不出"
        deltaE < 2f -> "很轻微"
        deltaE < 3.5f -> "能看出来"
        deltaE < 6f -> "明显"
        else -> "很重"
    }

    /**
     * 合成色相对底色偏到哪个方向。
     * 返回如「偏绿」「偏品红」「整体偏暗」；偏差很小时返回「几乎一致」。
     */
    fun deltaLabel(dr: Int, dg: Int, db: Int): String {
        val m = max(abs(dr), max(abs(dg), abs(db)))
        if (m < 2) return "几乎一致"
        val same = (dr > 0 && dg > 0 && db > 0) || (dr < 0 && dg < 0 && db < 0)
        if (same && minOf(abs(dr), abs(dg), abs(db)) >= m * 0.6f) {
            return if (dr > 0) "整体偏亮" else "整体偏暗"
        }
        // 取贡献最大的两个通道，拼成色相名称
        val strongR = abs(dr) >= m * 0.5f
        val strongG = abs(dg) >= m * 0.5f
        val strongB = abs(db) >= m * 0.5f
        val positive = (if (dr > 0) 1 else 0) + (if (dg > 0) 1 else 0) + (if (db > 0) 1 else 0)
        val negative = (if (dr < 0) 1 else 0) + (if (dg < 0) 1 else 0) + (if (db < 0) 1 else 0)
        val pos = positive >= negative

        val r = if (pos) strongR && dr > 0 else strongR && dr < 0
        val g = if (pos) strongG && dg > 0 else strongG && dg < 0
        val b = if (pos) strongB && db > 0 else strongB && db < 0

        val name = when {
            r && g && b -> if (pos) "偏白" else "偏黑"
            r && g -> "偏黄"
            g && b -> "偏青"
            r && b -> "偏品红"
            r -> "偏红"
            g -> "偏绿"
            b -> "偏蓝"
            else -> "有偏移"
        }
        return name
    }

    fun hex(color: Int): String = String.format("#%02X%02X%02X", Color.red(color), Color.green(color), Color.blue(color))

    // ------------------------------------------------------------------

    private fun lab(r: Int, g: Int, b: Int): FloatArray {
        val rl = linear(r)
        val gl = linear(g)
        val bl = linear(b)

        // sRGB → XYZ（D65）
        val x = (0.4124564 * rl + 0.3575761 * gl + 0.1804375 * bl) / 0.95047
        val y = (0.2126729 * rl + 0.7151522 * gl + 0.0721750 * bl) / 1.00000
        val z = (0.0193339 * rl + 0.1191920 * gl + 0.9503041 * bl) / 1.08883

        val fx = f(x)
        val fy = f(y)
        val fz = f(z)
        return floatArrayOf(
            (116f * fy - 16f),
            (500f * (fx - fy)),
            (200f * (fy - fz)),
        )
    }

    private fun linear(v: Int): Double {
        val s = v.coerceIn(0, 255) / 255.0
        return if (s <= 0.04045) s / 12.92 else ((s + 0.055) / 1.055).pow(2.4)
    }

    private fun f(t: Double): Float {
        val v = if (t > 0.008856) Math.cbrt(t) else (7.787 * t + 16.0 / 116.0)
        return v.toFloat()
    }
}
