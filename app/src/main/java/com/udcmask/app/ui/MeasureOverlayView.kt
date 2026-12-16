package com.udcmask.app.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.view.View
import kotlin.math.abs

/**
 * 取景页上的四条辅助线。
 *
 * 只做一件事：画四条 1px 的线（上 / 下 / 左 / 右），让用户把它们推到屏下摄像头
 * 那块黑区的四边。线**不响应拖动**——用户先选一条线，再在下面的微调按钮上按步长走，
 * 避免手指盖住黑块、也避免误拖。
 *
 * 文字标签一律贴在屏幕左右边缘、用细引线指到对应的线，并且会主动避开矩形内部：
 * 之前标签压在黑块上，正好把要看的边界挡住了。
 *
 * 方向编号与 [DiamondPad] 一致：**0=上 1=右 2=下 3=左**。
 */
class MeasureOverlayView(context: Context) : View(context) {

    var top = 0f
    var bottom = 0f
    var left = 0f
    var right = 0f

    var selected = -1
        set(v) {
            if (field != v) {
                field = v
                invalidate()
            }
        }

    /** 线被微调后回调（用于刷新底部读数） */
    var onChanged: (() -> Unit)? = null

    private val line = Paint().apply { isAntiAlias = false }
    private val lead = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1f
        color = 0x99FFFFFF.toInt()
    }
    private val tagFill = Paint(Paint.ANTI_ALIAS_FLAG)
    /** 浅底模式的标签描边：底色不再纯白，白标签得靠这根线才立得起来 */
    private val tagEdge = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1f
    }
    private val tagText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.LEFT
        isFakeBoldText = true
    }
    private val tick = Paint().apply { isAntiAlias = false }

    /**
     * 底色是不是浅色（"不显示相机画面"模式）。
     *
     * 原来的青/黄是给相机画面当背景配色用的，放到浅灰底上几乎看不见。
     * 但线是**跨两种背景**画的：一半压在浅灰底上，一半压在纯黑块上
     * （黑块是屏下区域像素被物理关掉，任何 App 图层都盖不住它）。
     * 所以浅底模式选的不是"深色"，而是中等亮度、高饱和的蓝/红 —— 两种背景上都读得出来。
     */
    var onLightBackdrop = false
        set(v) {
            if (field != v) {
                field = v
                invalidate()
            }
        }

    private val colorIdle = 0xFF00E5FF.toInt()
    private val colorActive = 0xFFFFD54F.toInt()
    /** 浅底：深蓝，在黑块上偏暗但不消失，在浅灰上清晰 */
    private val colorIdleLight = 0xFF0A5FCC.toInt()
    /** 浅底：红，浅灰与纯黑上都是高对比，且一眼能认出"当前这条在调" */
    private val colorActiveLight = 0xFFE5342B.toInt()

    private fun dpx(v: Float): Float = v * resources.displayMetrics.density
    private fun spx(v: Float): Float = v * resources.displayMetrics.scaledDensity

    /**
     * 用已有的遮罩矩形初始化四条线。
     *
     * 线的像素本身占在矩形外侧 1px（见 [currentRect]）：这样四条线**框住的内侧**
     * 才等于遮罩本体。直接打开测量页不送动就套用，尺寸保持原样，不会凭空白涨/缩 1px。
     */
    fun setFromRect(r: RectF) {
        top = r.top - 1f
        bottom = r.bottom + 1f
        left = r.left - 1f
        right = r.right + 1f
        clampLines()
        invalidate()
        onChanged?.invoke()
    }

    /**
     * 套用出去的实际遮罩矩形 = **四条 1px 辅助线围出来的内侧区域**。
     *
     * 线画在 [snap] 格上且占 1px：上/左线在 [v, v+1) / [v, v+1)，下/右线在
     * [v-1, v) / [v-1, v)。如果直接把 v 当边界，遮罩边缘就会压在线上（视觉上多出
     * 1px、像是比框大一点）。所以这里统一取线的内侧：left+1 .. right-1、top+1 .. bottom-1。
     * 读数、中心、宽高和最终写入配置的几何全部走这一份，保证「看到的框 = 套用的遮罩」。
     */
    fun currentRect(out: RectF = RectF()): RectF {
        out.set(
            snap(left) + 1f,
            snap(top) + 1f,
            snap(right) - 1f,
            snap(bottom) - 1f,
        )
        return out
    }

    /** 中心/宽高按内侧实际遮罩报，避免面板读数和实际落位对不上 */
    val centerX: Float get() = (snap(left) + snap(right)) / 2f
    val centerY: Float get() = (snap(top) + snap(bottom)) / 2f
    val boxWidth: Float get() = (snap(right) - snap(left) - 2f).coerceAtLeast(0f)
    val boxHeight: Float get() = (snap(bottom) - snap(top) - 2f).coerceAtLeast(0f)

    /**
     * 坐标对齐到物理像素边界。
     *
     * 1px 的线只有整格落位才是"有/没有"两种状态；落半格会画出两条半亮灰线，
     * "推进去就被吃掉"于是变成"推进去变暗"，肉眼判不出临界点，这套卡线就失效了。
     *
     * 只对齐**显示与取值**，`top/bottom/left/right` 仍按浮点累积，
     * 所以 0.1 这种亚像素步长连按几次仍会跳 1px（既不丢精度、也不会按不动）。
     */
    private fun snap(v: Float): Float = Math.round(v).toFloat()

    /**
     * 按一个步长移动当前选中的线。
     *
     * 正负号就是屏幕坐标的加/减：`+` 让线往右/往下，`−` 往左/往上。
     * 选中的线在底部有读数，按一下就能看到数字变，不需要猜。
     */
    fun moveSelected(delta: Float) {
        if (selected < 0) return
        when (selected) {
            0 -> top += delta
            1 -> right += delta
            2 -> bottom += delta
            3 -> left += delta
        }
        clampLines()
        invalidate()
        onChanged?.invoke()
    }

    /** 选中线对应的**遮罩边界**（已扣掉线本身 1px，与实际套用一致） */
    fun selectedValue(): Float = edgeOf(selected)

    /**
     * 某条线对应的**遮罩边界**（线内侧那一侧）。
     *
     * 上/左线占格 [v, v+1)、下/右线占格 [v-1, v)，所以边界一律取线的内侧 1px：
     * 与 [currentRect]、底部读数、最终写入配置的几何完全同源。
     */
    private fun edgeOf(dir: Int): Float = when (dir) {
        0 -> snap(top) + 1f
        1 -> snap(right) - 1f
        2 -> snap(bottom) - 1f
        3 -> snap(left) + 1f
        else -> 0f
    }

    private fun clampLines() {
        if (width <= 0 || height <= 0) return
        // 内侧要留出至少 2px 宽高（外加两侧各 1px 线格）
        val minGap = 4f
        val w = width.toFloat()
        val h = height.toFloat()
        top = top.coerceIn(0f, h - minGap)
        bottom = bottom.coerceIn(top + minGap, h)
        left = left.coerceIn(0f, w - minGap)
        right = right.coerceIn(left + minGap, w)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        clampLines()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (width <= 0 || height <= 0) return

        // 四条线各画满整屏：上/下贯穿横边，左/右贯穿竖边。
        //
        // ── 判据：线要"被黑块吃掉"，而不是贴在外面看着对齐 ──
        // 屏下那块是像素被物理关掉，App 画进去的像素不发光，所以线一旦落进黑块就
        // 直接变成纯黑、消失。于是四条线的像素格一律**朝矩形内侧**：
        //
        //   上 / 左 → 占格 [v, v+1)，中心 v+0.5f
        //   下 / 右 → 占格 [v-1, v)，中心 v-0.5f
        //
        // 这样从外往里推时：
        //   上/左：线中间"啪"地断掉的那一刻，v 正好等于黑块边界；
        //   下/右：线中间的缺口"啪"地接上的那一刻，v 也正好等于边界。
        // 有颜色 → 纯黑是 0/1 的突变，不受色差、半透明、抗锯齿影响，
        // 比"目测线边缘和黑块边缘重合"准一个数量级 —— 后者要看两根边界谁压谁，
        // 差一丝都读不出来，还会被屏幕本身的边缘过渡带骗。
        //
        // 三个前提缺一不可，否则"消失"会退化成"变暗"，判据立刻失效：
        //   ① strokeWidth 恒为 1（物理像素）
        //   ② isAntiAlias = false（跨半格会糊成两条半亮灰线）
        //   ③ 坐标 snap 到整像素（见 [snap]，currentRect 也按整数交出去）
        // 上 / 下 / 左 / 右四条线各 1px，全部朝框**内侧**画；套用取的是线内那一圈
        // （currentRect 对四条线各让 1px），所以遮罩边缘不会压在线上/越过线。
        // 线用非抗锯齿 1px 且落整格，黑块（物理熄像素）把它整格吃掉那一刻就是边界。
        val cIdle = if (onLightBackdrop) colorIdleLight else colorIdle
        val cActive = if (onLightBackdrop) colorActiveLight else colorActive
        for (i in 0..3) {
            line.color = if (i == selected) cActive else cIdle
            line.strokeWidth = 1f
            if (i == 0 || i == 2) {
                val y = if (i == 0) snap(top) + 0.5f else snap(bottom) - 0.5f
                canvas.drawLine(0f, y, width.toFloat(), y, line)
                drawEndTicks(canvas, y, true, i == selected)
            } else {
                val x = if (i == 1) snap(right) - 0.5f else snap(left) + 0.5f
                canvas.drawLine(x, 0f, x, height.toFloat(), line)
                drawEndTicks(canvas, x, false, i == selected)
            }
        }

        drawTags(canvas)
    }

    /** 线两端的小刻度，屏幕上更容易找到线的位置；只有 3px 长，不挡东西 */
    private fun drawEndTicks(canvas: Canvas, v: Float, horizontal: Boolean, active: Boolean) {
        tick.color = when {
            active -> if (onLightBackdrop) colorActiveLight else colorActive
            onLightBackdrop -> colorIdleLight
            else -> 0xCC00E5FF.toInt()
        }
        tick.strokeWidth = 2f
        val len = dpx(5f)
        if (horizontal) {
            canvas.drawLine(1f, v, 1f + len, v, tick)
            canvas.drawLine(width - 1f - len, v, width - 1f, v, tick)
        } else {
            canvas.drawLine(v, 1f, v, 1f + len, tick)
            canvas.drawLine(v, height - 1f - len, v, height - 1f, tick)
        }
    }

    // ------------------------------------------------------------------
    // 标签：贴屏幕左右边缘 + 引线，主动避开矩形内部
    // ------------------------------------------------------------------

    private class Tag(
        val dir: Int,
        val text: String,
        val anchorY: Float,
        val side: Int,       // 0 = 贴左边缘, 1 = 贴右边缘
        val targetX: Float,
        val targetY: Float,
    ) {
        var x = 0f
        var y = 0f
        var w = 0f
        var h = 0f
    }

    private fun drawTags(canvas: Canvas) {
        val margin = dpx(6f)
        val padH = dpx(6f)
        val tagH = dpx(20f)
        val gap = dpx(4f)
        tagText.textSize = spx(10.5f)

        // 标签上的数字与底部读数同源：都报「实际套用边界」（线内侧 1px）且取整，
        // 否则会出现"标签写 100.0、读数写 101"这种对不上的情况。
        val labels = arrayOf(
            "上 " + one(edgeOf(0)),
            "右 " + one(edgeOf(1)),
            "下 " + one(edgeOf(2)),
            "左 " + one(edgeOf(3)),
        )

        // 上线/下线/左线的标签放左侧边缘，右线放右侧边缘：
        // 这样每条标签都紧挨着自己那条线，引线很短，不会横穿黑块。
        val tags = ArrayList<Tag>(4)
        tags.add(Tag(0, labels[0], top, 0, left, top))
        tags.add(Tag(2, labels[2], bottom, 0, left, bottom))
        tags.add(Tag(3, labels[3], (top + bottom) / 2f, 0, left, (top + bottom) / 2f))
        tags.add(Tag(1, labels[1], (top + bottom) / 2f, 1, right, (top + bottom) / 2f))

        for (t in tags) {
            t.w = tagText.measureText(t.text) + padH * 2f
            t.h = tagH
            t.x = if (t.side == 0) margin else width.toFloat() - margin - t.w
            t.y = placeTagY(t, gap)
        }
        separateLeftTags(tags, gap)

        // 先画引线再画标签，引线压在标签底下，看起来是"从标签牵出来的"
        for (t in tags) {
            lead.color = when {
                t.dir == selected ->
                    if (onLightBackdrop) 0xCCE5342B.toInt() else 0xCCFFD54F.toInt()
                onLightBackdrop -> 0x99000000.toInt()
                else -> 0x80FFFFFF.toInt()
            }
            val sx = if (t.side == 0) t.x + t.w else t.x
            val towardLeft = t.targetX <= sx
            // 从标签靠屏幕中心的一侧出来，先平走一小段，再连到线端点
            val elbow = if (towardLeft) sx - dpx(7f) else sx + dpx(7f)
            canvas.drawLine(sx, t.y + t.h / 2f, elbow, t.y + t.h / 2f, lead)
            canvas.drawLine(elbow, t.y + t.h / 2f, t.targetX, t.targetY, lead)
        }

        for (t in tags) {
            val active = t.dir == selected
            // 深色胶囊压在相机画面上很清楚；浅底模式换成白胶囊+深字，
            // 白底与盖板差得很小，再补一圈浅灰描边，标签才不至于"没边"。
            tagFill.color = when {
                active -> if (onLightBackdrop) 0xF2E5342B.toInt() else 0xF2FFD54F.toInt()
                onLightBackdrop -> 0xFFFFFFFF.toInt()
                else -> 0xD9000000.toInt()
            }
            canvas.drawRoundRect(t.x, t.y, t.x + t.w, t.y + t.h, dpx(5f), dpx(5f), tagFill)
            if (onLightBackdrop && !active) {
                tagEdge.color = 0xFFC3C9D2.toInt()
                canvas.drawRoundRect(t.x, t.y, t.x + t.w, t.y + t.h, dpx(5f), dpx(5f), tagEdge)
            }
            tagText.color = when {
                active -> if (onLightBackdrop) 0xFFFFFFFF.toInt() else 0xFF1A1A1A.toInt()
                onLightBackdrop -> 0xFF1A1A1A.toInt()
                else -> 0xFFFFFFFF.toInt()
            }
            val baseline = t.y + t.h / 2f - (tagText.ascent() + tagText.descent()) / 2f
            canvas.drawText(t.text, t.x + padH, baseline, tagText)
        }
    }

    /**
     * 给标签找一个不压住矩形内部的 y。
     *
     * 顺序：先放线的位置 → 若和矩形相交就挪到矩形上方 → 上面没空间就挪到下方 →
     * 都不行（矩形贴满屏）就夹回屏内，接受轻微压边（物理上没别的地方可放）。
     */
    private fun placeTagY(t: Tag, gap: Float): Float {
        val minY = dpx(2f)
        val maxY = height.toFloat() - t.h - dpx(2f)
        var y = t.anchorY - t.h / 2f
        val overlaps = { yy: Float ->
            yy + t.h > top + 0.5f && yy < bottom - 0.5f &&
                t.x + t.w > left + 0.5f && t.x < right - 0.5f
        }
        if (!overlaps(y)) return y.coerceIn(minY, maxY)

        val above = top - t.h - gap
        if (above >= minY) return above
        val below = bottom + gap
        if (below <= maxY) return below
        return y.coerceIn(minY, maxY)
    }

    /** 左侧可能有三条标签（上/下/左），纵向互相推开，避免叠在一起看不清 */
    private fun separateLeftTags(tags: List<Tag>, gap: Float) {
        val leftOnes = tags.filter { it.side == 0 }.sortedBy { it.y }
        val topLimit = dpx(2f)
        val bottomLimit = height.toFloat() - dpx(2f)

        var cursor = topLimit
        for (t in leftOnes) {
            if (t.y < cursor) t.y = cursor
            cursor = t.y + t.h + gap
        }
        // 整体超出屏幕底部时，从下往上回推
        var back = bottomLimit
        for (t in leftOnes.asReversed()) {
            if (t.y + t.h > back) t.y = back - t.h
            back = t.y - gap
        }
        for (t in leftOnes) {
            t.y = t.y.coerceIn(topLimit, (bottomLimit - t.h).coerceAtLeast(topLimit))
        }
    }

    /** 整像素读数；显式指定 Locale.US，避免部分语言把小数点写成逗号 */
    private fun one(v: Float): String = String.format(java.util.Locale.US, "%.0f", v)
}
