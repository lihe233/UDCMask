package com.udcmask.app.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import java.util.Locale
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.roundToInt

fun fmt(v: Float, decimals: Int = 1): String =
    String.format(Locale.US, "%.${decimals}f", v)

/**
 * 定宽的单行数值框：永远不换行，放不下时自动缩小字号。
 *
 * 数值框的宽度是固定的（不然滑杆会随读数长短来回抖），但读数位数会变：
 * 总不透明度 0.00% → 100.00%、采样间隔 1800ms → 600000ms、四边 −0.5 → −4000.0 px。
 * 写死宽度的 TextView 遇到多一位就被挤成两行、把整行撑高；这里统一兜住 ——
 * 宽度够就用基准字号，不够就等比缩小（下限 [minScale]），宁可字小一点也不换行。
 */
class NumView(
    ctx: Context,
    sizeSp: Float,
    color: Int,
    mono: Boolean = true,
    bold: Boolean = true,
    private val minScale: Float = 0.62f,
) : TextView(ctx) {

    private val basePx = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_SP, sizeSp, resources.displayMetrics,
    )
    private val minPx = basePx * minScale
    private val probe = Paint(Paint.ANTI_ALIAS_FLAG)

    init {
        setTextSize(TypedValue.COMPLEX_UNIT_PX, basePx)
        setTextColor(color)
        typeface = Typeface.create(
            if (mono) Typeface.MONOSPACE else Typeface.DEFAULT,
            if (bold) Typeface.BOLD else Typeface.NORMAL,
        )
        includeFontPadding = false
        isSingleLine = true
    }

    override fun onTextChanged(text: CharSequence?, start: Int, before: Int, count: Int) {
        super.onTextChanged(text, start, before, count)
        refit()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        refit()
    }

    /** 按当前可用宽度重新定字号：够宽用基准字号，放不下才等比缩小 */
    private fun refit() {
        val t = text ?: return
        val avail = width - paddingLeft - paddingRight
        if (avail <= 0 || t.isEmpty()) return
        probe.typeface = typeface
        probe.textSize = basePx
        val want = probe.measureText(t, 0, t.length)
        val size = if (want <= avail) basePx
        else (basePx * avail / want * 0.98f).coerceAtLeast(minPx)
        if (abs(textSize - size) > 0.01f) setTextSize(TypedValue.COMPLEX_UNIT_PX, size)
    }
}

// ---------------------------------------------------------------------------
// 卡片
// ---------------------------------------------------------------------------

class Card(ctx: Context, title: String? = null, hint: String? = null) : LinearLayout(ctx) {

    init {
        orientation = VERTICAL
        background = roundRect(C.card, context.dpf(16f), C.stroke, context.dpf(1f))
        setPadding(context.dp(14f), context.dp(13f), context.dp(14f), context.dp(13f))
        if (title != null) {
            addView(context.tv(title, 14.5f, C.text, bold = true))
            if (hint != null) {
                val h = context.tv(hint, 11.5f, C.sub)
                h.setLineSpacing(context.dpf(2f), 1f)
                val lp = LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                lp.topMargin = context.dp(4f)
                addView(h, lp)
            }
            val gap = View(context)
            addView(gap, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, context.dp(6f)))
        }
    }

    fun body(): Card = this
}

// ---------------------------------------------------------------------------
// 数值行：标签 + [−] 数值 [+]（点数值可直接输入）
// ---------------------------------------------------------------------------

