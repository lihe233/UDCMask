package com.udcmask.app.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View

/**
 * 菱形四向控件：上 / 右 / 下 / 左 按真实方位摆成菱形。
 *
 * 原来所有"上下左右"都是两行横排（← → 一行、↑ ↓ 一行），手指要记位置；
 * 这里改成上在上、下在下、左在左、右在右，闭着眼也按得对。
 *
 * 自绘而不是摆四个子 View：格子位置是算出来的，自绘省掉嵌套布局，
 * 命中测试也只有四个矩形，按下/松开的状态切换更跟手。
 *
 * 方向编号全工程统一：**0=上 1=右 2=下 3=左**。
 */
class DiamondPad @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    /** 点中某个方向时回调，参数为 0上 / 1右 / 2下 / 3左 */
    var onDirection: ((Int) -> Unit)? = null

    /** 点中心圆时回调（取景页用它循环切换步长）。null = 中心不可点。 */
    var onCenterTap: (() -> Unit)? = null

    /** 当前选中的方向（-1 = 都不选）。取景页用它标出正在微调的那条线。 */
    var selected: Int = -1
        set(v) {
            if (field != v) {
                field = v
                invalidate()
            }
        }

    /** 中心圆里的字，例如步长「0.5」；支持用 \n 分两行。空串则不画中心圆。 */
    var centerText: String = ""
        set(v) {
            if (field != v) {
                field = v
                invalidate()
            }
        }

    /** 每个方向按钮里的说明字（箭头下面那行）。默认就是「上 / 右 / 下 / 左」。 */
    var labeler: ((Int) -> String)? = null

    /** 深色底（相机取景页）用一套反色，浅色卡片里用默认那套。 */
    var dark: Boolean = false
        set(v) {
            if (field != v) {
                field = v
                invalidate()
            }
        }

    var cellDp: Float = 50f
        set(v) {
            if (field != v) {
                field = v
                requestLayout()
                invalidate()
            }
        }

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val mainText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
    }
    private val subText = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER }
    private val centerFill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val centerTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
    }

    private val cells = Array(4) { RectF() }
    private val centerCircle = RectF()
    private var pressed = -1

    private val arrows = arrayOf("↑", "→", "↓", "←")
    private val defaultLabels = arrayOf("上", "右", "下", "左")

    private fun dpx(v: Float): Float = v * resources.displayMetrics.density

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val cell = dpx(cellDp)
        val gap = dpx(4f)
        val total = (cell * 3f + gap * 2f).toInt()
        setMeasuredDimension(
            resolveSize(total, widthMeasureSpec),
            resolveSize(total, heightMeasureSpec),
        )
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        layoutCells(w, h)
    }

    private fun layoutCells(w: Int, h: Int) {
        val cell = dpx(cellDp)
        val gap = dpx(4f)
        val total = cell * 3f + gap * 2f
        // 视图比菱形大时居中摆放（放在 MATCH_PARENT 的卡片里也不会贴左）
        val ox = (w - total) / 2f + gap
        val oy = (h - total) / 2f + gap
        // 0上：第 2 列第 1 行；1右：第 3 列第 2 行；2下：第 2 列第 3 行；3左：第 1 列第 2 行
        cells[0].set(ox + cell, oy, ox + cell * 2f, oy + cell)
        cells[1].set(ox + cell * 2f, oy + cell, ox + cell * 3f, oy + cell * 2f)
        cells[2].set(ox + cell, oy + cell * 2f, ox + cell * 2f, oy + cell * 3f)
        cells[3].set(ox, oy + cell, ox + cell, oy + cell * 2f)
        centerCircle.set(ox + cell, oy + cell, ox + cell * 2f, oy + cell * 2f)
        // 中心圆比格子小一圈，四个格子之间留出缝隙
        val inset = cell * 0.12f
        centerCircle.inset(inset, inset)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (cells[0].isEmpty) layoutCells(width, height)
        val r = dpx(13f)

        for (i in 0..3) {
            val on = i == selected
            val down = i == pressed
            fill.color = when {
                down || on -> if (dark) 0xFF2F6FED.toInt() else C.accent
                dark -> 0xFF23262D.toInt()
                else -> 0xFFF1F3F7.toInt()
            }
            canvas.drawRoundRect(cells[i], r, r, fill)
            if (on && !down) {
                stroke.color = if (dark) 0xFF7FA8FF.toInt() else 0xFF9DBBFF.toInt()
                stroke.strokeWidth = dpx(1.2f)
                canvas.drawRoundRect(cells[i], r, r, stroke)
            }

            val cellRect = cells[i]
            val arrowColor = if (down || on) 0xFFFFFFFF.toInt() else if (dark) 0xFFE8ECF3.toInt() else C.text

            mainText.color = arrowColor
            mainText.textSize = dpx(16f)
            val label = labeler?.invoke(i) ?: defaultLabels[i]
            val hasSub = label.isNotEmpty()
            val arrowBaseline = if (hasSub) {
                cellRect.centerY() - dpx(3f)
            } else {
                cellRect.centerY() - (mainText.ascent() + mainText.descent()) / 2f
            }
            canvas.drawText(arrows[i], cellRect.centerX(), arrowBaseline, mainText)

            if (hasSub) {
                subText.color = if (down || on) 0xE6FFFFFF.toInt() else if (dark) 0xFFAEB8C7.toInt() else C.sub
                subText.textSize = dpx(9.5f)
                canvas.drawText(label, cellRect.centerX(), cellRect.bottom - dpx(9f), subText)
            }
        }

        if (centerText.isNotEmpty()) {
            centerFill.color = when {
                pressed == CENTER -> if (dark) 0xFF2F6FED.toInt() else C.accent
                dark -> 0xFF171A20.toInt()
                else -> 0xFFE7EFFF.toInt()
            }
            canvas.drawOval(centerCircle, centerFill)
            centerTextPaint.color = if (dark || pressed == CENTER) 0xFF9DBBFF.toInt() else C.accent
            if (pressed == CENTER) centerTextPaint.color = 0xFFFFFFFF.toInt()
            val lines = centerText.split("\n")
            if (lines.size == 1) {
                centerTextPaint.textSize = dpx(12.5f)
                val cy = centerCircle.centerY() - (centerTextPaint.ascent() + centerTextPaint.descent()) / 2f
                canvas.drawText(lines[0], centerCircle.centerX(), cy, centerTextPaint)
            } else {
                centerTextPaint.textSize = dpx(9f)
                val lh = dpx(11f)
                var y = centerCircle.centerY() - lh * (lines.size - 1) / 2f -
                    (centerTextPaint.ascent() + centerTextPaint.descent()) / 2f
                for (line in lines) {
                    canvas.drawText(line, centerCircle.centerX(), y, centerTextPaint)
                    y += lh
                }
            }
        }
    }

    private fun hit(x: Float, y: Float): Int {
        for (i in 0..3) {
            if (cells[i].contains(x, y)) return i
        }
        return -1
    }

    private companion object {
        /** 按下的是中心圆（不是四个方向格）；-1 = 没按到任何东西 */
        const val CENTER = -2
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                pressed = hit(event.x, event.y)
                // 中心圆也要能点。以前 ACTION_DOWN 只在命中四个方向格时返回 true，
                // 点中心会被父容器接管、ACTION_UP 根本不回来，onCenterTap 永远不触发。
                if (pressed < 0 && centerText.isNotEmpty() &&
                    centerCircle.contains(event.x, event.y)
                ) {
                    pressed = CENTER
                }
                if (pressed != -1) {
                    performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                    invalidate()
                }
                return pressed != -1
            }

            MotionEvent.ACTION_MOVE -> {
                if (pressed == CENTER) {
                    if (!centerCircle.contains(event.x, event.y)) {
                        pressed = -1
                        invalidate()
                    }
                } else if (pressed >= 0 && hit(event.x, event.y) != pressed) {
                    pressed = -1
                    invalidate()
                }
                return true
            }

            MotionEvent.ACTION_UP -> {
                val id = pressed
                pressed = -1
                when {
                    id == CENTER && centerText.isNotEmpty() &&
                        centerCircle.contains(event.x, event.y) -> onCenterTap?.invoke()

                    id >= 0 && hit(event.x, event.y) == id -> onDirection?.invoke(id)
                }
                invalidate()
                return true
            }

            MotionEvent.ACTION_CANCEL -> {
                pressed = -1
                invalidate()
                return true
            }
        }
        return super.onTouchEvent(event)
    }
}
