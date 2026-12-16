package com.udcmask.app.service

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.view.MotionEvent
import com.udcmask.app.MaskState
import com.udcmask.core.MaskConfig
import com.udcmask.core.MaskRenderer
import com.udcmask.core.TestBackdrop
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * 全屏悬浮层视图。
 *
 * 平时是"不可触摸"的纯显示层（FLAG_NOT_TOUCHABLE），只有进入校准模式才会接手势，
 * 这样不会影响正常使用手机。
 *
 * 校准模式下：
 *  - 单指拖动 = 移动遮罩（1:1 物理像素，跟手）
 *  - 双指捏合 = 缩放遮罩
 *  - 底部控制条 = 半像素微调 / 网格 / 校准底色 / 退出
 */
class CalibrationOverlayView(context: Context) : MaskRenderer(context) {

    var calibration: Boolean = false
        set(value) {
            if (field != value) {
                field = value
                // 校准界面整屏都是自己画的，铺满不挡任何东西；
                // 平时只画遮罩本体——App 自己的页面已经在顶部大条幅里显示了同一份底色。
                fullScreenBackdrop = value
                backdropEnabled = value
                invalidate()
            }
        }

    var onExitCalibration: (() -> Unit)? = null
    var onConfigPersist: (() -> Unit)? = null

