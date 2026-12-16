package com.udcmask.core

/**
 * 测试底色（对照板）。
 *
 * 判断色差必须先有一块"已知颜色"的参照面——否则你看到的是真实屏幕内容，
 * 根本不知道遮罩把它拉偏了多少。这里沿用原版 App 的做法：
 * 以遮罩为中心铺一块纯色并向外渐隐。
 *
 * ## 为什么要分组
 *
 * 反推补偿必须知道底色的**确切 RGB**，而且不同颜色干的是不同的活：
 *
 *  - **基本（必测）**：黑→深灰→灰→中灰→浅灰→白 这条中性渐变，用来算
 *    「屏幕亮度 → 需要多浓」的亮度曲线（纯黑同时是零补偿锚点）；
 *    纯红/纯绿/纯蓝 只点亮一个子像素，用来反推三个通道各自的浓度和颜色补偿。
 *  - **参考（选测）**：粉/浅绿/浅蓝/黄/青/品红这些混合色，只用来把曲线
 *    拟合得更贴近，不记也能用，记了更准。
 */
object TestBackdrop {

    data class Item(val name: String, val color: Int, val required: Boolean)

    private fun c(name: String, rgb: Int, required: Boolean) =
        Item(name, 0xFF000000.toInt() or rgb, required)

    /** 灰阶：校准亮度（黑→白，用来生成亮度曲线） */
    val GRAY: List<Item> = listOf(
        c("黑", 0x000000, true),
        c("深灰", 0x333333, true),
        c("灰", 0x666666, true),
        c("中灰", 0x999999, true),
        c("浅灰", 0xCCCCCC, true),
        c("白", 0xFFFFFF, true),
    )

    /** 三原色：校色（红/绿/蓝各记录一次，反解三通道压暗量与色差） */
    val PRIMARY: List<Item> = listOf(
        c("红", 0xFF0000, true),
        c("绿", 0x00FF00, true),
        c("蓝", 0x0000FF, true),
    )

    /** 基本档：灰阶 + 三原色。反推要靠它们，缺了就算不出来 */
    val BASIC: List<Item> = GRAY + PRIMARY

    /** 补充档：其他混合色，选测，让曲线拟合更贴合 */
    val REF: List<Item> = listOf(
        c("粉", 0xFF8888, false),
        c("浅绿", 0x88FF88, false),
        c("浅蓝", 0x8888FF, false),
        c("黄", 0xFFFF00, false),
        c("青", 0x00FFFF, false),
        c("品红", 0xFF00FF, false),
        c("淡黄", 0xFFFF88, false),
        c("淡青", 0x88FFFF, false),
        c("淡品红", 0xFF88FF, false),
    )

    /** 全部色卡（全屏校准的循环换色也用它） */
    val ITEMS: List<Item> = BASIC + REF

    fun nameOf(color: Int): String = ITEMS.firstOrNull { it.color == color }?.name ?: ColorHex.of(color)

    /** 全屏校准底部按钮点一下就换下一个 */
    fun next(current: Int): Int {
        val i = ITEMS.indexOfFirst { it.color == current }
        if (i < 0) return ITEMS[0].color
        return ITEMS[(i + 1) % ITEMS.size].color
    }
}

/** 小的十六进制格式化，避开 android.graphics.Color 依赖 */
internal object ColorHex {
    fun of(argb: Int): String = String.format("#%06X", argb and 0xFFFFFF)
}
