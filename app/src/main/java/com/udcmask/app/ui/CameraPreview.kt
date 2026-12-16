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
 * 另外它自己会处理"遮罩看不见"的几种状态（关掉了 / 不透明度 0 / 被挪到条幅外面）：
 * 直接在摄像头位置画一个虚线框 + 提示字，避免用户以为整个 App 坏了。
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
        // 只画"摄像头那一条"的底色渐变，不是整屏涂死（整屏涂死是给全屏校准用的）
        fullScreenBackdrop = false
    }

    private val hintStroke = Paint(Paint.ANTI_ALIAS_FLAG)
    private val hintFill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val hintText = Paint(Paint.ANTI_ALIAS_FLAG)
    private val hintFrame = RectF()

    /**
     * 遮罩现在为什么看不见。null = 正常能看见。
     *
     * 取值：`"disabled"` 关掉了、`"alpha"` 不透明度是 0、`"dark"` OLED 暗场抑制
     * 把 α 缩到 0（物理上正确，不是故障）、`"tiny"` 尺寸被收成 0、`"outside"` 挪到条幅外面了。
     * MainActivity 用它决定「点一下顶部」该怎么救回来。
     */
    fun hiddenReason(): String? {
        val cfg = config
        if (!cfg.enabled) return "disabled"
        val effective = cfg.effectiveAlpha(brightnessFactor)
        if (effective <= 0.0035f) {
            // 纯黑画面下遮罩淡出是正确行为，不能提示成「不透明度 0%」让人去调高 α
            val f = DarkScene.factorFor(cfg.sceneColor(), cfg.darkSuppress)
            return if (cfg.darkSuppress && f < 0.9f && cfg.alpha > 0.0035f) "dark" else "alpha"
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
        val reason = hiddenReason() ?: return
        // 低不透明度时虚线框会盖住对比色；用户可以在「校色 → 显示」里关掉它。
        // 关掉的只是这一层提示绘制，hiddenReason() 仍然照常返回，点顶部一键恢复不受影响。
        if (config.showHiddenHint) drawHiddenHint(canvas, reason)
    }

    /**
     * 在摄像头位置画"这里应该有遮罩"的提示。
     *
     * 视觉上要能同时应付白底和深色底：虚线框 + 半透明白底黑字的胶囊，
     * 不管遮罩是什么颜色、底色是白还是黑，都读得出来。
     */
    private fun drawHiddenHint(canvas: Canvas, reason: String) {
        if (width <= 0 || height <= 0 || fitScale <= 0.01f) return
        val d = resources.displayMetrics.density
        val cfg = config

        // 提示框位置：遮罩还看得到一部分就贴着它画，否则画在默认机位（顶部居中 30dp）
        val r = cfg.rect(RectF())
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
            val ch = cw
            hintFrame.set((width - cw) / 2f, 3.5f * d, (width + cw) / 2f, 3.5f * d + ch)
        }

        hintStroke.style = Paint.Style.STROKE
        hintStroke.strokeWidth = 1.6f * d
        hintStroke.color = 0xFF8A94A6.toInt()
        hintStroke.pathEffect = DashPathEffect(floatArrayOf(6f * d, 5f * d), 0f)
        canvas.drawRoundRect(hintFrame, 6f * d, 6f * d, hintStroke)
        hintStroke.pathEffect = null

        val label = when (reason) {
            "disabled" -> "遮罩已关闭 · 点这里恢复"
            "alpha" -> "不透明度 0% · 先在下面调高"
            "dark" -> "纯黑画面无色差 · 遮罩已自动淡出（正常，可关暗场抑制）"
            "tiny" -> "尺寸被收到 0 · 点这里恢复默认机位"
            else -> "遮罩在条幅下方 · 点这里回到默认机位"
        }

        hintText.textSize = 11.5f * d
        hintText.color = 0xFF39424E.toInt()
        hintText.isAntiAlias = true
        hintText.typeface = android.graphics.Typeface.DEFAULT_BOLD
        val padH = 8f * d
        val padV = 4.5f * d
        val tw = hintText.measureText(label)
        val th = hintText.textSize
        val boxW = tw + padH * 2
        val boxH = th + padV * 2
        var bx = width / 2f - boxW / 2f
        bx = bx.coerceIn(4f * d, (width - boxW - 4f * d).coerceAtLeast(4f * d))
        var by = hintFrame.bottom + 6f * d
        if (by + boxH > height - 2f * d) by = hintFrame.top - boxH - 6f * d
        by = by.coerceIn(2f * d, (height - boxH - 2f * d).coerceAtLeast(2f * d))

        hintFill.color = 0xF2FFFFFF.toInt()
        canvas.drawRoundRect(bx, by, bx + boxW, by + boxH, boxH / 2f, boxH / 2f, hintFill)
        canvas.drawText(label, bx + padH, by + padV + th * 0.82f, hintText)
    }
}