class ParamRow(
    ctx: Context,
    private val labelText: String,
    private val unit: String = "",
    private val decimals: Int = 1,
    private val min: Float,
    private val max: Float,
    private val getter: () -> Float,
    private val setter: (Float) -> Unit,
) : LinearLayout(ctx) {

    var step: Float = 0.5f
    var onAfterChange: (() -> Unit)? = null

    private val valueView: TextView
    private val labelView: TextView

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = context.dp(54f)

        labelView = context.tv(context.spannable(labelText, if (unit.isBlank()) "" else "  $unit"), 13.5f, C.text)
        labelView.isSingleLine = true
        addView(labelView, LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        val minus = stepButton("−") { apply(-step) }
        val plus = stepButton("+") { apply(step) }
        minus.setOnLongClickListener {
            apply(-step * 10f)
            true
        }
        plus.setOnLongClickListener {
            apply(step * 10f)
            true
        }

        valueView = NumView(context, 14f, C.accent).apply {
            includeFontPadding = true
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            isClickable = true
            isFocusable = true
            background = rippleOf(roundRect(C.card2, context.dpf(9f)))
            setPadding(context.dp(10f), context.dp(9f), context.dp(10f), context.dp(9f))
            setOnClickListener { askInput() }
        }
        // 宽度只增不减：原来 96dp 够用就保持 96dp（布局不变），参数范围变大、位数变多时
        // 按实测加宽；再放不下由 NumView 缩字号兜底，不会被挤成两行。
        val widest = maxOf(fmt(min, decimals), fmt(max, decimals), fmt(getter(), decimals))
        val vW = maxOf(
            context.dp(96f),
            context.dp(context.textWidthDp(widest, 14f, mono = true, bold = true) + 22f),
        ).coerceAtMost(context.dp(132f))
        val vLp = LayoutParams(vW, ViewGroup.LayoutParams.WRAP_CONTENT)
        vLp.marginStart = context.dp(4f)
        vLp.marginEnd = context.dp(4f)
        addView(valueView, vLp)

        addView(minus, LayoutParams(context.dp(40f), context.dp(40f)))
        val gap = View(context)
        addView(gap, LayoutParams(context.dp(6f), 1))
        addView(plus, LayoutParams(context.dp(40f), context.dp(40f)))

        refresh()
    }

    private fun stepButton(text: String, tap: () -> Unit): TextView =
        context.tv(text, 16f, C.text, bold = true).apply {
            gravity = Gravity.CENTER
            background = rippleOf(roundRect(C.card2, context.dpf(9f)))
            isClickable = true
            isFocusable = true
            setOnClickListener { tap() }
        }

    private fun apply(delta: Float) {
        val v = (getter() + delta).coerceIn(min, max)
        setter(round3(v))
        refresh()
        onAfterChange?.invoke()
    }

    private fun askInput() {
        askNumber(context, labelText, getter(), decimals, min, max) {
            setter(round3(it))
            refresh()
            onAfterChange?.invoke()
        }
    }

    fun refresh() {
        valueView.text = fmt(getter(), decimals)
    }

    private fun round3(v: Float): Float = (v * 1000f).roundToInt() / 1000f
}

// ---------------------------------------------------------------------------
// 可拖动的细滑杆（作为数值行的补充，快速粗调）
// ---------------------------------------------------------------------------

class MiniSlider(
    ctx: Context,
    private val minV: Float,
    private val maxV: Float,
    private val snap: Float = 0f,
    /**
     * 对数刻度（要求 minV > 0）：大范围参数（如 2%..2000% 的整体缩放）也能在
     * 100% 附近留出足够的分辨率，不然线性刻度下轻滑一格就跨几十个百分点。
     */
    private val logScale: Boolean = false,
) : View(ctx) {

    private val useLog = logScale && minV > 0f && maxV > minV

    /** 真实值 → 滑杆位置比例 0..1 */
    private fun ratioOf(v: Float): Float =
        if (useLog) {
            (ln(v.coerceIn(minV, maxV) / minV) / ln(maxV / minV)).coerceIn(0f, 1f)
        } else {
            ((v - minV) / (maxV - minV)).coerceIn(0f, 1f)
        }

    /** 滑杆位置比例 0..1 → 真实值（未吸附） */
    private fun valueOf(r: Float): Float =
        if (useLog) {
            minV * exp(r.coerceIn(0f, 1f) * ln(maxV / minV))
        } else {
            minV + r.coerceIn(0f, 1f) * (maxV - minV)
        }

    var value: Float = minV
        set(v) {
            field = v.coerceIn(minV, maxV)
            invalidate()
        }

    /** false = 只读刻度：显示数值但不响应触摸（用于亮度 S 这类派生读数） */
    var interactive: Boolean = true

    var onChanged: ((Float) -> Unit)? = null

    /** 抬手时回调一次：用来把拖动过程中的临时值落盘 */
    var onReleased: (() -> Unit)? = null

    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = C.stroke }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = C.accent }
    private val thumbPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFFFFFFF.toInt() }
    private val thumbRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = C.accent
        style = Paint.Style.STROKE
        strokeWidth = context.dpf(2f)
    }
    private val rect = RectF()

    init {
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, context.dp(40f))
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val lh = layoutParams?.height ?: 0
        val target = if (lh > 0) lh else context.dp(40f)
        super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(target, MeasureSpec.EXACTLY))
    }

    override fun onDraw(canvas: Canvas) {
        val cy = height / 2f
        val pad = context.dpf(12f)
        val w = width - pad * 2
        // 轨道加粗到 8dp、未填充段用描边色，滑动时"走到哪"一眼能看出来
        val h = context.dpf(8f)
        rect.set(pad, cy - h / 2f, pad + w, cy + h / 2f)
        canvas.drawRoundRect(rect, h / 2f, h / 2f, trackPaint)

        val ratio = ratioOf(value)
        val fx = pad + w * ratio
        val trackLeft = pad
        if (fx > trackLeft) {
            rect.set(trackLeft, cy - h / 2f, fx, cy + h / 2f)
            canvas.drawRoundRect(rect, h / 2f, h / 2f, fillPaint)
        }

        // 拇指：白心 + 蓝色描边环，落在深色/浅色底上都看得清
        canvas.drawCircle(fx, cy, context.dpf(9f), thumbPaint)
        canvas.drawCircle(fx, cy, context.dpf(8f), thumbRingPaint)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!interactive) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                val pad = context.dpf(12f)
                val w = (width - pad * 2).coerceAtLeast(1f)
                val r = ((event.x - pad) / w).coerceIn(0f, 1f)
                var v = valueOf(r)
                if (snap > 0f) v = (v / snap).roundToInt() * snap
                value = v
                onChanged?.invoke(value)
                return true
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                onReleased?.invoke()
                return true
            }
        }
        return super.onTouchEvent(event)
    }
}

