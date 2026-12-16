package com.udcmask.app.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout

/**
 * 校色曲线图 —— 横轴统一是**屏幕亮度**（0..100%）。
 *
 *  · 深蓝粗线＝亮度衰减曲线：这一刻真正生效的 α。
 *  · 红/绿/蓝三条细线＝三个通道各自需要的浓度（深度模式用它们折算颜色）。
 *  · 紫色虚线＝颜色补偿需求（同一批彩色档记录的等效强度），和主曲线同轴。
 *  · 灰色虚线＝**摄像头实测**光强：系统亮度 → 屏下模组读到的真实发光（相对本机峰值）。
 *    没测过就不画。以前这条是拿底色 hex 反算的，名字叫实测其实一天没测过，已废。
 *  · 浅色竖带＝同一亮度下不同灰阶记录出来的区间（记录带），曲线只在带内波动。
 *  · 竖虚线＝当前屏幕亮度，交叉点就是这一刻的读数。
 *  · 右上角＝实测光强百分比（仅实测时显示）+ 当前补偿色（色块与 hex）。
 *
 * 画法参考剪辑软件的颜色曲线：一条主曲线 + 一条颜色需求线，同一个坐标系里比较。
 */
class DualCurveChartView(ctx: Context) : View(ctx) {

    /** 主曲线 (屏幕亮度, α) */
    var brightLine: List<Pair<Float, Float>> = emptyList()
        set(value) { field = value; invalidate() }

    /**
     * 颜色补偿曲线 (屏幕亮度, 归一化色深)。
     *
     * 这个量 DualCurve 一直算好了放在 Model 里，但从来没画过 —— 界面上就只剩
     * 主曲线和三条通道线，"颜色那条曲线没了"其实是它压根没被消费。
     */
    var colorLine: List<Pair<Float, Float>> = emptyList()
        set(value) { field = value; invalidate() }

    /**
     * (系统屏幕亮度, 摄像头实测光强 / 本机峰值)。
     *
     * **只来自实测**（测量页「测一次屏幕光」，锁 AE 读中位数）。
     * 没测过就是空表，一条虚线都不画 —— 宁可空着，也不拿"底色的理论亮度"顶包。
     * 纵轴和 α 同为 0..1，可以直接叠着读（它表示"这一档能发出满亮度的百分之多少"）。
     */
    var lumLine: List<Pair<Float, Float>> = emptyList()
        set(value) { field = value; invalidate() }

    /** 当前亮度下该用的补偿色；0 = 不显示（非深度模式颜色恒定，没必要画） */
    var compColorNow: Int = 0
        set(value) { field = value; invalidate() }

    /** 记录带 (亮度, 低, 高) */
    var band: List<Triple<Float, Float, Float>> = emptyList()
        set(value) { field = value; invalidate() }

    var currentX: Float = 0.5f
        set(value) { field = value.coerceIn(0f, 1f); invalidate() }

    /**
     * 横轴是不是 **Y（这块实际发光）**。
     *
     * 换成 Y 之后横轴刻度不能写"亮度"了：同一个 40% 刻度在白底上等于 40% 亮度，
     * 在灰底上等于更低的亮度。白底时两者重合，所以这个标记只影响文案，不改变画法。
     */
    var axisIsY: Boolean = true
        set(value) { field = value; invalidate() }

    /** 横轴当前点的读数（由 Pages 算好传进来，含等效灰阶） */
    var axisXLabel: String = ""
        set(value) { field = value; invalidate() }

