package com.udcmask.core

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PointF
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.util.AttributeSet
import android.view.View
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 遮罩渲染器。
 *
 * 设计要点：
 * 1. **纯 float 绘制**：所有几何量都用 float 直接进 Canvas，不做 int 取整，
 *    因此 0.5px 的位移/缩放是真实的子像素偏移（配合抗锯齿，边缘覆盖率会实时变化）。
 * 2. **羽化用"环形带"而不是"层叠实心"**：把羽化区切成 N 个同心环带，每个像素只被一条带覆盖，
 *    这样 alpha 不会因为多层叠加而越叠越黑（这是很多同类 app 的老问题）。
 * 3. **屏幕坐标系**：内部始终按真实屏幕像素作图，通过 fit 变换映射到 View 空间，
 *    所以同一个渲染器既能当全屏系统悬浮层（1:1），也能当 App 内的小预览（缩放）。
 */
open class MaskRenderer @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    /** 当前配置 */
    var config: MaskConfig = MaskConfig()
        set(value) {
            field = value
            invalidate()
        }

    /** 配置所对应的"屏幕"尺寸（px）。全屏悬浮层时自动等于 View 尺寸。 */
    var screenWidth: Int = 1080
    var screenHeight: Int = 2400

    /** 环境亮度 0..1，用于 autoBrightness */
    var brightnessFactor: Float = 1f
        set(value) {
            if (abs(field - value) > 0.004f) {
                field = value
                // 只有亮度曲线会用这个值：屏幕亮度一变就得重绘，否则
                // 「调亮度，遮罩的不透明度纹丝不动」。
                if (config.curveEnabled) invalidate()
            }
        }

    /** 是否显示网格/标尺/坐标等辅助线 */
    var showGuides: Boolean = false
        set(value) {
            if (field != value) {
                field = value
                invalidate()
            }
        }

    /**
     * 强制显示辅助线（不会触发 invalidate，供子类在 onDraw 里临时打开用，
     * 避免 onDraw 中修改 showGuides 造成无限重绘）
     */
    var forceGuides: Boolean = false

    /** 临时隐藏遮罩本体（只留辅助线，方便观察屏幕本身） */
    var maskVisible: Boolean = true
        set(value) {
            if (field != value) {
                field = value
                invalidate()
            }
        }

    /** 是否自动适配（预览用）；全屏悬浮层设为 false 并让 screen 尺寸 = View 尺寸 */
    var autoFit: Boolean = false
        set(value) {
            field = value
            requestLayout()
            invalidate()
        }

    /** 是否画出"屏幕边界"框（预览时提示这是整块屏幕） */
    var showScreenFrame: Boolean = false
        set(value) {
            field = value
            invalidate()
        }

    /**
     * 测试底色是否铺满整屏。
     *
     * 全屏校准时整屏都是自己画的（含底部控制条），铺满最好判断；
     * 但平时遮罩层是盖在 App 界面之上的，铺满就把滑块按钮全糊住了，
     * 所以那时只在遮罩周围铺一条色带——既能当对照板，又看得见界面。
     */
    var fullScreenBackdrop: Boolean = true
        set(value) {
            if (field != value) {
                field = value
                invalidate()
            }
        }

    /**
     * 要不要画对照底色。
     *
     * App 内预览一直画（不然就看不见颜色了）；真实悬浮层只在全屏校准时画——
     * 平时我们自己的页面已经在大条幅里显示同一份底色了，悬浮层再画一遍
     * 只会盖住标题栏、看起来像两条白带子。
     */
    var backdropEnabled: Boolean = true
        set(value) {
            if (field != value) {
                field = value
                invalidate()
            }
        }

    /**
     * 预览时画一块"模拟屏幕"（壁纸 + 状态栏 + 示例应用），
     * 这样遮罩与背景的融合效果接近真实观感，便于判断颜色合不合适。
     */
    var showMockScreen: Boolean = false
        set(value) {
            if (field != value) {
                field = value
                invalidate()
            }
        }

    /**
     * 只显示屏幕顶部的一段（px），0 = 显示整块屏幕。
     *
     * 用于「摄像头区域实况」：按**宽度**映射、顶部对齐，不居中留白，
     * 所以看到的就是真机屏幕最上面那一条的真实比例（1:1 或等比缩放）。
     */
    var topRegion: Int = 0
        set(value) {
            if (field != value) {
                field = value
                requestLayout()
                invalidate()
            }
        }

    /** 预览区的底色（绘在对照底色之下）。0 = 不涂，透出父容器颜色 */
    var sceneColor: Int = 0
        set(value) {
            if (field != value) {
                field = value
                invalidate()
            }
        }

    /**
     * 整层暂时不画（本 App 在前台时悬浮层让位，别把色块画在自己界面上）。
     * 全屏校准不受影响。
     */
    var suppressed: Boolean = false
        set(value) {
            if (field != value) {
                field = value
                invalidate()
            }
        }

    /**
     * 给遮罩描一圈 1px 细边（只给 App 内预览用）。
     *
     * 遮罩颜色接近底色时（或干脆调成全黑）在黑色页面上就找不到它了，
     * 有这一圈细边才看得见、拖得动。真实悬浮层不描边。
     */
    var outlineMask: Boolean = false
        set(value) {
            if (field != value) {
                field = value
                invalidate()
            }
        }

    // ---- 视图映射（屏幕 px -> View px）----
    var fitScale: Float = 1f
        private set
    var fitDx: Float = 0f
        private set
    var fitDy: Float = 0f
        private set

    private val shapePath = Path()
    private val pathTmp = Path()
    private val rectBase = RectF()
    private val rectOuter = RectF()
    private val rectInner = RectF()
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val guidePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        color = 0xFF39424E.toInt()
    }
    private val mockPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var mockShader: LinearGradient? = null
    private var mockW = 0
    private var mockH = 0

    init {
        fillPaint.style = Paint.Style.FILL
        setLayerType(LAYER_TYPE_HARDWARE, null)
        setWillNotDraw(false)
    }

    // ------------------------------------------------------------------
    // 尺寸 / 映射
    // ------------------------------------------------------------------

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (topRegion > 0) {
            // 顶部实况：按宽度映射、顶部对齐（不做垂直居中留白）
            fitScale = if (screenWidth > 0) w.toFloat() / screenWidth else 1f
            fitDx = 0f
            fitDy = 0f
        } else if (autoFit) {
            computeFit(w.toFloat(), h.toFloat(), screenWidth.toFloat(), screenHeight.toFloat())
        } else {
            // 1:1 模式：View 有多大，屏幕就有多大（全屏悬浮层）
            fitScale = 1f
            fitDx = 0f
            fitDy = 0f
            if (w > 0 && h > 0) {
                screenWidth = w
                screenHeight = h
            }
        }
    }

    fun computeFit(viewW: Float, viewH: Float, sw: Float, sh: Float) {
        if (viewW <= 0f || viewH <= 0f || sw <= 0f || sh <= 0f) return
        val s = min(viewW / sw, viewH / sh)
        fitScale = s
        fitDx = (viewW - sw * s) / 2f
        fitDy = (viewH - sh * s) / 2f
        invalidate()
    }

    // ------------------------------------------------------------------
    // 绘制
    // ------------------------------------------------------------------

    override fun onDraw(canvas: Canvas) {
        if (suppressed) return
        val cfg = config
        // 总开关关闭（没启动遮罩）时整层一律不画：包括测试底色、模拟屏、辅助线。
        // 以前只有遮罩本体受 cfg.enabled 控制，testBackdrop 底色和 sceneColor 仍会
        // 先画出来 —— 总开关关了（或通道 OFF）还能整屏铺上一次选过的测试色。
        if (!cfg.enabled) return
        canvas.save()
        if (fitScale != 1f || fitDx != 0f || fitDy != 0f) {
            canvas.translate(fitDx, fitDy)
            canvas.scale(fitScale, fitScale)
        }
        val sw = screenWidth.toFloat()
        val sh = screenHeight.toFloat()

        if (sceneColor != 0) {
            fillPaint.shader = null
            fillPaint.color = sceneColor
            canvas.drawRect(0f, 0f, sw, sh, fillPaint)
        }

        if (showMockScreen) drawMockScreen(canvas, sw, sh)

        // 测试底色：范围直接跟着遮罩（纯色 / 渐变两种画法，见 drawBackdrop）
        if (cfg.testBackdrop != 0 && backdropEnabled) drawBackdrop(canvas, cfg, sw, sh)

        if (cfg.enabled && maskVisible) {
            drawMask(canvas, cfg)
            // 描边只是"看清遮罩边在哪"的辅助手段，默认不开（原版没有），主页有开关
            if (outlineMask && cfg.showOutline) drawMaskOutline(canvas, cfg)
        }

        if (showScreenFrame) drawScreenFrame(canvas, sw, sh)

        val guides = showGuides || forceGuides
        if (guides) drawGuideGeometry(canvas, cfg, sw, sh)
        canvas.restore()

        // 标注文字不参与 fit 变换，保证缩略图里也是清晰的 dp 字号
        if (guides) drawGuideLabels(canvas, cfg)

        // 遮罩本体画完就结束了：颜色直接显示在遮罩位置上，
        // 不再另挂一条独立的对比条（原版也只有"孔位色块 + 周围渐变底色"）。
    }

    /**
     * 测试底色（对照板）。
     *
     * 渲染范围**直接跟着遮罩走**：从屏幕最顶端（y=0）横向铺满，到底边 = 遮罩下沿
     * 再加一点点余量（下沿那一圈要留得住，遮罩底边的接缝才比得出来）。
     * 遮罩上下左右一动、变大变小，这块底色就跟着动、跟着长。
     *
     * 两种画法（[MaskConfig.backdropStyle]）：
     *  - [BACKDROP_SOLID]    纯色：整块同一个颜色，硬边，量边界最准；
     *  - [BACKDROP_GRADIENT] 渐变：从这块的顶边到底边，颜色 → 透明线性过渡（原版观感）。
     *
     * ⚠️ 颜色只由 [MaskConfig.testBackdrop] 决定，和遮罩的 RGBA **没有关系**。
     * 这里必须先把画笔的 alpha 复位成 255：`fillPaint` 是共用的，画完遮罩后它的
     * alpha 还停在上一次 `withAlpha(遮罩色, 遮罩不透明度)` 的值上，而 shader 的颜色
     * 会被画笔 alpha 再乘一次——不复位的话整块底色就会"跟着遮罩的不透明度变淡"。
     */
    private fun drawBackdrop(canvas: Canvas, cfg: MaskConfig, sw: Float, sh: Float) {
        val color = cfg.testBackdrop

        // 先复位画笔（颜色 + alpha 一起），别让上一帧遮罩的 alpha 残留污染底色
        fillPaint.shader = null
        fillPaint.color = color

        if (fullScreenBackdrop) {                 // 全屏校准：整屏铺满，不做渐隐
            canvas.drawRect(0f, 0f, sw, sh, fillPaint)
            return
        }

        val r = cfg.rect(rectBase)
        if (r.width() <= 0.05f || r.height() <= 0.05f) return

        // 底边 = 遮罩下沿 + 一圈余量（跟着遮罩的高度走，遮罩变大就多留一点）
        val bottom = (r.bottom + max(r.height() * 0.12f, dp(6f))).coerceIn(1f, sh)
        if (bottom <= 1f) return

        if (cfg.backdropStyle == BACKDROP_GRADIENT) {
            // 末端必须用**同一个颜色、alpha=0**，不能写 0x00FFFFFF：
            // Android 的 LinearGradient 按非预乘插值，末端给白色等于把中段往白里拉，
            // 灰底会渐变成"上半截偏白"——而这块底色就是拿来比色差的，偏一点就白调了。
            fillPaint.shader = LinearGradient(
                0f, 0f, 0f, bottom,
                color, color and 0x00FFFFFF,
                Shader.TileMode.CLAMP,
            )
        }
        canvas.drawRect(0f, 0f, sw, bottom, fillPaint)
        fillPaint.shader = null
    }

    /** 预览用：沿遮罩形状描一圈细边，保证在纯黑/同色底上也能看见它 */
    private fun drawMaskOutline(canvas: Canvas, cfg: MaskConfig) {
        val base = cfg.rect(rectBase)
        if (base.width() <= 0.05f || base.height() <= 0.05f) return
        val inv = if (fitScale > 0.01f) 1f / fitScale else 1f
        guidePaint.style = Paint.Style.STROKE
        guidePaint.pathEffect = null
        guidePaint.strokeWidth = 1f * inv
        guidePaint.color = 0x992F6FED.toInt()
        shapePath.reset()
        appendShape(shapePath, cfg, base, 0f)
        if (abs(cfg.rotation) > 0.01f) {
            canvas.save()
            canvas.rotate(cfg.rotation, cfg.centerX, cfg.centerY)
            canvas.drawPath(shapePath, guidePaint)
            canvas.restore()
        } else {
            canvas.drawPath(shapePath, guidePaint)
        }
    }

    /** 预览时把"整块屏幕"的边界画出来，方便判断遮罩在屏幕中的相对位置 */
    private fun drawScreenFrame(canvas: Canvas, sw: Float, sh: Float) {
        val inv = if (fitScale > 0.01f) 1f / fitScale else 1f
        guidePaint.style = Paint.Style.STROKE
        guidePaint.pathEffect = null
        guidePaint.strokeWidth = 1.4f * inv
        guidePaint.color = 0x552F6FED
        canvas.drawRect(0.01f, 0.01f, sw - 0.01f, sh - 0.01f, guidePaint)
        // 顶部 8% 区域淡染，提示这是状态栏地带
        fillPaint.color = 0x0F2F6FED
        canvas.drawRect(0f, 0f, sw, sh * 0.08f, fillPaint)
    }

    /**
     * 预览用的"模拟屏幕"：壁纸 + 状态栏 + 示例内容。
     * 只有画了背景，遮罩的颜色和浓度才有参照物，否则在纯色底上看不出差别。
     */
    private fun drawMockScreen(canvas: Canvas, sw: Float, sh: Float) {
        if (sw <= 1f || sh <= 1f) return
        if (mockShader == null || mockW != sw.toInt() || mockH != sh.toInt()) {
            mockShader = LinearGradient(
                0f, 0f, sw, sh,
                intArrayOf(0xFF1B2635.toInt(), 0xFF121A26.toInt(), 0xFF080B11.toInt()),
                floatArrayOf(0f, 0.55f, 1f),
                Shader.TileMode.CLAMP,
            )
            mockW = sw.toInt()
            mockH = sh.toInt()
        }
        fillPaint.shader = mockShader
        fillPaint.color = 0xFF000000.toInt()
        canvas.drawRect(0f, 0f, sw, sh, fillPaint)
        fillPaint.shader = null

        // 状态栏：时间和右侧信号/电量，比例按屏幕高度算，缩略图和真机观感一致
        val t = sh * 0.021f
        mockPaint.textSize = t
        mockPaint.color = 0xE8FFFFFF.toInt()
        mockPaint.typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        val baseline = sh * 0.038f
        canvas.drawText("9:41", sw * 0.055f, baseline, mockPaint)

        mockPaint.typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL)
        mockPaint.color = 0xB3FFFFFF.toInt()
        mockPaint.textSize = t * 0.72f
        canvas.drawText("5G", sw * 0.80f, baseline, mockPaint)

        // 电量胶囊 + 信号柱
        val pw = sw * 0.040f
        val ph = sh * 0.013f
        val px = sw * 0.895f
        val py = baseline - ph
        fillPaint.color = 0x80FFFFFF.toInt()
        canvas.drawRoundRect(px, py, px + pw, py + ph, ph * 0.35f, ph * 0.35f, fillPaint)
        fillPaint.color = 0xE8FFFFFF.toInt()
        val lvl = 0.66f
        canvas.drawRoundRect(
            px + ph * 0.25f, py + ph * 0.22f,
            px + ph * 0.25f + (pw - ph * 0.5f) * lvl, py + ph * 0.78f,
            ph * 0.2f, ph * 0.2f, fillPaint,
        )
        for (i in 0..3) {
            val bh = t * (0.35f + i * 0.28f)
            val bx = sw * 0.845f + i * t * 0.55f
            fillPaint.color = 0xC0FFFFFF.toInt()
            canvas.drawRect(bx, baseline - bh - t * 0.12f, bx + t * 0.30f, baseline - t * 0.12f, fillPaint)
        }

        // 示例内容：标题 + 两张卡片，作为"周边屏幕"的参照
        mockPaint.textSize = t * 0.95f
        mockPaint.color = 0xD9FFFFFF.toInt()
        mockPaint.typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        canvas.drawText("示例应用", sw * 0.055f, sh * 0.105f, mockPaint)

        fillPaint.color = 0x3DFFFFFF.toInt()
        val cl = sw * 0.055f
        val cr = sw * 0.945f
        canvas.drawRoundRect(cl, sh * 0.125f, cr, sh * 0.215f, sh * 0.012f, sh * 0.012f, fillPaint)
        canvas.drawRoundRect(cl, sh * 0.235f, cr, sh * 0.300f, sh * 0.012f, sh * 0.012f, fillPaint)

        mockPaint.color = 0x99FFFFFF.toInt()
        mockPaint.typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL)
        mockPaint.textSize = t * 0.8f
        canvas.drawText("这块区域用来对比遮罩与周边屏幕的色差", cl + sw * 0.03f, sh * 0.172f, mockPaint)
    }

    /**
     * 当前真正生效的遮罩色与不透明度。
     * 统一走 [MaskConfig.effectiveColor] / [MaskConfig.effectiveAlpha]，
     * 保证对比条的读数、UI 里显示的数值、实际画出来的颜色三者是同一份。
     */
    /**
     * 预览覆盖：拖动 S 滑杆时临时替换颜色 / α，让**顶部实际投影**跟着变，
     * 松手清掉恢复。只影响这一层的绘制，不写配置、不改常驻遮罩。
     * （1.19.48 起 S 同时调计算色 C_render 与计算 α_render，所以两者都可被预览覆盖。）
     */
    var previewAlpha: Float = Float.NaN
        set(value) {
            field = value
            invalidate()
        }

    private var previewColor: Int = 0
    private var previewColorSet: Boolean = false
    fun setPreviewColor(c: Int) {
        previewColor = c
        previewColorSet = true
        invalidate()
    }
    fun clearPreviewColor() {
        previewColorSet = false
        invalidate()
    }

    private fun effectiveColor(cfg: MaskConfig): Int =
        if (previewColorSet) previewColor else cfg.effectiveColor(brightnessFactor)

    private fun effectiveAlpha(cfg: MaskConfig): Float =
        if (previewAlpha.isFinite()) previewAlpha else cfg.effectiveAlpha(brightnessFactor)

    /** 每帧只反解一次 S：同时拿到生效颜色与 α，避免同一帧跑两遍 autoGauge / 曲线采样 */
    private fun effectivePair(cfg: MaskConfig): Pair<Int, Float> {
        if (previewColorSet && previewAlpha.isFinite()) return Pair(previewColor, previewAlpha)
        val p = cfg.effectiveColorAndAlpha(brightnessFactor)
        return Pair(
            if (previewColorSet) previewColor else p.first,
            if (previewAlpha.isFinite()) previewAlpha else p.second,
        )
    }

    /** 供子类/模块复用：直接在"屏幕坐标系"里画遮罩 */
    protected fun drawMask(canvas: Canvas, cfg: MaskConfig) {
        val base = cfg.rect(rectBase)
        if (base.width() <= 0.05f || base.height() <= 0.05f) return
        if (base.right <= base.left || base.bottom <= base.top) return

        val pair = effectivePair(cfg)
        val color = pair.first
        val a = pair.second

        if (a <= 0.0035f) return
        val feather = cfg.feather.coerceIn(0f, 400f)
        val rotated = abs(cfg.rotation) > 0.01f

        if (rotated) {
            canvas.save()
            canvas.rotate(cfg.rotation, cfg.centerX, cfg.centerY)
        }

        if (feather < 0.05f) {
            fillShape(canvas, cfg, base, 0f, color, a)
        } else {
            val sIn: Float
            val sOut: Float
            when (cfg.featherMode) {
                FEATHER_INNER -> {
                    sIn = -feather; sOut = 0f
                }

                FEATHER_BOTH -> {
                    sIn = -feather; sOut = feather
                }

                else -> {
                    sIn = 0f; sOut = feather
                }
            }
            val span = sOut - sIn
            val steps = (feather * 1.2f).toInt().coerceIn(10, 96)
            for (k in 0 until steps) {
                // 归一化位置 q：0 = 最内（满 alpha），1 = 最外（零 alpha）
                val q0 = k.toFloat() / steps
                val q1 = (k + 1f) / steps
                val s0 = sIn + span * q0
                val s1 = sIn + span * q1
                val bandQ = (q0 + q1) / 2f
                val bandAlpha = a * (1f - bandQ)
                if (bandAlpha <= 0.0025f) continue
                ringLayer(canvas, cfg, base, s0, s1, color, bandAlpha)
            }
            // 内核
            fillShape(canvas, cfg, base, sIn, color, a)
        }

        if (rotated) canvas.restore()
    }

    private fun rectAt(base: RectF, out: RectF, grow: Float) {
        out.set(base)
        out.inset(-grow, -grow)
    }

    private fun fillShape(canvas: Canvas, cfg: MaskConfig, base: RectF, grow: Float, color: Int, alpha: Float) {
        rectAt(base, rectOuter, grow)
        if (rectOuter.width() <= 0.05f || rectOuter.height() <= 0.05f) return
        shapePath.reset()
        appendShape(shapePath, cfg, rectOuter, grow)
        fillPaint.color = withAlpha(color, alpha)
        canvas.drawPath(shapePath, fillPaint)
    }

    /** 画一条羽化环带：外圈 - 内圈（EVEN_ODD 挖空），保证每个像素只被覆盖一次 */
    private fun ringLayer(
        canvas: Canvas,
        cfg: MaskConfig,
        base: RectF,
        s0: Float,
        s1: Float,
        color: Int,
        alpha: Float,
    ) {
        val gOut = max(s0, s1)
        val gIn = min(s0, s1)
        rectAt(base, rectOuter, gOut)
        rectAt(base, rectInner, gIn)
        if (rectOuter.width() <= 0.05f || rectOuter.height() <= 0.05f) return

        pathTmp.reset()
        pathTmp.fillType = Path.FillType.WINDING
        appendShape(pathTmp, cfg, rectOuter, gOut)
        if (rectInner.width() > 0.05f && rectInner.height() > 0.05f) {
            appendShape(pathTmp, cfg, rectInner, gIn)
            pathTmp.fillType = Path.FillType.EVEN_ODD
        }
        fillPaint.color = withAlpha(color, alpha)
        canvas.drawPath(pathTmp, fillPaint)
    }

    private fun appendShape(path: Path, cfg: MaskConfig, r: RectF, grow: Float) {
        when (cfg.shape) {
            SHAPE_RECT -> path.addRect(r, Path.Direction.CW)
            SHAPE_ROUND_RECT -> {
                val rad = max(0f, cfg.cornerRadius + max(0f, grow))
                val maxRad = min(r.width(), r.height()) / 2f
                val rr = min(rad, maxRad)
                path.addRoundRect(r, rr, rr, Path.Direction.CW)
            }

            else -> path.addOval(r, Path.Direction.CW)
        }
    }

    private fun withAlpha(color: Int, alpha: Float): Int {
        // 必须四舍五入：1.4% → 3.57，截断会得到 3（=1.176%），白底红通道少压 0.57 码。
        // 这是唯一一处把 α 写进像素的地方，口径错了后面所有公式都白算。
        val a = (alpha * 255f).roundToInt().coerceIn(0, 255)
        return (a shl 24) or (color and 0x00FFFFFF)
    }

    // ------------------------------------------------------------------
    // 辅助线
    // ------------------------------------------------------------------

    private fun drawGuideGeometry(canvas: Canvas, cfg: MaskConfig, sw: Float, sh: Float) {
        val inv = if (fitScale > 0.01f) 1f / fitScale else 1f
        guidePaint.style = Paint.Style.STROKE
        guidePaint.pathEffect = null
        guidePaint.strokeWidth = 1f * inv

        // 网格：100px 细线，500px 亮线
        var x = 0f
        while (x <= sw) {
            val major = (x % 500f).let { it < 0.5f || it > 499.5f }
            guidePaint.color = if (major) 0x382F6FED else 0x172F6FED
            guidePaint.strokeWidth = (if (major) 1.2f else 1f) * inv
            canvas.drawLine(x, 0f, x, sh, guidePaint)
            x += 100f
        }
        var y = 0f
        while (y <= sh) {
            val major = (y % 500f).let { it < 0.5f || it > 499.5f }
            guidePaint.color = if (major) 0x382F6FED else 0x172F6FED
            guidePaint.strokeWidth = (if (major) 1.2f else 1f) * inv
            canvas.drawLine(0f, y, sw, y, guidePaint)
            y += 100f
        }

        // 屏幕中线
        guidePaint.color = 0x66FF6B6B
        guidePaint.strokeWidth = 1.5f * inv
        guidePaint.pathEffect = DashPathEffect(floatArrayOf(8f * inv, 10f * inv), 0f)
        canvas.drawLine(sw / 2f, 0f, sw / 2f, sh, guidePaint)
        canvas.drawLine(0f, sh / 2f, sw, sh / 2f, guidePaint)
        guidePaint.pathEffect = null

        if (!showScreenFrame && cfg.testBackdrop == 0) {
            // 屏幕外框
            guidePaint.color = 0x552F6FED
            guidePaint.strokeWidth = 2f * inv
            canvas.drawRect(0f, 0f, sw, sh, guidePaint)
        }

        // 遮罩包围盒
        val r = cfg.rect(RectF())
        if (r.width() > 0.1f && r.height() > 0.1f) {
            guidePaint.color = 0xFF4C8DFF.toInt()
            guidePaint.strokeWidth = 1.6f * inv
            guidePaint.pathEffect = DashPathEffect(floatArrayOf(6f * inv, 6f * inv), 0f)
            canvas.drawRect(r, guidePaint)
            guidePaint.pathEffect = null

            // 四角手柄
            guidePaint.style = Paint.Style.FILL
            guidePaint.color = 0xFF4C8DFF.toInt()
            val hs = 8f * inv
            canvas.drawCircle(r.left, r.top, hs, guidePaint)
            canvas.drawCircle(r.right, r.top, hs, guidePaint)
            canvas.drawCircle(r.left, r.bottom, hs, guidePaint)
            canvas.drawCircle(r.right, r.bottom, hs, guidePaint)
            guidePaint.style = Paint.Style.STROKE

            // 中心点
            guidePaint.color = 0xFFFFD166.toInt()
            guidePaint.strokeWidth = 1.5f * inv
            val cs = 14f * inv
            canvas.drawLine(r.centerX() - cs, r.centerY(), r.centerX() + cs, r.centerY(), guidePaint)
            canvas.drawLine(r.centerX(), r.centerY() - cs, r.centerX(), r.centerY() + cs, guidePaint)
        }
    }

    private fun drawGuideLabels(canvas: Canvas, cfg: MaskConfig) {
        if (fitScale <= 0f) return
        val r = cfg.rect(RectF())
        if (r.width() <= 0.1f) return
        textPaint.textSize = dp(10.5f)
        textPaint.color = 0xFFDCE6F5.toInt()

        val left = r.left * fitScale + fitDx
        val top = r.top * fitScale + fitDy
        val bottom = r.bottom * fitScale + fitDy

        val lines = arrayListOf(
            "中心 ${fmt(cfg.centerX)}, ${fmt(cfg.centerY)}",
            "尺寸 ${fmt(r.width())} x ${fmt(r.height())}",
            "缩放 ${fmt(cfg.scale * 100f)}%  羽化 ${fmt(cfg.feather)}px",
        )
        if (cfg.edgeLeft != 0f || cfg.edgeRight != 0f || cfg.edgeTop != 0f || cfg.edgeBottom != 0f) {
            lines.add(
                "四边 左${fmt(cfg.edgeLeft)} 上${fmt(cfg.edgeTop)} 右${fmt(cfg.edgeRight)} 下${fmt(cfg.edgeBottom)}",
            )
        }

        val pad = dp(6f)
        val lineH = textPaint.textSize * 1.35f
        var boxW = 0f
        for (l in lines) boxW = max(boxW, textPaint.measureText(l))
        boxW += pad * 2
        val boxH = lineH * lines.size + pad * 2

        var bx = left
        var by = bottom + dp(8f)
        if (bx + boxW > width - dp(4f)) bx = width - boxW - dp(4f)
        if (bx < dp(4f)) bx = dp(4f)
        if (by + boxH > height - dp(4f)) by = top - boxH - dp(8f)
        if (by < dp(4f)) by = dp(4f)

        fillPaint.color = 0xE6101620.toInt()
        canvas.drawRoundRect(bx, by, bx + boxW, by + boxH, dp(7f), dp(7f), fillPaint)
        guidePaint.style = Paint.Style.STROKE
        guidePaint.strokeWidth = dp(1f)
        guidePaint.color = 0x554C8DFF
        canvas.drawRoundRect(bx, by, bx + boxW, by + boxH, dp(7f), dp(7f), guidePaint)

        var ty = by + pad + textPaint.textSize
        for (l in lines) {
            canvas.drawText(l, bx + pad, ty, textPaint)
            ty += lineH
        }
    }

    private fun dp(v: Float): Float = v * resources.displayMetrics.density

    private fun fmt(v: Float): String {
        val r = (v * 10f).toInt() / 10f
        return if (abs(r - r.toInt()) < 0.05f) r.toInt().toString() else String.format("%.1f", r)
    }
}