// ---------------------------------------------------------------------------
// 紧凑滑杆行：标签 + 滑杆 + 可点输入的数值（原版主页那四条滑杆的样子）
// ---------------------------------------------------------------------------

class FineRow(
    ctx: Context,
    private val labelText: String,
    private val minV: Float,
    private val maxV: Float,
    private val decimals: Int,
    private val suffix: String,
    /** 滑杆拖动时的吸附单位（0 = 不吸附；RGB 用 1，不透明度用 0.1） */
    private val snap: Float = 0f,
    /** 数值右边 −/＋ 每次增减多少，运行期取值（跟随「校准」页的步长设置） */
    private val fineStep: () -> Float = { 1f },
    private val getter: () -> Float,
    private val onChange: (Float) -> Unit,
    /** 对数刻度：大跨度参数（如 1ms~10min 的采样间隔）在两端都保留可用分辨率 */
    private val logScale: Boolean = false,
    /** 标签列宽度（dp）。0 = 按本行标签实测（不小于 58dp）。同一张卡里传同一个值，滑杆才对齐 */
    private val labelWidthDp: Float = 0f,
) : LinearLayout(ctx) {

    /** 抬手落盘 */
    var onReleased: (() -> Unit)? = null

    private val slider: MiniSlider
    private val valueView: TextView

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = context.dp(48f)

        val label = context.tv(labelText, 12.5f, C.sub)
        label.isSingleLine = true
        // 标签列宽度：写死 58dp 会把「总不透明度」（5 个汉字 ≈ 62.5dp）截掉半个字，
        // 所以按实测取宽、下限仍是 58dp（短标签的滑杆起点不变）。
        // 同一张卡里传同一个 [labelWidthDp]，四行滑杆才会上下对齐。
        val labelW = if (labelWidthDp > 0f) context.dp(labelWidthDp)
        else maxOf(context.dp(58f), context.dp(context.textWidthDp(labelText, 12.5f) + 3f))
        addView(label, LayoutParams(labelW, ViewGroup.LayoutParams.WRAP_CONTENT))

        slider = MiniSlider(context, minV, maxV, snap, logScale = logScale)
        addView(
            slider,
            LayoutParams(0, context.dp(40f), 1f).apply {
                marginStart = context.dp(2f)
                marginEnd = context.dp(6f)
            },
        )

        valueView = NumView(context, 12.5f, C.accent).apply {
            includeFontPadding = true
            gravity = Gravity.CENTER
            isClickable = true
            isFocusable = true
            background = rippleOf(roundRect(C.card2, context.dpf(9f)))
            setPadding(context.dp(6f), context.dp(8f), context.dp(6f), context.dp(8f))
            setOnClickListener { askInput() }
        }
        // 数值框按「最长的可能读数」实测定宽：总不透明度 100.00% 比 99.99% 多一位，
        // 框跟着加宽就不会被挤成两行。下限保持原来的 60dp（短读数的布局不变），
        // 上限 84dp —— 采样间隔那种可以手填超长数字的字段，放不下由 NumView 缩字号兜底。
        val widest = maxOf(text(minV), text(maxV), text(getter()))
        val vW = maxOf(
            context.dp(60f),
            context.dp(context.textWidthDp(widest, 12.5f, mono = true, bold = true) + 14f),
        ).coerceAtMost(context.dp(84f))
        addView(valueView, LayoutParams(vW, ViewGroup.LayoutParams.WRAP_CONTENT))

        // 数值右边的微调：一个减、一个加，每次正好一个步长（步长在「校准」页设）
        addView(
            bumpButton("−") { bump(-1) },
            LayoutParams(context.dp(32f), context.dp(36f)).apply { marginStart = context.dp(4f) },
        )
        addView(
            bumpButton("+") { bump(1) },
            LayoutParams(context.dp(32f), context.dp(36f)).apply { marginStart = context.dp(4f) },
        )

        slider.onChanged = { v ->
            onChange(v)
            valueView.text = text(v)
        }
        slider.onReleased = { onReleased?.invoke() }
        refresh()
    }

    private fun bumpButton(text: String, tap: () -> Unit): TextView =
        context.tv(text, 17f, C.text, bold = true).apply {
            gravity = Gravity.CENTER
            background = rippleOf(roundRect(C.card2, context.dpf(8f)))
            isClickable = true
            isFocusable = true
            setPadding(0, 0, 0, 0)
            setOnClickListener { tap() }
        }

    /** 按当前步长推进一格：颜色通道是整数，所以步长小于 1 时按 1 算 */
    private fun bump(dir: Int) {
        val st = fineStep().let { if (decimals == 0) it.coerceAtLeast(1f) else it.coerceAtLeast(0.01f) }
        var v = getter() + dir * st
        if (snap > 0f) v = (v / snap).roundToInt() * snap
        v = v.coerceIn(minV, maxV)
        onChange(v)
        refresh()
        onReleased?.invoke()
    }

    fun refresh() {
        val v = getter()
        slider.value = v
        valueView.text = text(v)
    }

    private fun text(v: Float): String = fmt(v, decimals) + suffix

    private fun askInput() {
        askNumber(context, labelText, getter(), decimals, minV, maxV) {
            var v = it
            if (snap > 0f) v = (v / snap).roundToInt() * snap
            onChange(v.coerceIn(minV, maxV))
            refresh()
            onReleased?.invoke()
        }
    }
}

