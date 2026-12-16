package com.udcmask.app.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import com.udcmask.core.DarkScene
import com.udcmask.core.MaskRenderer
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 「真机摄像头位置」实况层。
 *
 * 它被钉在 Activity 窗口的最顶端（窗口铺满整屏，所以这里就是屏幕 y=0），
 * 按屏幕物理像素 **1:1 映射、顶部对齐**，因此这块 View 上画出来的遮罩，
 * 坐标和像素完全等于真机上那块遮罩 —— 不是缩略图，也不是页面里另找地方模拟的一块。
 *
 * 底色照原版 App 的 `#test-background`：整条横向铺满、向下渐隐；
 * 遮罩压在上面，接缝有没有色差一眼就能看出来（[fullScreenBackdrop] = false）。
 *
 * 「遮罩看不见」时只画一个虚线框标出它该在哪（可在「校色 → 显示」里关掉）。
 * **不画任何文字**：顶部这块必须和真机一致，只有底色 + 遮罩本体，
 * 文字压在上面既挡遮罩也挡底色，看接缝时最要不得。
 */
class CameraPreview @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : MaskRenderer(context, attrs) {

    init {
        // 不额外涂一层白：透出窗口底色，这条渐变就直接落在页面最顶上，
        // 和下面的界面是同一张纸（涂白会多出一条"白条"的感觉）
        sceneColor = 0
        outlineMask = true
        // 只画"摄像头那一条"的底色渐变，不是整屏涂死
        fullScreenBackdrop = false
    }

    private val hintStroke = Paint(Paint.ANTI_ALIAS_FLAG)
    private val hintFrame = RectF()

    /**
     * 遮罩现在为什么没画出来。null = 正常。
     *
     * 取值：`"disabled"` 关掉了、`"alpha"` 不透明度是 0、`"dark"` OLED 暗场抑制
     * 把 α 缩到 0（物理上正确，不是故障）、`"tiny"` 尺寸被收成 0、`"outside"` 挪到条幅外面了。
     * 只用来决定画不画虚线框，以及「点一下顶部」该怎么救回来。
     */
    fun hiddenReason(): String? {
        val cfg = config
        if (!cfg.enabled) return "disabled"
        val effective = cfg.effectiveAlpha(brightnessFactor)
        if (effective <= 0.0035f) {
            // 纯黑画面下遮罩淡出是正确行为，不能当成「不透明度 0」去改用户的 α。
            // 标定工具态（校色页铺着底色）不抑制，所以那时不算「暗场淡出」。
            val f = DarkScene.factorFor(cfg.sceneColor(), cfg.suppressActive())
            return if (cfg.suppressActive() && f < 0.9f && cfg.alpha > 0.0035f) "dark" else "alpha"
        }
        if (fitScale <= 0.01f) return null
        val r = cfg.rect(RectF())
        // 四边一路往里收会把宽/高收成 0 甚至负数，这时遮罩和底色都画不出来
        if (r.width() <= 1.5f || r.height() <= 1.5f) return "tiny"
        val top = r.top * fitScale + fitDy
        val bottom = r.bottom * fitScale + fitDy
        // 条幅只截取屏幕最上面那一段：遮罩整块落在这段之外就什么都看不到
        if (bottom <= 1f || top >= height - 1f) return "outside"
        return null
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        // 高度由宿主按真实屏幕像素给死；这里按同一套比例兜个底
        val h = if (topRegion > 0 && screenWidth > 0) {
            (w.toFloat() * topRegion / screenWidth).roundToInt().coerceAtLeast(1)
        } else {
            MeasureSpec.getSize(heightMeasureSpec)
        }
        setMeasuredDimension(w, h)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (hiddenReason() == null) return
        // 低不透明度时虚线框会盖住对比色；用户可以在「校色 → 显示」里关掉它。
        // 关掉的只是这一层虚线框，hiddenReason() 仍然照常返回，点顶部一键恢复不受影响。
        if (config.showHiddenHint) drawHiddenFrame(canvas)
    }

    /** 只画虚线框：标出"这里应该有遮罩"，不写任何字。 */
    private fun drawHiddenFrame(canvas: Canvas) {
        if (width <= 0 || height <= 0 || fitScale <= 0.01f) return
        val d = resources.displayMetrics.density

        // 遮罩还看得到一部分就贴着它画，否则画在默认机位（顶部居中 30dp）
        val r = config.rect(RectF())
        hintFrame.set(
            r.left * fitScale + fitDx,
            r.top * fitScale + fitDy,
            r.right * fitScale + fitDx,
            r.bottom * fitScale + fitDy,
        )
        val visible = hintFrame.bottom > 1f && hintFrame.top < height - 1f
        val tooSmall = hintFrame.width() < 8f * d || hintFrame.height() < 8f * d
        if (!visible || tooSmall) {
            val cw = min(width * 0.16f, 30f * d)
            hintFrame.set((width - cw) / 2f, 3.5f * d, (width + cw) / 2f, 3.5f * d + cw)
        }

        hintStroke.style = Paint.Style.STROKE
        hintStroke.strokeWidth = 1.6f * d
        hintStroke.color = 0xFF8A94A6.toInt()
        hintStroke.pathEffect = DashPathEffect(floatArrayOf(6f * d, 5f * d), 0f)
        canvas.drawRoundRect(hintFrame, 6f * d, 6f * d, hintStroke)
        hintStroke.pathEffect = null
    }
}
