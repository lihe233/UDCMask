package com.udcmask.app.ui

import android.content.Context
import android.graphics.Typeface
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.TextView
import com.udcmask.app.ConfigStore
import com.udcmask.app.MaskState

/**
 * 「四边独立」的菱形操作块：左边 / 上边 / 右边 / 下边。
 *
 * 为什么不用四行横排按钮：形状调整是**方向**操作，人的手和眼对上下左右有固定直觉，
 * 摆成菱形（上在上、下在下、左在左、右在右）比点「左 −0.5 / 左 +0.5」两排字快得多，
 * 也和相机取景页、全屏校准页共用同一套肌肉记忆。
 *
 * 操作：菱形选一条边（高亮）→ 右边一对 −/+ 按步长推这条边；长按 ×10。
 * 中心圆始终显示「当前边 + 当前偏移」，不用回头找读数。
 *
 * 编号约定：DiamondPad 方向 0上/1右/2下/3左；MaskConfig 边 0左/1上/2右/3下。
 */
class EdgePanel(ctx: Context) : LinearLayout(ctx) {

    /** 选中的边或数值变化时回调，页面拿它刷新「实际尺寸」那一行 */
    var onChanged: (() -> Unit)? = null

    private val pad: DiamondPad
    private val nameView: TextView
    private val valueView: TextView
    private val minusView: TextView
    private val plusView: TextView

    /** 当前选中的边：0=左 1=上 2=右 3=下 */
    private var side = 0

    private val dirToSide = intArrayOf(1, 2, 3, 0)
    private val sideToDir = intArrayOf(3, 0, 1, 2)
    private val sideName = arrayOf("左边", "上边", "右边", "下边")

    private val step: Float get() = ConfigStore.nudgeStep

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL

        pad = DiamondPad(context).apply {
            cellDp = 54f
            labeler = { dir -> sideName[dirToSide[dir]] }
            onDirection = { dir ->
                side = dirToSide[dir]
                refresh()
                onChanged?.invoke()
            }
        }
        addView(pad, LayoutParams(context.dp(170f), context.dp(170f)))

        val col = LinearLayout(context).apply {
            orientation = VERTICAL
            setPadding(context.dp(12f), 0, 0, 0)
        }
        nameView = context.tv("", 11.5f, C.sub)
        col.addView(nameView, LayoutParams(-1, -2))

        valueView = context.tv("", 21f, C.accent, bold = true).apply {
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            gravity = Gravity.START
        }
        col.addView(valueView, LayoutParams(-1, -2))

        val hint = context.tv("长按 ×10 步", 9.5f, C.dim)
        col.addView(hint, LayoutParams(-1, -2))

        val row = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, context.dp(8f), 0, 0)
        }
        minusView = stepButton("−", -1f)
        plusView = stepButton("+", 1f)
        row.addView(minusView, LayoutParams(0, context.dp(38f), 1f))
        val gap = android.view.View(context)
        row.addView(gap, LayoutParams(context.dp(6f), 1))
        row.addView(plusView, LayoutParams(0, context.dp(38f), 1f))
        col.addView(row, LayoutParams(-1, -2))

        addView(col, LayoutParams(0, -2, 1f))

        refresh()
    }

    private fun stepButton(text: String, sign: Float): TextView =
        context.tv(text, 17f, C.text, bold = true).apply {
            gravity = Gravity.CENTER
            background = rippleOf(roundRect(C.card2, context.dpf(10f)))
            isClickable = true
            isFocusable = true
            setOnClickListener { shift(sign * step) }
            setOnLongClickListener {
                shift(sign * step * 10f)
                true
            }
        }

    /** 推选中的那条边：正值向外扩、负值向内收 */
    private fun shift(delta: Float) {
        MaskState.shiftEdge(side, delta)
        refresh()
        onChanged?.invoke()
    }

    private fun value(): Float = when (side) {
        0 -> MaskState.config.edgeLeft
        1 -> MaskState.config.edgeTop
        2 -> MaskState.config.edgeRight
        else -> MaskState.config.edgeBottom
    }

    fun refresh() {
        val v = value()
        val st = step
        pad.selected = sideToDir[side]
        pad.centerText = sideName[side] + "\n" + String.format("%+.1f", v)
        nameView.text = "正在调 · ${sideName[side]}"
        valueView.text = String.format("%+.1f px", v)
        valueView.setTextColor(if (kotlin.math.abs(v) < 0.05f) C.sub else C.accent)
        val stepText = fmt(st, if (st < 1f) 2 else 0)
        minusView.text = "− $stepText"
        plusView.text = "+ $stepText"
    }
}