// ---------------------------------------------------------------------------
// 开关
// ---------------------------------------------------------------------------

class MiniSwitch(ctx: Context) : View(ctx) {

    var checked: Boolean = false
        set(v) {
            if (field != v) {
                field = v
                invalidate()
            }
        }

    var onChanged: ((Boolean) -> Unit)? = null

    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val knobPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFFFFFFF.toInt() }
    private val rect = RectF()

    init {
        isClickable = true
        isFocusable = true
        setOnClickListener {
            checked = !checked
            onChanged?.invoke(checked)
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(context.dp(48f), context.dp(28f))
    }

    override fun onDraw(canvas: Canvas) {
        val h = height.toFloat()
        val r = h / 2f
        rect.set(0f, 0f, width.toFloat(), h)
        trackPaint.color = if (checked) C.accent else C.card2
        canvas.drawRoundRect(rect, r, r, trackPaint)
        val kx = if (checked) width - r else r
        canvas.drawCircle(kx, r, r - context.dpf(3f), knobPaint)
    }
}

// ---------------------------------------------------------------------------
// 分段选择
// ---------------------------------------------------------------------------

class Segmented(
    ctx: Context,
    private val options: List<String>,
    initial: Int = 0,
    private val onSelect: ((Int) -> Unit)? = null,
) : LinearLayout(ctx) {

    var selected: Int = initial
        private set

    private val items = ArrayList<TextView>()

    init {
        orientation = HORIZONTAL
        background = roundRect(C.card2, context.dpf(11f))
        setPadding(context.dp(5f), context.dp(5f), context.dp(5f), context.dp(5f))
        for ((i, label) in options.withIndex()) {
            val t = context.tv(label, 13.5f, C.sub, bold = true).apply {
                gravity = Gravity.CENTER
                isClickable = true
                isFocusable = true
                minimumHeight = context.dp(42f)
                setPadding(0, context.dp(11f), 0, context.dp(11f))
                setOnClickListener { select(i) }
            }
            val lp = LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            addView(t, lp)
            items.add(t)
        }
        paintSelection()
    }

    fun select(index: Int) {
        if (index !in options.indices) return
        val changed = selected != index
        selected = index
        paintSelection()
        if (changed) onSelect?.invoke(index)
    }

    /** 外部状态变化（套用模板 / 恢复默认）后只同步高亮，不回调 onSelect，避免反向再写一次配置 */
    fun sync(index: Int) {
        if (index !in options.indices || selected == index) return
        selected = index
        paintSelection()
    }

    private fun paintSelection() {
        for ((i, t) in items.withIndex()) {
            if (i == selected) {
                t.background = roundRect(C.accent, context.dpf(8f))
                t.setTextColor(0xFFFFFFFF.toInt())
            } else {
                t.background = null
                t.setTextColor(C.sub)
            }
        }
    }
}

