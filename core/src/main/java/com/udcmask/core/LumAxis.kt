package com.udcmask.core

import android.graphics.Color
import kotlin.math.roundToInt

/**
 * 亮度曲线的横轴：**这块位置实际发出多少光**，不是系统亮度。
 *
 * ## 为什么要换轴
 *
 * 系统亮度只是"这一档天花板有多高"，内容才是"占了天花板的多少"：
 *
 *     Y = k(系统亮度) × f(B_code)      f = sRGB 线性化（[Lum.relY]）
 *
 * 于是亮度拖到最暗、那一块却是白的时候，它不是"最暗"，而是**这一档能发出的最大光**。
 * 旧曲线把横轴只放在 k 上，白块和黑块在这根轴上挤成同一个点，实际发光差了一个量级，
 * 拟合只能取折中 —— 这就是"低亮度怎么调都不对"的来源。
 *
 * 换成 Y 之后所有 (内容, 亮度) 组合落到同一根轴上，同一条曲线就能覆盖白底、灰底、
 * 深色内容，不需要为每种底色各存一套。
 *
 * ## 不调用摄像头
 *
 * k 直接取系统亮度（0..1 线性），不做摄像头标定。标定那一步必须把预览停掉，
 * 而预览一停那一块就是纯黑 —— 测到的不是要测的东西。线性假设的误差集中在最低
 * 亮度段（面板在那里会压暗部），这一段的偏差由亮度曲线自己吸收。
 *
 * ## 与旧曲线的兼容
 *
 * 白底 `relY(255)=1`，所以 `Y ≡ 系统亮度`，横轴逐字节不变。只有记录在灰底/深色
 * 内容上的点才会移动 —— 而它们本来就该移动，因为它们代表的实际发光并不相同。
 */
object LumAxis {

    /** 白底（relY = 1）：新轴与旧轴在此完全重合 */
    const val WHITE: Int = 0xFFFFFFFF.toInt()

    /**
     * 这块位置的实际相对发光量（0..1，1 = 满亮白）。
     *
     * @param bg 遮罩底下的底色；[DarkScene.UNKNOWN_BG] = 不知道，退回系统亮度（等价于假设白底）
     * @param brightness 系统亮度 0..1
     */
    fun yOf(bg: Int, brightness: Float): Float {
        val b = brightness.coerceIn(0f, 1f)
        if (bg == DarkScene.UNKNOWN_BG) return b
        return (b * Lum.relY(bg)).coerceIn(0f, 1f)
    }

    /** 反查：给定 Y 和当前系统亮度，等效的白底灰阶码值是多少（只用于读数，不参与计算） */
    fun codeOf(y: Float, brightness: Float): Int {
        if (!y.isFinite() || !brightness.isFinite()) return 0
        val b = brightness.coerceIn(1e-4f, 1f)
        return Lum.encode((y / b).coerceIn(0f, 1f))
    }

    /** 一行读数：Y 以及它在当前亮度下等效的白底灰阶 */
    fun describe(y: Float, brightness: Float): String {
        if (!y.isFinite()) return "Y —（亮度/读数不可用）"
        val pctY = String.format("%.1f%%", y.coerceIn(0f, 1f) * 100f)
        if (y <= 0f) return "Y 0%（纯黑内容：不发光，任何遮罩都只会往回加光）"
        if (!brightness.isFinite()) return "Y $pctY（系统亮度不可用，等效灰阶 —）"
        val code = codeOf(y, brightness)
        return "Y $pctY（等效白底灰阶 #${String.format("%02X", code)}）"
    }
}
