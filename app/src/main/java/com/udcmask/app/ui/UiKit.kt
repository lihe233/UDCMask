package com.udcmask.app.ui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView

/**
 * 浅色主题调色板。
 *
 * 原版 App 就是白底（WebView 默认白），遮罩色块直接压在白色的底色渐变上。
 * 所以我们也不做深色：页面白、卡片白、文字深灰，遮罩和底色渐变一眼就能看清。
 */
object C {
    val window = 0xFFF7F9FC.toInt()   // 页面底（很浅的灰白，用来衬出白色卡片）
    val bg = 0xFFF4F6FA.toInt()       // 图表 / 次级面板底
    val card = 0xFFFFFFFF.toInt()     // 卡片
    val card2 = 0xFFF1F3F7.toInt()    // 次级按钮 / 胶囊
    val stroke = 0xFFE3E7EE.toInt()   // 分隔线 / 描边
    val text = 0xFF17191E.toInt()     // 主文字
    val sub = 0xFF5F6875.toInt()      // 次文字
    val dim = 0xFF98A1AE.toInt()      // 说明文字
    val accent = 0xFF2F6FED.toInt()   // 主色
    val accentDeep = 0xFFE7EFFF.toInt() // 主色的浅底（选中态背景）
    val ok = 0xFF0E9F6E.toInt()
    val warn = 0xFFD08000.toInt()
    val danger = 0xFFD93025.toInt()
    val dangerBg = 0xFFFFF1F0.toInt()
    val dangerStroke = 0xFFF3C2BE.toInt()
    val ripple = 0x202F6FED
}

fun Context.dp(v: Float): Int = (v * resources.displayMetrics.density + 0.5f).toInt()
fun Context.dpf(v: Float): Float = v * resources.displayMetrics.density

fun roundRect(color: Int, radiusPx: Float, strokeColor: Int = 0, strokePx: Float = 0f): GradientDrawable {
    val d = GradientDrawable()
    d.shape = GradientDrawable.RECTANGLE
    d.setColor(color)
    d.cornerRadius = radiusPx
    if (strokePx > 0f && strokeColor != 0) d.setStroke(strokePx.toInt().coerceAtLeast(1), strokeColor)
    return d
}

fun rippleOf(content: Drawable, rippleColor: Int = C.ripple): Drawable =
    RippleDrawable(ColorStateList.valueOf(rippleColor), content, null)

fun Context.spannable(main: String, tail: String, tailColor: Int = C.dim): CharSequence {
    val s = SpannableString(main + tail)
    s.setSpan(
        ForegroundColorSpan(tailColor),
        main.length,
        s.length,
        Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
    )
    return s
}

/** 统一风格的文本控件 */
fun Context.tv(
    text: CharSequence,
    sizeSp: Float = 13.5f,
    color: Int = C.text,
    bold: Boolean = false,
): TextView = TextView(this).apply {
    this.text = text
    setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
    setTextColor(color)
    if (bold) setTypeface(typeface, android.graphics.Typeface.BOLD)
    includeFontPadding = false
}

/** 主按钮 / 次按钮：主按钮更高更粗，次按钮带描边，层级一眼能分清 */
fun Context.button(
    label: String,
    primary: Boolean = false,
    heightDp: Float = 50f,
    onTap: () -> Unit,
): TextView {
    val bgColor = if (primary) C.accent else C.card2
    val fg = if (primary) 0xFFFFFFFF.toInt() else C.text
    return tv(label, if (primary) 15f else 14f, fg, bold = true).apply {
        gravity = Gravity.CENTER
        setPadding(dp(10f), 0, dp(10f), 0)
        background = rippleOf(
            roundRect(
                bgColor,
                dpf(12f),
                if (primary) 0 else C.stroke,
                if (primary) 0f else dpf(1f),
            ),
        )
        isClickable = true
        isFocusable = true
        minimumHeight = dp(heightDp)
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            dp(heightDp),
        )
        setOnClickListener { onTap() }
    }
}

/** 危险操作按钮（清除/删除类）：浅红底 + 红字描边，显眼但与主操作分开 */
fun Context.dangerButton(
    label: String,
    heightDp: Float = 48f,
    onTap: () -> Unit,
): TextView = tv(label, 14f, C.danger, bold = true).apply {
    gravity = Gravity.CENTER
    setPadding(dp(10f), 0, dp(10f), 0)
    background = rippleOf(roundRect(C.dangerBg, dpf(12f), C.dangerStroke, dpf(1f)))
    isClickable = true
    isFocusable = true
    minimumHeight = dp(heightDp)
    layoutParams = LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT,
        dp(heightDp),
    )
    setOnClickListener { onTap() }
}

/** 小胶囊按钮（并排放置）：足够高的点击热区和上下留白 */
fun Context.chip(label: String, accent: Boolean = false, onTap: () -> Unit): TextView {
    return tv(label, 13f, if (accent) 0xFFFFFFFF.toInt() else C.text, bold = true).apply {
        gravity = Gravity.CENTER
        background = rippleOf(
            roundRect(
                if (accent) C.accent else C.card2,
                dpf(10f),
                if (accent) 0 else C.stroke,
                if (accent) 0f else dpf(1f),
            ),
        )
        isClickable = true
        isFocusable = true
        minimumHeight = dp(44f)
        setPadding(dp(14f), dp(11f), dp(14f), dp(11f))
        setOnClickListener { onTap() }
    }
}

fun LinearLayout.addFull(v: View, topMarginDp: Float = 0f) {
    val lp = LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT,
        LinearLayout.LayoutParams.WRAP_CONTENT,
    )
    lp.topMargin = context.dp(topMarginDp)
    addView(v, lp)
}

fun Context.divider(): View = View(this).apply {
    layoutParams = LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT,
        dp(1f),
    ).apply { topMargin = dp(6f); bottomMargin = dp(6f) }
    setBackgroundColor(C.stroke)
}