// ---------------------------------------------------------------------------
// 精确数值输入对话框
// ---------------------------------------------------------------------------

fun askNumber(
    ctx: Context,
    title: String,
    initial: Float,
    decimals: Int,
    min: Float,
    max: Float,
    onOk: (Float) -> Unit,
) {
    val input = EditText(ctx).apply {
        inputType = InputType.TYPE_CLASS_NUMBER or
            InputType.TYPE_NUMBER_FLAG_DECIMAL or
            InputType.TYPE_NUMBER_FLAG_SIGNED
        setText(fmt(initial, decimals))
        setSelection(text.length)
        setTextColor(C.text)
        setHintTextColor(C.dim)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
        typeface = Typeface.MONOSPACE
        background = roundRect(C.card2, ctx.dpf(10f), C.stroke, ctx.dpf(1f))
        setPadding(ctx.dp(14f), ctx.dp(11f), ctx.dp(14f), ctx.dp(11f))
        selectAll()
    }
    val rangeTxt = if (max >= 1e9f) "≥ ${trimZero(min)}（可输入任意正整数）"
        else "范围 ${trimZero(min)} ~ ${trimZero(max)} · 支持小数（如 0.5）"
    val subtitle = ctx.tv(rangeTxt, 11f, C.sub)
    val holder = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        addView(
            input,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ),
        )
        addView(
            subtitle,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = ctx.dp(6f) },
        )
    }

    ctx.cardDialog {
        title(title)
        content {
            addView(
                holder,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ),
            )
        }
        button("应用", primary = true) {
            val v = input.text.toString().trim().replace('，', '.').toFloatOrNull()
            if (v != null && !v.isNaN()) {
                onOk(v.coerceIn(min, max))
                true
            } else {
                // 输入非法时不关闭对话框（以前点「应用」直接消失，看着像没生效）
                input.error = "请输入数字，例如 0.5"
                input.requestFocus()
                false
            }
        }
        cancel("取消")
    }
}

private fun trimZero(v: Float): String {
    val i = v.toInt()
    return if (abs(v - i) < 0.0001f) i.toString() else fmt(v, 1)
}

// ---------------------------------------------------------------------------
// 小工具
// ---------------------------------------------------------------------------

fun Context.toggleRow(
    label: String,
    hint: String? = null,
    initial: Boolean,
    onChange: (Boolean) -> Unit,
): LinearLayout {
    val row = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = dp(58f)
    }
    val texts = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
    }
    texts.addView(tv(label, 13.5f, C.text))
    if (hint != null) {
        val hintView = tv(hint, 11f, C.dim)
        hintView.setPadding(0, dp(3f), 0, 0)
        texts.addView(hintView)
    }
    row.addView(texts, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
    val sw = MiniSwitch(this).apply { checked = initial }
    sw.onChanged = onChange
    row.addView(sw, LinearLayout.LayoutParams(dp(48f), dp(28f)))
    return row
}

fun Context.statusDot(color: Int, sizeDp: Float = 7f): View = View(this).apply {
    background = roundRect(color, dpf(sizeDp))
    layoutParams = LinearLayout.LayoutParams(dp(sizeDp * 2f), dp(sizeDp * 2f))
}

/** 一行小字说明 */
fun Context.note(text: String, color: Int = C.dim): TextView = tv(text, 11.5f, color).apply {
    setLineSpacing(dpf(2.5f), 1f)
}