    private val chipPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val chipText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
    }
    private val barRects = ArrayList<RectF>()
    private val barIds = ArrayList<Int>()
    private val barLabels = ArrayList<String>()
    private var activeChip = -1
    private var lastX = 0f
    private var lastY = 0f
    private var pinchStart = 0f
    private var pinchW = 0f
    private var pinchH = 0f
    private var dragging = false
    private var barTop = 0f
    private var barPad = 0f

    /** layoutBar 的缓存键：尺寸 + 步长，任一变化都要重排（见 layoutBar 注释） */
    private var barW = -1f
    private var barH = -1f
    private var barStep = Float.NaN

    /**
     * 校准页里「网格」按钮的开关状态。
     *
     * 以前 onDraw 里写的是 `forceGuides = calibration || config.showGuides`：
     * 校准模式下辅助线恒开，于是底部那个「网格」按钮点下去只改了 config.showGuides，
     * 画面纹丝不动 —— 用户看到的就是"这按钮坏了"。现在给它一个独立开关：
     * 进校准默认开（和以前一样能直接对齐），点一下才关。
     */
    private var calibGrid = true

    init {
        // 未进入全屏校准时只画遮罩本体，不铺对照底色
        fullScreenBackdrop = false
        backdropEnabled = false
    }

    override fun onDraw(canvas: Canvas) {
        // 校准页由「网格」按钮单独控（默认开）；平时跟着落盘的 showGuides
        forceGuides = if (calibration) calibGrid else config.showGuides
        super.onDraw(canvas)
        // 总开关关闭时不再画底部控制条/校准 UI，避免“没启动遮罩”还铺满并留着交互条
        if (calibration && config.enabled) drawCalibrationUi(canvas)
    }

    // ------------------------------------------------------------------
    // 底部控制条
    // ------------------------------------------------------------------

    private fun dpx(v: Float): Float = v * resources.displayMetrics.density

    private fun drawCalibrationUi(canvas: Canvas) {
        val sw = width.toFloat()
        val sh = height.toFloat()
        if (sw <= 0f || sh <= 0f) return
        layoutBar(sw, sh)

        val panelTop = barTop - dpx(10f)
        chipPaint.color = 0xF2FFFFFF.toInt()
        canvas.drawRect(0f, panelTop, sw, sh, chipPaint)
        chipPaint.color = 0x14000000
        canvas.drawRect(0f, panelTop, sw, panelTop + dpx(1f), chipPaint)

        chipText.textSize = dpx(11.5f)
        // 底色 / 网格 是可切换状态，标签要反映"现在是什么"
        val bgIndex = barIds.indexOf(ChipId.BG)
        if (bgIndex >= 0) {
            barLabels[bgIndex] = "底色 " + TestBackdrop.nameOf(MaskState.config.testBackdrop)
        }
        for (i in barRects.indices) {
            val r = barRects[i]
            val pressed = i == activeChip
            val on = isOn(barIds[i])
            chipPaint.color = when {
                pressed -> 0xFF2F6FED.toInt()
                on -> 0xFFE7EFFF.toInt()
                else -> 0xFFF0F2F6.toInt()
            }
            canvas.drawRoundRect(r, dpx(9f), dpx(9f), chipPaint)
            chipText.color = when {
                pressed -> 0xFFFFFFFF.toInt()
                on -> 0xFF2F6FED.toInt()
                else -> 0xFF2A2F38.toInt()
            }
            val cy = r.centerY() - (chipText.descent() + chipText.ascent()) / 2f
            canvas.drawText(barLabels[i], r.centerX(), cy, chipText)
        }

        chipText.color = 0x99283040.toInt()
        chipText.textSize = dpx(10f)
        canvas.drawText(
            "拖动移动 · 双指缩放 · 「底色」切换对照板 · 颜色就显示在遮罩位置",
            sw / 2f,
            panelTop - dpx(8f),
            chipText,
        )
    }

    private fun layoutBar(sw: Float, sh: Float) {
        val stepValue = com.udcmask.app.ConfigStore.nudgeStep
        // 缓存条件必须带上「尺寸 + 步长」：
        //  · 只判数量的话，转屏后（尺寸变了）按钮还停在旧坐标上，点击会错位；
        //  · 步长写进了方向键的标签（"↑ 0.5"），改了步长不重排就永远显示旧值，
        //    而 perform() 用的是新步长 —— 标签和实际行为对不上。
        if (barRects.size == 8 && barW == sw && barH == sh && barStep == stepValue) return
        barW = sw
        barH = sh
        barStep = stepValue
        barRects.clear()
        barIds.clear()
        barLabels.clear()
        val gap = dpx(6f)
        val margin = dpx(10f)
        val chipH = dpx(38f)
        val cell = dpx(44f)
        val cellGap = dpx(4f)
        val diamond = cell * 3f + cellGap * 2f
        barPad = dpx(10f)
        // 抬离底部，避开手势导航条 / 虚拟导航栏（否则第二排按钮会被挡住一部分）
        val navH = try {
            val id = resources.getIdentifier("navigation_bar_height", "dimen", "android")
            if (id > 0) resources.getDimensionPixelSize(id).toFloat() else dpx(24f)
        } catch (t: Throwable) {
            dpx(24f)
        }
        val lift = max(dpx(10f), navH / 2f)
        barTop = max(0f, sh - barPad - lift - chipH - gap - diamond)

        // 第一排：完成 / 网格 / 底色 / 归位（这四个不是方向键，横排没问题）
        val row1 = listOf(
            ChipId.EXIT to "完成",
            ChipId.GRID to "网格",
            ChipId.BG to "底色",
            ChipId.RESET to "归位",
        )
        val cw = (sw - margin * 2 - gap * (row1.size - 1)) / row1.size
        for ((i, item) in row1.withIndex()) {
            val left = margin + i * (cw + gap)
            barRects.add(RectF(left, barTop, left + cw, barTop + chipH))
            barIds.add(item.first)
            barLabels.add(item.second)
        }

        // 第二排：菱形四向。上在上、下在下、左在左、右在右，不再横着排一排
        val st = com.udcmask.app.ui.fmt(stepValue, if (stepValue < 1f) 2 else 0)
        val cx = sw / 2f
        val top = barTop + chipH + gap
        val midTop = top + cell + cellGap
        fun addDiamond(id: Int, label: String, l: Float, t: Float) {
            barRects.add(RectF(l, t, l + cell, t + cell))
            barIds.add(id)
            barLabels.add(label)
        }
        addDiamond(ChipId.UP, "↑ $st", cx - cell / 2f, top)
        addDiamond(ChipId.DOWN, "↓ $st", cx - cell / 2f, top + (cell + cellGap) * 2f)
        addDiamond(ChipId.LEFT, "← $st", cx - cell / 2f - cellGap - cell, midTop)
        addDiamond(ChipId.RIGHT, "→ $st", cx + cell / 2f + cellGap, midTop)
    }

    // ------------------------------------------------------------------
    // 手势
    // ------------------------------------------------------------------

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!calibration || !MaskState.config.enabled) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                lastX = event.x
                lastY = event.y
                dragging = false
                activeChip = hitChip(event.x, event.y)
                if (activeChip >= 0) invalidate()
                return true
            }

            MotionEvent.ACTION_POINTER_DOWN -> {
                if (event.pointerCount >= 2) {
                    pinchStart = span(event)
                    val cfg = MaskState.config
                    pinchW = cfg.width
                    pinchH = cfg.height
                    activeChip = -1
                }
                return true
            }

            MotionEvent.ACTION_POINTER_UP -> {
                // 双指缩放结束、抬起其中一根手指后，剩下的那根会继续发 ACTION_MOVE。
                // 必须把基准点重置到剩下手指的当前位置，否则下一次 MOVE 会拿它和
                // 双指按下前的旧坐标求差，遮罩瞬间跳一大截。
                if (event.pointerCount >= 2) {
                    val up = event.actionIndex
                    val remain = if (up == 0) 1 else 0
                    lastX = event.getX(remain)
                    lastY = event.getY(remain)
                    pinchStart = 0f
                }
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                if (event.pointerCount >= 2) {
                    if (pinchStart > 1f) {
                        val f = span(event) / pinchStart
                        MaskState.edit(persist = false) {
                            it.width = max(0.5f, pinchW * f)
                            it.height = max(0.5f, pinchH * f)
                        }
                        dragging = true
                    }
                    return true
                }
                val dx = event.x - lastX
                val dy = event.y - lastY
                lastX = event.x
                lastY = event.y
                if (abs(dx) > 0.001f || abs(dy) > 0.001f) {
                    if (activeChip >= 0) {
                        val now = hitChip(event.x, event.y)
                        if (now != activeChip) {
                            activeChip = now
                            invalidate()
                        }
                    } else {
                        if (!dragging) {
                            // 取消半像素吸附：拖动保留 float 精度
                            dragging = true
                        }
                        MaskState.nudge(dx, dy, persist = false)
                    }
                }
                return true
            }

            MotionEvent.ACTION_UP -> {
                if (activeChip >= 0) {
                    val id = barIds.getOrElse(activeChip) { -1 }
                    if (id >= 0 && hitChip(event.x, event.y) == activeChip) perform(id)
                    activeChip = -1
                    invalidate()
                } else if (dragging) {
                    MaskState.persist()
                    onConfigPersist?.invoke()
                }
                dragging = false
                pinchStart = 0f
                return true
            }

            MotionEvent.ACTION_CANCEL -> {
                activeChip = -1
                dragging = false
                pinchStart = 0f
                invalidate()
                return true
            }
        }
        return true
    }

    private fun span(e: MotionEvent): Float {
        if (e.pointerCount < 2) return 1f
        return hypot(e.getX(0) - e.getX(1), e.getY(0) - e.getY(1)).coerceAtLeast(1f)
    }

    private fun hitChip(x: Float, y: Float): Int {
        for (i in barRects.indices) {
            if (barRects[i].contains(x, y)) return i
        }
        return -1
    }

    private fun perform(id: Int) {
        val step = com.udcmask.app.ConfigStore.nudgeStep
        when (id) {
            ChipId.EXIT -> {
                MaskState.setCalibration(false)
                calibration = false
                onExitCalibration?.invoke()
            }

            ChipId.GRID -> {
                // 校准页里切的是自己的网格开关（改 config.showGuides 在那时看不出来）；
                // 不在校准时才去改真正落盘的那个开关
                if (calibration) {
                    calibGrid = !calibGrid
                } else {
                    MaskState.edit { it.showGuides = !it.showGuides }
                }
                invalidate()
            }

            ChipId.BG -> {
                // 和原版一样：白 → 浅灰 → 中灰 …… → 三原色轮换，整屏铺成已知颜色的对照板
                MaskState.pickBackdrop(TestBackdrop.next(MaskState.config.testBackdrop))
            }

            ChipId.RESET -> {
                MaskState.edit {
                    it.edgeLeft = 0f
                    it.edgeRight = 0f
                    it.edgeTop = 0f
                    it.edgeBottom = 0f
                    it.scale = 1f
                    it.rotation = 0f
                }
                MaskState.persist()
            }

            ChipId.LEFT -> MaskState.nudge(-step, 0f)
            ChipId.RIGHT -> MaskState.nudge(step, 0f)
            ChipId.UP -> MaskState.nudge(0f, -step)
            ChipId.DOWN -> MaskState.nudge(0f, step)
        }
        onConfigPersist?.invoke()
    }

    /** 哪些按钮当前处于"打开"状态，用不同配色标出来 */
    private fun isOn(id: Int): Boolean = when (id) {
        ChipId.GRID -> if (calibration) calibGrid else MaskState.config.showGuides
        ChipId.BG -> MaskState.config.testBackdrop != 0
        else -> false
    }

    private object ChipId {
        const val EXIT = 1
        const val GRID = 2
        const val BG = 3
        const val RESET = 4
        const val LEFT = 5
        const val RIGHT = 6
        const val UP = 7
        const val DOWN = 8
    }

    /** 尺寸变化后底部条要重算 */
    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        barRects.clear()
        barIds.clear()
        barLabels.clear()
        barW = -1f
        barH = -1f
        barTop = 0f
    }
}
