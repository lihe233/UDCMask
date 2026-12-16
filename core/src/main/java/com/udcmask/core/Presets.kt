package com.udcmask.core

/**
 * 机位模板。
 *
 * 这里**不再用"占屏幕高度的百分比"**来描述遮罩位置：屏下摄像头到屏幕顶边的距离
 * 基本是固定的物理尺寸（原版 App 就是 `top: 3.5px` + `30px` 的圆，对应约 3.5dp / 30dp），
 * 用 dp 表达才能在 6.1 寸和 6.9 寸、20:9 和 21:9 的机器上都落在同一个物理位置。
 * 用户再用 0.5px 微调贴到自己这台机器的实际接缝上。
 */
data class MaskPreset(
    val id: String,
    val name: String,
    val note: String,
    /** 中心 X 占屏幕宽度的比例（0.5 = 水平居中） */
    val nx: Float,
    /** 遮罩上沿距屏幕顶边多少 dp */
    val topDp: Float,
    /** 宽 / 高（dp） */
    val wDp: Float,
    val hDp: Float,
    /** 羽化占短边的比例 */
    val featherRatio: Float = 0f,
    val shape: Int = SHAPE_ELLIPSE,
) {
    fun build(screenW: Int, screenH: Int, density: Float, base: MaskConfig = MaskConfig()): MaskConfig {
        val d = if (density > 0.1f) density else 3f
        val w = (wDp * d).coerceAtLeast(2f)
        val h = (hDp * d).coerceAtLeast(2f)
        // 遮罩比屏幕还大时（如窄屏/折叠屏外屏套用 400dp 宽带模板）没有合法的
        // [w/2, screenW-w/2] 区间，coerceIn 会直接抛 IllegalArgumentException；
        // 这种情况按水平/垂直居中放置即可。
        val cx = if (w >= screenW) screenW / 2f
        else (screenW * nx).coerceIn(w / 2f, screenW - w / 2f)
        val cy = if (h >= screenH) screenH / 2f
        else (topDp * d + h / 2f).coerceIn(h / 2f, screenH - h / 2f)
        return base.copy(
            centerX = cx,
            centerY = cy,
            width = w,
            height = h,
            edgeLeft = 0f,
            edgeRight = 0f,
            edgeTop = 0f,
            edgeBottom = 0f,
            scale = 1f,
            rotation = 0f,
            shape = shape,
            cornerRadius = 0f,
            feather = (minOf(w, h) * featherRatio).coerceIn(0f, 40f),
            enabled = true,
        ).sanitized()
    }
}

object Presets {

    /**
     * 原版 App 的默认机位：30×30 的圆、上沿距顶 3.5、水平居中。
     *
     * 原版 CSS 是 `#sample-hole { top: 3.5px; width: 30px; height: 30px; left: 50%; }`，
     * CSS px ≈ dp，所以这里直接照着换算。
     */
    val ORIGINAL_TOP_DP = 3.5f
    val ORIGINAL_SIZE_DP = 30f

    val list: List<MaskPreset> = listOf(
        MaskPreset(
            "generic_top_center", "通用 · 顶部居中（原版默认）",
            "绝大多数屏下摄像头机型的机位：水平居中、直径 30dp、上沿距顶 3.5dp（= 原版 App 的默认值）",
            nx = 0.5f, topDp = ORIGINAL_TOP_DP, wDp = ORIGINAL_SIZE_DP, hDp = ORIGINAL_SIZE_DP,
        ),
        MaskPreset(
            "generic_top_left", "通用 · 顶部偏左",
            "少数机型机位偏左（内屏折叠机、平板）",
            nx = 0.30f, topDp = 3.5f, wDp = 30f, hDp = 30f,
        ),
        MaskPreset(
            "generic_top_right", "通用 · 顶部偏右",
            "折叠屏内屏常见：右上角",
            nx = 0.78f, topDp = 3.5f, wDp = 28f, hDp = 28f,
        ),
        MaskPreset(
            "fold_inner_right", "折叠屏 · 内屏右侧",
            "Fold 类内屏（相机在右侧竖排中上部）",
            nx = 0.955f, topDp = 300f, wDp = 26f, hDp = 26f,
        ),
        MaskPreset(
            "tiny_pinhole", "微小机位 · 顶部居中",
            "直径很小的屏下机位，先小后大更容易找到接缝",
            nx = 0.5f, topDp = 3.5f, wDp = 20f, hDp = 20f,
        ),
        MaskPreset(
            "wide_band", "横向条带 · 顶部",
            "屏幕顶部整条色差带（部分机型整条状态栏区域发绿/发灰）",
            nx = 0.5f, topDp = 0f, wDp = 400f, hDp = 70f, shape = SHAPE_ROUND_RECT,
        ),
    )

    /**
     * 当前屏幕尺寸下最可能贴合的一个。
     *
     * 就是原版的默认位置（30dp 圆、上沿 3.5dp、水平居中）——原版只针对 Axon 30，
     * 换成别的屏下机型时差个一两像素，用主页的半像素微调补上即可。
     */
    fun defaultFor(screenW: Int, screenH: Int, density: Float): MaskConfig {
        return list.first().build(screenW, screenH, density)
    }
}
