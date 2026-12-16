package com.udcmask.app.ui

import android.app.Dialog
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.ScrollView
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

/**
 * 实测这段文字在给定字号下占多宽（dp）。
 *
 * 用来给「定宽的数值框 / 标签列」算宽度：写死 dp 的话，位数一变（0.00% → 100.00%、
 * 1800ms → 600000ms、−0.5 → −4000.0 px）就会被挤成两行或者被截断。
 */
fun Context.textWidthDp(
    text: String,
    sizeSp: Float,
    mono: Boolean = false,
    bold: Boolean = false,
): Float {
    val p = Paint(Paint.ANTI_ALIAS_FLAG)
    p.textSize = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_SP, sizeSp, resources.displayMetrics,
    )
    p.typeface = Typeface.create(
        if (mono) Typeface.MONOSPACE else Typeface.DEFAULT,
        if (bold) Typeface.BOLD else Typeface.NORMAL,
    )
    return p.measureText(text) / resources.displayMetrics.density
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

/** 置灰不可点的按钮：条件不满足时的入口占位，尺寸与次按钮一致，但一眼看得出点不动 */
fun Context.disabledButton(label: String, heightDp: Float = 46f): TextView =
    tv(label, 14f, C.dim, bold = true).apply {
        gravity = Gravity.CENTER
        setPadding(dp(10f), 0, dp(10f), 0)
        background = roundRect(C.bg, dpf(12f), C.stroke, dpf(1f))
        isClickable = false
        isFocusable = false
        minimumHeight = dp(heightDp)
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            dp(heightDp),
        )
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

// ---------------------------------------------------------------------------
// 统一圆角弹窗：所有二级弹窗共用同一套卡片底、圆角、标题/正文与按钮样式
// ---------------------------------------------------------------------------

class CardDialogBuilder internal constructor(private val ctx: Context) {
    internal lateinit var dialog: Dialog
    private var titleText: String? = null
    private var messageText: CharSequence? = null
    private var cancelText: String? = null
    private var contentBlock: (LinearLayout.() -> Unit)? = null

    private class Action(
        val label: String,
        val primary: Boolean,
        val danger: Boolean,
        val onClick: (Dialog) -> Boolean,
    )

    private val actions = ArrayList<Action>()

    fun title(text: String) { titleText = text }
    fun message(text: CharSequence) { messageText = text }
    fun content(block: LinearLayout.() -> Unit) { contentBlock = block }

    /** [onClick] 返回 true = 执行后关闭弹窗；false = 留在弹窗内（例如输入校验未通过） */
    fun button(
        label: String,
        primary: Boolean = false,
        danger: Boolean = false,
        onClick: (Dialog) -> Boolean = { true },
    ) {
        actions.add(Action(label, primary, danger, onClick))
    }

    fun cancel(label: String = "取消") { cancelText = label }

    internal fun show(): Dialog {
        val dlg = Dialog(ctx, android.R.style.Theme_Material_Light_Dialog)
        dialog = dlg
        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = roundRect(C.card, ctx.dpf(20f), C.stroke, ctx.dpf(1f))
            setPadding(ctx.dp(18f), ctx.dp(18f), ctx.dp(18f), ctx.dp(12f))
            clipToOutline = true
        }
        val t = titleText?.takeIf { it.isNotBlank() }
        if (t != null) root.addView(ctx.tv(t, 17f, C.text, bold = true))
        val m = messageText?.takeIf { it.isNotBlank() }
        if (m != null) {
            val mv = ctx.tv(m, 12.5f, C.sub).apply {
                setLineSpacing(ctx.dpf(2.5f), 1f)
                setTextIsSelectable(true)
            }
            root.addView(
                mv,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = if (t != null) ctx.dp(8f) else 0 },
            )
        }
        contentBlock?.let { block ->
            val holder = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
            holder.block()
            if (holder.childCount > 0) {
                root.addView(
                    holder,
                    LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply { topMargin = if (t != null || m != null) ctx.dp(12f) else 0 },
                )
            }
        }
        if (actions.isNotEmpty()) {
            val col = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
            for (a in actions) {
                val b = if (a.danger) {
                    ctx.dangerButton(a.label, heightDp = 46f) {}
                } else {
                    ctx.button(a.label, primary = a.primary, heightDp = 46f) {}
                }
                b.setOnClickListener {
                    val close = try { a.onClick(dlg) } catch (_: Throwable) { true }
                    if (close) dlg.dismiss()
                }
                col.addView(
                    b,
                    LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        ctx.dp(46f),
                    ).apply { if (col.childCount > 0) topMargin = ctx.dp(8f) },
                )
            }
            root.addView(
                col,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = ctx.dp(16f) },
            )
        }
        cancelText?.let { label ->
            val c = ctx.tv(label, 13f, C.sub, bold = true).apply {
                gravity = Gravity.CENTER
                isClickable = true
                isFocusable = true
                setPadding(ctx.dp(8f), ctx.dp(12f), ctx.dp(8f), ctx.dp(6f))
                setOnClickListener { dlg.dismiss() }
            }
            root.addView(
                c,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = if (actions.isEmpty()) ctx.dp(12f) else ctx.dp(2f) },
            )
        }
        dlg.setContentView(root)
        dlg.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        dlg.setOnShowListener {
            val dm = ctx.resources.displayMetrics
            val w = (dm.widthPixels - ctx.dp(32f))
                .coerceAtMost(ctx.dp(400f))
                .coerceAtLeast(ctx.dp(240f))
            dlg.window?.setLayout(w, WindowManager.LayoutParams.WRAP_CONTENT)
        }
        dlg.show()
        return dlg
    }
}

fun Context.cardDialog(block: CardDialogBuilder.() -> Unit): Dialog =
    CardDialogBuilder(this).apply(block).show()

/** 弹窗里的可选项行：统一浅灰圆角 + 深色字，和卡片按钮同风格 */
fun Context.dialogOption(label: String, onClick: () -> Unit): TextView =
    tv(label, 13f, C.text).apply {
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(14f), dp(12f), dp(14f), dp(12f))
        background = rippleOf(roundRect(C.bg, dpf(12f), C.stroke, dpf(1f)))
        isClickable = true
        isFocusable = true
        setOnClickListener { onClick() }
    }

/** 带最大高度的可滚动文本块：长报告/ADB 命令/崩溃栈都放进统一圆角卡片内滚动 */
class MaxHeightScrollView(ctx: Context, private val maxH: Int) : ScrollView(ctx) {
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(maxH, MeasureSpec.AT_MOST))
        if (measuredHeight > maxH) setMeasuredDimension(measuredWidth, maxH)
    }
}

fun Context.dialogScrollText(
    text: CharSequence,
    mono: Boolean = false,
    textSizeSp: Float = 12f,
    maxHeightDp: Float = 320f,
): ScrollView {
    val tv = tv(text, textSizeSp, C.text).apply {
        if (mono) typeface = android.graphics.Typeface.MONOSPACE
        setLineSpacing(dpf(2.5f), 1f)
        setTextIsSelectable(true)
        setPadding(dp(10f), dp(8f), dp(10f), dp(8f))
    }
    val maxH = dp(maxHeightDp)
        .coerceAtMost((resources.displayMetrics.heightPixels * 0.52f).toInt())
        .coerceAtLeast(dp(100f))
    return MaxHeightScrollView(this, maxH).apply {
        background = roundRect(C.bg, dpf(12f), C.stroke, dpf(1f))
        addView(
            tv,
            ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )
    }
}
