package com.udcmask.core

import android.graphics.Color
import kotlin.math.max

/**
 * OLED 暗场约束：纯黑（以及接近纯黑）画面不需要任何补偿。
 *
 * ## 物理前提
 *
 * OLED 的每个子像素是自发光器件。显示 #000000 时 R/G/B 全部关闭，
 * 屏下摄像头（UDC）区域的像素和周围像素一样输出 0，两者之间 **Δ = 0** ——
 * 本来就无色差。UDC 区域的差异只体现在「像素发光时」的开口率 / 驱动 /
 * 透光率上，也就是说失真是**乘性**的：
 *
 *     Δ_c ≈ (G_c − 1)·B_c           B_c = 0  ⇒  Δ_c = 0
 *
 * 所以需要的补偿量也应当随底色亮度一起趋于 0，而不是一个常数。
 *
 * ## 为什么这件事必须单独处理
 *
 * 常驻遮罩用的是单层 alpha 叠加：
 *
 *     P = (1−α)·B + α·C
 *
 * 当 B = 0 时 P = α·C —— 遮罩会**自己把纯黑画面点亮成一块亮斑**，
 * 比不补偿更糟。而这一层是加性的：它等价于「标量增益 s=(1−α)≤1
 * 加上常数偏置 O=α·C」，无法表达上面那个纯乘性模型（G 还可能 >1）。
 * 在只有悬浮层权限的前提下，能做到的最接近近似就是：
 * **按当前画面的发光量缩放 α**，让暗场的补偿自动淡出。真正逐通道的
 * 乘性补偿需要改下层像素（root / LSPosed / 系统色彩矩阵），单 APK 做不到。
 *
 * ## 判据用「最亮子像素」而不是视觉亮度
 *
 * 纯蓝 #0000FF 的 Rec709 亮度只有 0.07，但蓝子像素是满亮的，那一档照样
 * 有色差、照样要补偿；用视觉亮度会把它误判成暗场。所以这里用
 * `peak = max(R,G,B)/255` 判断「有没有子像素在发光」：
 * 纯黑 peak=0 → 系数 0；纯红/绿/蓝 peak=1 → 系数 1；深灰 #333333
 * peak=0.2 → 系数 1（不抑制）。只有真正接近黑的窄区间才平滑淡出。
 */
object DarkScene {

    /** 三通道都 ≤ 这个 8bit 值就当作「子像素全灭」 */
    const val OFF_LEVEL = 2

    /** peak 达到这个比例就完全不抑制（≈ #2E2E2E，深灰 #333333 已在其外） */
    const val FULL_PEAK = 0.18f

    /**
     * 未知底色（运行时没读到屏色、也没铺测试底色）不做任何抑制。
     *
     * 用 0（透明 ARGB，不可能是任何不透明屏幕色）而不是 -1：
     * -1 正好等于纯白 0xFFFFFFFF，把实测白底/白色测试底色误判成「未知」，
     * 界面会显示"未知"，也让 sentinel 与合法颜色撞车。
     */
    const val UNKNOWN_BG = 0

    fun peak(bg: Int): Float =
        max(max(Color.red(bg), Color.green(bg)), Color.blue(bg)) / 255f

    /** 视觉亮度，只用于报告显示，不参与抑制判据 */
    fun luma(bg: Int): Float =
        (0.2126f * Color.red(bg) + 0.7152f * Color.green(bg) + 0.0722f * Color.blue(bg)) / 255f

    /** 子像素是否全灭（纯黑或量化噪声） */
    fun isOff(bg: Int): Boolean =
        Color.red(bg) <= OFF_LEVEL && Color.green(bg) <= OFF_LEVEL && Color.blue(bg) <= OFF_LEVEL

    /**
     * 暗场补偿系数 0..1。纯黑 = 0，peak ≥ [FULL_PEAK] = 1，中间 smoothstep 过渡
     * （暗端比线性更快贴近 0，避免 #080808 这种近黑画面留下可见亮斑）。
     */
    fun factor(bg: Int): Float {
        if (bg == UNKNOWN_BG) return 1f
        if (isOff(bg)) return 0f
        val p = peak(bg)
        if (p >= FULL_PEAK) return 1f
        val t = (p / FULL_PEAK).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }

    /** 开关关闭 / 底色未知时原样返回 */
    fun factorFor(bg: Int, enabled: Boolean): Float =
        if (!enabled) 1f else factor(bg)

    /** 把暗场系数应用到已经算完亮度曲线/亮度增益的 α 上 */
    fun apply(alpha: Float, bg: Int, enabled: Boolean): Float =
        (alpha * factorFor(bg, enabled)).coerceIn(0f, 1f)

    /** 给 UI 的一句话说明；未生效时返回空串 */
    fun note(bg: Int, rawAlpha: Float, enabled: Boolean): String {
        if (!enabled || bg == UNKNOWN_BG) return ""
        val f = factor(bg)
        if (f >= 0.999f) return ""
        val from = String.format("%.2f%%", rawAlpha * 100f)
        val to = String.format("%.2f%%", rawAlpha * f * 100f)
        return when {
            f <= 0.0001f -> "OLED 纯黑：子像素全灭、无色差，遮罩已自动淡出（α $from → 0.00%）"
            else -> "暗场抑制：α $from → $to（补偿量随发光量缩放，系数 ${String.format("%.3f", f)}）"
        }
    }
}