    /** 亮度读不到时整张图变灰，提示这一维已降级 */
    var brightnessAvailable: Boolean = true
        set(value) { field = value; invalidate() }

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val bandPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val markPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        pathEffect = DashPathEffect(floatArrayOf(5f, 5f), 0f)
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create(Typeface.MONOSPACE, Typeface.NORMAL)
    }
    private val plot = RectF()
    private val path = Path()

    private val masterColor = 0xFF2A4C8C.toInt()
    /** 颜色补偿曲线用紫色：和主曲线深蓝、三通道红绿蓝都不撞 */
    private val colorLineColor = 0xFF8A5CD1.toInt()

    init {
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            context.dp(196f),
        )
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        super.onMeasure(
            widthMeasureSpec,
            MeasureSpec.makeMeasureSpec(context.dp(196f), MeasureSpec.EXACTLY),
        )
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        bgPaint.color = C.bg
        canvas.drawRoundRect(0f, 0f, w, h, context.dpf(12f), context.dpf(12f), bgPaint)

        val padL = context.dpf(32f)
        val padR = context.dpf(10f)
        val padT = context.dpf(34f)
        val padB = context.dpf(20f)
        plot.set(padL, padT, w - padR, h - padB)
        if (plot.width() <= 1f || plot.height() <= 1f) return

        val dim = !brightnessAvailable

        // ---- 网格 + 纵轴刻度 ----
        gridPaint.style = Paint.Style.STROKE
        gridPaint.strokeWidth = 1f
        for (i in 0..4) {
            val y = plot.bottom - plot.height() * (i / 4f)
            gridPaint.color = if (i == 0 || i == 4) 0x26000000 else 0x12000000
            canvas.drawLine(plot.left, y, plot.right, y, gridPaint)
            textPaint.textSize = context.dpf(8.5f)
            textPaint.color = C.dim
            textPaint.textAlign = Paint.Align.RIGHT
            canvas.drawText("${i * 25}%", plot.left - context.dpf(5f), y + context.dpf(3f), textPaint)
        }
        for (i in 0..4) {
            val x = plot.left + plot.width() * (i / 4f)
            gridPaint.color = 0x0F000000
            canvas.drawLine(x, plot.top, x, plot.bottom, gridPaint)
        }

        if (brightLine.isEmpty() && colorLine.isEmpty() && lumLine.isEmpty()) {
            textPaint.textAlign = Paint.Align.CENTER
            textPaint.textSize = context.dpf(11f)
            textPaint.color = C.dim
            canvas.drawText("还没有灰阶记录", plot.centerX(), plot.centerY() - context.dpf(4f), textPaint)
            textPaint.textSize = context.dpf(9.5f)
            canvas.drawText(
                "铺黑→白各记一次 → 这里才有一条跟随亮度的 α 曲线",
                plot.centerX(), plot.centerY() + context.dpf(12f), textPaint,
            )
            drawMarker(canvas)
            return
        }

        // ---- 记录带：只在带内波动 ----
        if (band.isNotEmpty() && !dim) {
            bandPaint.style = Paint.Style.FILL
            bandPaint.color = 0x1A2A4C8C
            for (b in band) {
                if (b.third - b.second < 0.004f) continue
                val bx = plot.left + plot.width() * b.first.coerceIn(0f, 1f)
                val yHi = plot.bottom - plot.height() * b.third.coerceIn(0f, 1f)
                val yLo = plot.bottom - plot.height() * b.second.coerceIn(0f, 1f)
                val halfW = context.dpf(3.2f)
                canvas.drawRoundRect(
                    RectF(bx - halfW, yHi, bx + halfW, yLo),
                    halfW, halfW, bandPaint,
                )
            }
        }

        // ---- 实测光强（画在最底层，浅灰虚线，不抢主曲线）----
        if (lumLine.size >= 2) {
            drawLine(
                canvas, lumLine,
                if (dim) 0xFF7E8896.toInt() else 0xFF8C99AB.toInt(),
                context.dpf(1.4f), dots = false, dashed = true,
            )
        }

        // ---- 主曲线（亮度衰减：屏幕亮度 → α）----
        drawLine(
            canvas, brightLine,
            if (dim) 0xFF9AA3B2.toInt() else masterColor,
            context.dpf(2.8f), dots = true,
        )

        // ---- 颜色补偿曲线（虚线，量纲是归一化色深，不跟 α 混读）----
        if (colorLine.size >= 2) {
            drawLine(
                canvas, colorLine,
                if (dim) 0xFFB9A6C8.toInt() else colorLineColor,
                context.dpf(1.8f), dots = false,
            )
        }
        drawMarker(canvas)

        // ---- 空状态：没标定点时不要一片空白，明确说清缺什么 ----
        if (brightLine.size < 2 && colorLine.size < 2 && lumLine.size < 2) {
            textPaint.textAlign = Paint.Align.CENTER
            textPaint.textSize = context.dpf(10.5f)
            textPaint.color = C.dim
            canvas.drawText(
                "还没有标定点 · 先记灰阶，再记纯红/绿/蓝",
                plot.centerX(), plot.centerY() - context.dpf(4f), textPaint,
            )
            textPaint.textSize = context.dpf(9f)
            canvas.drawText(
                "每记一次，这里的曲线就多一段",
                plot.centerX(), plot.centerY() + context.dpf(12f), textPaint,
            )
        }

        // ---- 右上角：实测发光 + 当前补偿色 ----
        // 补偿色只有深度模式才随亮度变；非深度模式给恒定值反而误导，所以 0 就不画。
        val realY = sampleAt(lumLine, currentX)
        val lumTxt = if (realY != null) "实测光 ${String.format("%.0f", realY * 100f)}%" else ""
        val compTxt = if (compColorNow != 0) {
            "补偿 #" + String.format("%06X", compColorNow and 0xFFFFFF)
        } else {
            ""
        }
        val head = listOfNotNull(lumTxt.ifEmpty { null }, compTxt.ifEmpty { null }).joinToString(" · ")
        if (head.isNotEmpty()) {
            textPaint.textAlign = Paint.Align.LEFT
            textPaint.textSize = context.dpf(9f)
            textPaint.color = C.sub
            val tw = textPaint.measureText(head)
            val tx = (plot.right - tw).coerceAtLeast(plot.left + context.dpf(120f))
            canvas.drawText(head, tx, context.dpf(13f), textPaint)
            if (compColorNow != 0) {
                // 色块贴在文字左侧：一眼看出"补偿往哪个方向偏"
                dotPaint.style = Paint.Style.FILL
                dotPaint.color = compColorNow
                val s = context.dpf(9f)
                canvas.drawRoundRect(
                    tx - s - context.dpf(3f), context.dpf(6f),
                    tx - context.dpf(3f), context.dpf(6f) + s,
                    context.dpf(2f), context.dpf(2f), dotPaint,
                )
            }
        }

        // ---- 图例（标签取最短写法，才塞得进屏宽）----
        var lx = plot.left
        lx = legend(canvas, lx, context.dpf(14f), if (dim) 0xFF9AA3B2.toInt() else masterColor, "α")
        if (colorLine.size >= 2) {
            legend(
                canvas, lx + context.dpf(8f), context.dpf(14f),
                if (dim) 0xFFB9A6C8.toInt() else colorLineColor, "色",
            )
        }

        // ---- 横轴刻度 ----
        textPaint.textAlign = Paint.Align.LEFT
        textPaint.color = C.dim
        textPaint.textSize = context.dpf(8.5f)
        canvas.drawText("0%", plot.left, h - context.dpf(5f), textPaint)
        textPaint.textAlign = Paint.Align.CENTER
        canvas.drawText("50%", plot.centerX(), h - context.dpf(5f), textPaint)
        textPaint.textAlign = Paint.Align.RIGHT
        canvas.drawText(if (axisIsY) "100% 发光" else "100% 亮度", plot.right, h - context.dpf(5f), textPaint)

        // ---- 当前读数 ----
        val bY = sampleAt(brightLine, currentX)
        textPaint.textAlign = Paint.Align.RIGHT
        textPaint.textSize = context.dpf(9.5f)
        textPaint.color = C.sub
        val axisHead = if (axisIsY) String.format("发光 %2.0f%%", currentX * 100f)
        else String.format("亮度 %2.0f%%", currentX * 100f)
        val txt = if (bY == null) {
            "$axisHead · 曲线待命"
        } else {
            "$axisHead → α ${String.format("%.2f", bY * 100f)}%"
        }
        canvas.drawText(txt, plot.right, plot.top - context.dpf(14f), textPaint)
        if (axisXLabel.isNotEmpty()) {
            textPaint.textAlign = Paint.Align.LEFT
            textPaint.textSize = context.dpf(8.5f)
            textPaint.color = C.dim
            canvas.drawText(axisXLabel, plot.left, plot.top - context.dpf(14f), textPaint)
        }
    }

    private fun legend(canvas: Canvas, x: Float, y: Float, color: Int, label: String): Float {
        linePaint.style = Paint.Style.STROKE
        linePaint.strokeWidth = context.dpf(2.4f)
        linePaint.color = color
        linePaint.pathEffect = null
        canvas.drawLine(x, y - context.dpf(3f), x + context.dpf(14f), y - context.dpf(3f), linePaint)
        textPaint.textAlign = Paint.Align.LEFT
        textPaint.textSize = context.dpf(9f)
        textPaint.color = C.sub
        canvas.drawText(label, x + context.dpf(18f), y, textPaint)
        return x + context.dpf(18f) + textPaint.measureText(label)
    }

    private fun drawLine(
        canvas: Canvas,
        pts: List<Pair<Float, Float>>,
        color: Int,
        width: Float,
        dots: Boolean,
        dashed: Boolean = false,
    ) {
        if (pts.isEmpty()) return
        // 只有一个记录点时，moveTo + STROKE 的路径没有线段，等于什么都没画。
        // 三原色各只记一次是最常见的起点，这时图上一根线都没有，看起来就是"曲线全没了"。
        // 单点必须显式画成圆点。
        if (pts.size == 1) {
            val p = pts[0]
            val vx = plot.left + plot.width() * p.first.coerceIn(0f, 1f)
            val vy = plot.bottom - plot.height() * p.second.coerceIn(0f, 1f)
            dotPaint.style = Paint.Style.FILL
            dotPaint.color = color
            canvas.drawCircle(vx, vy, context.dpf(4f), dotPaint)
            dotPaint.color = 0xFFFFFFFF.toInt()
            canvas.drawCircle(vx, vy, context.dpf(1.8f), dotPaint)
            return
        }
        linePaint.style = Paint.Style.STROKE
        linePaint.strokeCap = Paint.Cap.ROUND
        linePaint.strokeJoin = Paint.Join.ROUND
        linePaint.strokeWidth = width
        linePaint.color = color
        linePaint.pathEffect = if (dashed) DashPathEffect(floatArrayOf(context.dpf(5f), context.dpf(4f)), 0f) else null
        path.reset()
        for ((i, p) in pts.sortedBy { it.first }.withIndex()) {
            val vx = plot.left + plot.width() * p.first.coerceIn(0f, 1f)
            val vy = plot.bottom - plot.height() * p.second.coerceIn(0f, 1f)
            if (i == 0) path.moveTo(vx, vy) else path.lineTo(vx, vy)
        }
        canvas.drawPath(path, linePaint)

        if (!dots) return
        dotPaint.style = Paint.Style.FILL
        for (p in pts) {
            val vx = plot.left + plot.width() * p.first.coerceIn(0f, 1f)
            val vy = plot.bottom - plot.height() * p.second.coerceIn(0f, 1f)
            dotPaint.color = color
            canvas.drawCircle(vx, vy, context.dpf(3.4f), dotPaint)
            dotPaint.color = 0xFFFFFFFF.toInt()
            canvas.drawCircle(vx, vy, context.dpf(1.5f), dotPaint)
        }
    }

    private fun sampleAt(pts: List<Pair<Float, Float>>, x: Float): Float? {
        if (pts.isEmpty()) return null
        val s = pts.sortedBy { it.first }
        if (x <= s.first().first) return s.first().second
        if (x >= s.last().first) return s.last().second
        for (i in 1 until s.size) {
            if (x <= s[i].first) {
                val (x0, y0) = s[i - 1]
                val (x1, y1) = s[i]
                val t = (x - x0) / (x1 - x0).coerceAtLeast(1e-6f)
                return y0 + (y1 - y0) * t
            }
        }
        return s.last().second
    }

    private fun drawMarker(canvas: Canvas) {
        val x = plot.left + plot.width() * currentX
        markPaint.style = Paint.Style.STROKE
        markPaint.strokeWidth = context.dpf(1.2f)
        markPaint.color = C.accent
        canvas.drawLine(x, plot.top, x, plot.bottom, markPaint)
    }
}
