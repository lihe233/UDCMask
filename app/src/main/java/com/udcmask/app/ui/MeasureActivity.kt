package com.udcmask.app.ui

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.graphics.ImageFormat
import android.media.ImageReader
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.util.Size
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.udcmask.app.MaskState
import com.udcmask.core.MaskConfig
import com.udcmask.core.ScreenLum
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * 相机实测位置。
 *
 * 屏下摄像头的麻烦在于：屏幕上看到的"摄像头区域"往往只是一块色差，边界到底在哪说不准。
 * 但**真开前置相机时，多数机型的屏下区域会直接关掉像素、变成纯黑**——这就是最准的标尺。
 *
 * 所以这里真调前置相机（只预览、不拍照、不存任何画面），让那块黑区露出来，
 * 再让用户用四条 1px 辅助线卡住它：
 *
 *  - 线**不能拖**，选中一条后用下面的 −/+ 按步长走，手指不会盖住黑块、也不会误拖；
 *  - 四线卡好 → 实时算出中心点与宽高 → 一键写回遮罩的位置/大小；
 *  - 文字标签全贴在屏幕左右边缘，用细引线指到线上，绝不压在黑块上。
 *
 * 方向编号与 [DiamondPad] 一致：0=上 1=右 2=下 3=左。
 */
class MeasureActivity : Activity() {

    private lateinit var textureView: TextureView
    private lateinit var overlay: MeasureOverlayView
    private lateinit var rootView: FrameLayout
    /**
     * 盖在相机画面上的一层浅色底。
     *
     * 相机必须真开着——屏下那块屏是**因为模组出流才被驱动关掉像素**，
     * 不开相机它就不黑。但预览画面（用户自己的脸）没必要看，所以用一层浅色
     * 把它盖住。注意必须是**浅色**：黑块本身是纯黑，配黑底就完全看不见边界了。
     */
    private lateinit var coverView: View
    private lateinit var previewToggle: TextView
    /** 测光按钮 + 读数（屏幕实发光强，见 [measureLux]） */
    private lateinit var luxBtn: TextView
    private lateinit var luxResult: TextView
    @Volatile
    private var luxBusy = false
    /** 测光请求序号：超时/取消后作废旧会话的回调，避免污染下一次测光 */
    @Volatile
    private var luxSeq = 0
    @Volatile
    private var luxTimeout: Runnable? = null
    @Volatile
    private var yuvReader: ImageReader? = null
    /** true = 盖住画面（默认）；false = 透出相机实况，用于"盖住后看不见黑块"的机型 */
    private var previewHidden = true
    private lateinit var hint: TextView
    private lateinit var permissionBtn: TextView
    private lateinit var resultText: TextView
    private lateinit var selectedText: TextView
    private lateinit var applyBtn: TextView
    private var minusBtn: TextView? = null
    private var plusBtn: TextView? = null
    private val readouts = arrayOfNulls<TextView>(4)
    private lateinit var pad: DiamondPad

    /**
     * 进页面时的配置快照。
     *
     * 测量期间必须把所有通道的遮罩都关掉——悬浮窗、无障碍层、LSPosed 画在 SystemUI 里的那层
     * 都会盖在相机预览上面，正好把要找的黑块糊住。这里用 enabled=false 统一让位
     * （LSPosed 只认落盘配置 + notifyChange，改内存没用），退出时再按快照恢复。
     */
    private var original: MaskConfig? = null

    /**
     * 拍快照时 MaskState 处于哪个方向。
     *
     * 本页固定竖屏，而配置是**按方向分开存**的（cfg_portrait / cfg_landscape）。
     * 从横屏状态点进来时，屏幕会先转成竖屏，MainActivity 的 onConfigurationChanged
     * 随即把 MaskState 切到竖屏那份配置——但快照可能是在切之前拍的（横屏那份）。
     * 退出时若把横屏快照写回，竖屏那份的颜色/不透明度/羽化会被横屏的设置顶掉。
     */
    private var originalLandscape: Boolean = false

    /** 用户点过「套用」的框；退出时和快照合并，一次性落盘 */
    private var appliedRect: RectF? = null

    private var previewSize: Size? = null
    /** 当前用的相机 id：测光要重新查这台机器的输出尺寸能力 */
    private var cameraId: String? = null
    /** 页面是否仍希望相机打开：closeCamera 后迟到的 openCamera 回调据此自行关闭 */
    @Volatile
    private var cameraWanted = false
    @Volatile
    private var cameraDevice: CameraDevice? = null
    @Volatile
    private var session: CameraCaptureSession? = null
    @Volatile
    private var opening = false

    private val cameraThread = HandlerThread("udc-measure-camera").apply { start() }
    private val cameraHandler = Handler(cameraThread.looper)

    private fun dpx(v: Float): Float = v * resources.displayMetrics.density
    private fun dp(v: Float): Int = (v * resources.displayMetrics.density + 0.5f).toInt()

    /**
     * 本页的步长，独立于「校准 → 几何微调步长」，单位是**物理像素**。
     *
     * 不再跟随 ConfigStore.nudgeStep：那边的步长按屏幕分数走，
     * 而这里的线只落在整像素格上 —— 步长 0.01 等于连按 100 次才动一格，
     * 手感上就是"按了没反应"。卡线要的是"按一下走一格"，所以只留整像素档。
     */
    private var pixelStep = 1f
    private val step: Float get() = pixelStep
    private val stepText: String get() = pixelStep.toInt().toString()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 顺序很重要：必须先把内容视图装上，decor view 才存在。
        // 之前是先 goFullscreen() 再 setContentView，在 Android 11+ 上
        // window.insetsController 会去取 mDecor（此时为 null）直接 NPE，
        // 表现就是「点进去立刻闪退」。现在改成先装视图、再隐藏系统栏。
        try {
            buildUi()
            goFullscreen()
            overlay.post {
                // 异步首帧：这里抛异常不会被上面的 try 接住，单独兜一层，
                // 免得「进页面不崩、过一帧崩」。
                try {
                    // 以当前遮罩的四边作为初值：黑块通常就在现有位置附近，微调几下就到位
                    overlay.setFromRect(MaskState.config.rect(RectF()))
                    overlay.selected = 0
                    refresh()
                } catch (t: Throwable) {
                    android.util.Log.e("UDC-Measure", "首帧刷新失败", t)
                }
            }
            textureView.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) {
                    openCameraIfPossible()
                }

                override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) {
                    applyTransform()
                }

                override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                    closeCamera()
                    return true
                }

                override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
            }
        } catch (t: Throwable) {
            // 任何初始化异常都在本页显示出来，而不是让 App 闪退。
            // 这个页面是纯工具页，出错时把栈顶信息摆在屏幕上比直接崩掉有用得多。
            showStartupFailure(t)
        }
    }

    /** 启动失败兜底：不再做任何可能二次崩溃的初始化，只把原因原样显示出来 */
    private fun showStartupFailure(t: Throwable) {
        android.util.Log.e("UDC-Measure", "取景测量启动失败", t)
        try {
            val tv = TextView(this).apply {
                text = "取景测量启动失败\n\n" + android.util.Log.getStackTraceString(t).take(3000)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                setTextColor(Color.WHITE)
                setBackgroundColor(0xFF14161A.toInt())
                setPadding(dp(14f), dp(44f), dp(14f), dp(14f))
                setTextIsSelectable(true)
            }
            setContentView(tv)
        } catch (_: Throwable) {
        }
    }

    // ------------------------------------------------------------------
    // 全屏：屏幕最上一行就是 y=0，overlay 的坐标才和遮罩配置对得上
    // ------------------------------------------------------------------

    private fun goFullscreen() {
        try {
            window.setBackgroundDrawable(ColorDrawable(Color.BLACK))
            window.statusBarColor = Color.TRANSPARENT
            window.navigationBarColor = Color.TRANSPARENT
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                window.attributes = window.attributes.apply {
                    layoutInDisplayCutoutMode =
                        WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                }
            }
            // insetsController 依赖 decor view；虽然现在是在 setContentView 之后调用，
            // 个别 ROM 在窗口还没 attach 时仍会抛，单独兜一层，绝不让它把页面带走
            var hidden = false
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                try {
                    window.setDecorFitsSystemWindows(false)
                    window.insetsController?.let {
                        it.hide(WindowInsets.Type.systemBars())
                        it.systemBarsBehavior =
                            WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                        hidden = true
                    }
                } catch (_: Throwable) {
                }
            }
            if (!hidden) {
                @Suppress("DEPRECATION")
                window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
                    View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                    View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or
                    View.SYSTEM_UI_FLAG_FULLSCREEN or
                    View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                    View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
            }
        } catch (_: Throwable) {
            // 全屏失败只影响"屏幕最上一行对不对齐"，不该让整个测量页崩掉
        }
    }

    // ------------------------------------------------------------------
    // 界面
    // ------------------------------------------------------------------

    private fun buildUi() {
        rootView = FrameLayout(this).apply { setBackgroundColor(BACKDROP_LIGHT) }
        val root = rootView

        textureView = TextureView(this).apply { isOpaque = true }
        root.addView(textureView, FrameLayout.LayoutParams(-1, -1))

        // 盖住预览画面。相机流不受影响（SurfaceTexture 照常收帧、模组照常出流），
        // 只是用户看不到自己的脸。盖的是浅色，所以那块被关掉像素的黑块反而更显眼。
        coverView = View(this).apply {
            setBackgroundColor(BACKDROP_LIGHT)
            // 不参与点击：下面的 overlay 只画线不接手势，但别让这层白板吃掉事件
            isClickable = false
        }
        root.addView(coverView, FrameLayout.LayoutParams(-1, -1))

        overlay = MeasureOverlayView(this).apply {
            // 默认是浅底模式：线条换深色，否则青色压在浅灰上几乎看不见
            onLightBackdrop = previewHidden
            onChanged = {
                // 已经点过「套用」之后再微调，记录跟着一起走：
                // 免得用户调完忘了再点一次，退出时用的还是旧框
                if (appliedRect != null) {
                    appliedRect = this@MeasureActivity.overlay.currentRect(RectF())
                }
                refresh()
            }
        }
        root.addView(overlay, FrameLayout.LayoutParams(-1, -1))

        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14f), dp(12f), dp(14f), dp(14f))
            background = GradientDrawable().apply {
                setColor(0xF2000000.toInt())
                cornerRadii = floatArrayOf(
                    dpx(18f), dpx(18f), dpx(18f), dpx(18f),
                    0f, 0f, 0f, 0f,
                )
            }
        }
        root.addView(
            panel,
            FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM),
        )

        val title = TextView(this).apply {
            text = "相机实测位置"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setTextColor(Color.WHITE)
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        }
        panel.addView(title, LinearLayout.LayoutParams(-1, -2))

        hint = TextView(this).apply {
            text = "前置相机是真的开着（不拍照、不保存画面），只为让屏下那块屏关像素、变纯黑。\n" +
                "画面已盖住，只留浅灰底 —— 黑块是像素被物理关掉，App 盖不住它。\n" +
                "对准方法：把线往黑块里推。线落到黑块上会变成纯黑、中间断一截；" +
                "断掉/接上的那一格就是边界，比目测对齐准一个数量级。\n" +
                "套用范围取四条线内侧（不含线本身那 1px），并会把羽化归零，保证边缘不超出框。\n" +
                "盖上后反而看不见黑块（少数机型是软件涂黑的），点下面「画面」切回实况。\n" +
                "测量期间常驻遮罩会临时关闭（否则会盖住黑块），退出本页自动恢复。"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setTextColor(0xFFAEB8C7.toInt())
            setLineSpacing(dp(2f).toFloat(), 1f)
        }
        panel.addView(hint, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(5f) })

        // 画面显隐开关。默认盖住；切回实况是给"盖上就看不见黑块"的机型留的退路
        previewToggle = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setTextColor(0xFFE8ECF3.toInt())
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            background = roundRect(0xFF262A32.toInt(), dpx(9f))
            setPadding(dp(12f), dp(7f), dp(12f), dp(7f))
            isClickable = true
            setOnClickListener {
                previewHidden = !previewHidden
                applyPreviewMode()
            }
        }
        // 画面显隐 / 测光 并排：都是"对当前这屏做一件事"，放一行省地方
        val toggleRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        toggleRow.addView(
            previewToggle,
            LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(8f) },
        )
        luxBtn = TextView(this).apply {
            text = "测一次屏幕光"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setTextColor(0xFFE8ECF3.toInt())
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            background = roundRect(0xFF3A2E22.toInt(), dpx(9f))
            setPadding(dp(12f), dp(7f), dp(12f), dp(7f))
            isClickable = true
            setOnClickListener { measureLux() }
        }
        toggleRow.addView(luxBtn, LinearLayout.LayoutParams(-2, -2))
        panel.addView(toggleRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(7f) })

        luxResult = TextView(this).apply {
            text = "可选：让屏下模组读这块屏这一刻实际发了多少光（锁 AE，读整帧中位数）。" +
                "亮度曲线本身**不依赖**它 —— 曲线是按灰阶编码 + 系统亮度算的。\n" +
                "这里只用来交叉验证：同一档亮度测两次、或跟算法算出的剩光比例对一对，" +
                "看看公式和真机差多少。测之前最好把内容铺成纯白，深色画面读数当然也低。"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            setTextColor(0xFF8FA0B5.toInt())
            setLineSpacing(dp(2f).toFloat(), 1f)
        }
        panel.addView(luxResult, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(5f) })

        // 权限没给时单独给一个按钮，别让用户自己去找设置
        permissionBtn = TextView(this).apply {
            text = "授予相机权限"
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setTextColor(Color.WHITE)
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            background = roundRect(C.accent, dpx(10f))
            isClickable = true
            visibility = View.GONE
            setOnClickListener { requestPermissions(arrayOf(Manifest.permission.CAMERA), REQ_CAMERA) }
        }
        panel.addView(
            permissionBtn,
            LinearLayout.LayoutParams(-1, dp(36f)).apply { topMargin = dp(6f) },
        )

        // 四线读数
        val readoutRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val names = arrayOf("上", "右", "下", "左")
        for (i in 0..3) {
            val tv = TextView(this).apply {
                gravity = Gravity.CENTER
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                setTextColor(0xFFD5DBE5.toInt())
                setPadding(dp(1f), dp(5f), dp(1f), dp(5f))
            }
            readoutRow.addView(
                tv,
                LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(3f) },
            )
            tv.tag = names[i]
            readouts[i] = tv
        }
        panel.addView(readoutRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8f) })

        resultText = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setTextColor(Color.WHITE)
            setLineSpacing(dp(2f).toFloat(), 1f)
        }
        panel.addView(resultText, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(4f) })

        // 菱形选线 + 右侧微调
        val midRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        pad = DiamondPad(this).apply {
            cellDp = 44f
            dark = true
            selected = 0
            centerText = "步长\n$stepText"
            labeler = { d -> arrayOf("上边", "右边", "下边", "左边")[d] }
            onDirection = { d ->
                // 这里在 DiamondPad 的 apply 里：直接写 overlay 会被解析成 View.getOverlay()，
                // 必须显式指回 Activity 的那个字段
                this@MeasureActivity.overlay.selected = d
                pad.selected = d
                refresh()
            }
            // 点中心圆循环切步长：0.01 → 0.1 → 0.5 → 1 → 5 → 10，和「校色」页共用同一个设置。
            // 步长档位：只有整像素。线要能被黑块"吃掉"才判得出边界，
            // 而 1px 线只能落在整格上，所以亚像素步长在这里没有物理意义。
            onCenterTap = {
                val steps = floatArrayOf(1f, 2f, 5f, 10f, 20f)
                val idx = steps.indexOfFirst { abs(it - pixelStep) < 0.0001f }
                pixelStep = steps[(idx + 1) % steps.size]
                pad.centerText = "步长\n$stepText"
                minusBtn?.text = "− $stepText"
                plusBtn?.text = "+ $stepText"
            }
        }
        midRow.addView(pad, LinearLayout.LayoutParams(dp(140f), dp(140f)))

        val side = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
        }
        selectedText = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setTextColor(0xFFFFD54F.toInt())
            gravity = Gravity.CENTER
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        }
        side.addView(selectedText, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(4f) })
        val minus = holdButton("− $stepText") { -step }
        val plus = holdButton("+ $stepText") { step }
        minusBtn = minus
        plusBtn = plus
        side.addView(minus, LinearLayout.LayoutParams(dp(78f), dp(42f)).apply { bottomMargin = dp(6f) })
        side.addView(plus, LinearLayout.LayoutParams(dp(78f), dp(42f)))
        midRow.addView(side, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(16f) })

        panel.addView(midRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(2f) })

        // 完成 / 套用
        val actionRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val done = darkButton("完成") { finish() }
        applyBtn = TextView(this).apply {
            text = "套用到遮罩"
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            setTextColor(Color.WHITE)
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            background = roundRect(C.accent, dpx(11f))
            isClickable = true
            setOnClickListener { applyToMask() }
        }
        actionRow.addView(done, LinearLayout.LayoutParams(0, dp(44f), 1f).apply { marginEnd = dp(8f) })
        actionRow.addView(applyBtn, LinearLayout.LayoutParams(0, dp(44f), 1.7f))
        panel.addView(actionRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8f) })

        applyPreviewMode()
        setContentView(root)
    }

    /**
     * 切换「盖住画面 / 透出实况」。
     *
     * 只动三样：浅色盖层的显隐、叠加层的配色、根底色。
     * **相机流一律不动** —— 不管看不看画面，模组都得一直出流，那块屏才会保持物理黑。
     */
    private fun applyPreviewMode() {
        try {
            coverView.visibility = if (previewHidden) View.VISIBLE else View.GONE
            overlay.onLightBackdrop = previewHidden
            // 实况模式下根底要黑：画面到达前有一两帧空白，浅底会闪一下
            rootView.setBackgroundColor(if (previewHidden) BACKDROP_LIGHT else Color.BLACK)
            previewToggle.text =
                if (previewHidden) "画面：已盖住 · 点这里看实况" else "画面：实况 · 点这里盖住"
        } catch (t: Throwable) {
            android.util.Log.e("UDC-Measure", "切换画面显隐失败", t)
        }
    }

    private fun darkButton(label: String, onTap: () -> Unit): TextView = TextView(this).apply {
        text = label
        gravity = Gravity.CENTER
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        setTextColor(0xFFE8ECF3.toInt())
        setTypeface(typeface, android.graphics.Typeface.BOLD)
        background = roundRect(0xFF262A32.toInt(), dpx(11f))
        isClickable = true
        setOnClickListener { onTap() }
    }

    /**
     * ± 按钮：单击走一个步长，按住 0.32s 后每 40ms 连走一步。
     *
     * 黑块通常比默认遮罩大不少，只靠 0.5px 单击要按上百次；按住能快速拉到大致位置，
     * 松手前再用单击补齐，两种精度都在。
     */
    private fun holdButton(label: String, delta: () -> Float): TextView {
        val btn = darkButton(label) { overlay.moveSelected(delta()) }
        val repeater = object : Runnable {
            override fun run() {
                overlay.moveSelected(delta())
                btn.postDelayed(this, 40L)
            }
        }
        btn.setOnTouchListener { v, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> v.postDelayed(repeater, 320L)
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> v.removeCallbacks(repeater)
            }
            false
        }
        return btn
    }

    private fun refresh() {
        // 一律按整像素报：线只落在整格上，读数要是还带小数，就会出现
        // "写着 100.3、线明显在 100"的对不上，用户会以为自己没对准。
        // 读数统一报「实际套用边界」（线内 1px），与中心/宽高和最终写入配置的几何同源
        val inner = overlay.currentRect(RectF())
        val v = arrayOf(inner.top, inner.right, inner.bottom, inner.left)
        val labels = arrayOf("上", "右", "下", "左")
        for (i in 0..3) {
            val tv = readouts[i] ?: continue
            tv.text = "${labels[i]}\n${Math.round(v[i])}"
            val active = i == overlay.selected
            tv.setTextColor(if (active) 0xFF1A1A1A.toInt() else 0xFFD5DBE5.toInt())
            tv.background = if (active) roundRect(0xFFFFD54F.toInt(), dpx(7f)) else null
        }
        pad.selected = overlay.selected
        selectedText.text = arrayOf("上边  ", "右边  ", "下边  ", "左边  ")[overlay.selected.coerceIn(0, 3)] +
            Math.round(overlay.selectedValue()).toString()

        val w = overlay.boxWidth
        val h = overlay.boxHeight
        val dens = resources.displayMetrics.density
        resultText.text = "中心 (${Math.round(overlay.centerX)}, ${Math.round(overlay.centerY)}) · " +
            "宽 ${Math.round(w)} × 高 ${Math.round(h)} px\n" +
            "≈ ${fmt(w / dens, 1)} × ${fmt(h / dens, 1)} dp · 占屏宽 " +
            String.format("%.1f%%", w / resources.displayMetrics.widthPixels * 100f)
    }

    // ------------------------------------------------------------------
    // 套用
    // ------------------------------------------------------------------

    private fun applyToMask() {
        val r = overlay.currentRect(RectF())
        if (r.width() < 2f || r.height() < 2f) {
            Toast.makeText(this, "框太小了，先把四条线拉开", Toast.LENGTH_SHORT).show()
            return
        }
        // 只记录，不立刻写配置：现在遮罩是临时关闭的，写进去也看不见；
        // 退出本页时和快照合并、一次性落盘，避免把 enabled=false 也存进去
        appliedRect = RectF(r)
        applyBtn.text = "已记录 ✓ 退出生效"
        Toast.makeText(
            this,
            "已记录：中心 (${fmt(r.centerX(), 1)}, ${fmt(r.centerY(), 1)}) · " +
                "${fmt(r.width(), 1)} × ${fmt(r.height(), 1)} px\n退出本页后遮罩按这个位置生效",
            Toast.LENGTH_LONG,
        ).show()
        // 套用时把羽化归零（否则外羽化会让实际遮罩比线条框大一圈），提示用户一下
        if (original?.feather?.let { it > 0.05f } == true) {
            Toast.makeText(this, "已把原羽化归零以对齐实测边界；需要柔和过渡可回校准页加 1~3px", Toast.LENGTH_SHORT).show()
        }
    }

    // ------------------------------------------------------------------
    // 相机：只预览
    // ------------------------------------------------------------------

    private fun hasCameraPermission(): Boolean =
        checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    private fun openCameraIfPossible() {
        // 整个函数兜一层：它会被 SurfaceTexture 回调和 onResume 两处调用，
        // 其中纹理回调那次没有外层 try，任何异常都会直接闪退
        try {
            if (!hasCameraPermission()) {
                permissionBtn.visibility = View.VISIBLE
                hint.text = "需要相机权限：只有真的打开前置相机，屏下摄像头那块屏才会关像素、变纯黑。"
                hint.setTextColor(0xFFFFB4A9.toInt())
                return
            }
            permissionBtn.visibility = View.GONE
            if (opening || cameraDevice != null) return
            opening = true
            cameraWanted = true
            val mgr = getSystemService(CAMERA_SERVICE) as CameraManager
            val id = mgr.cameraIdList.firstOrNull {
                mgr.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) ==
                    CameraCharacteristics.LENS_FACING_FRONT
            }
            if (id == null) {
                opening = false
                cameraWanted = false
                showError("这台设备没有前置相机，无法用这个方法测量。")
                return
            }
            val chars = mgr.getCameraCharacteristics(id)
            val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            cameraId = id
            previewSize = pickPreviewSize(map?.getOutputSizes(SurfaceTexture::class.java))
            mgr.openCamera(id, object : CameraDevice.StateCallback() {
                override fun onOpened(device: CameraDevice) {
                    opening = false
                    // 打开是异步的：等回调期间页面可能已经 onPause/closeCamera，
                    // 迟到的设备必须立刻关掉，否则相机会被已退出页面占住
                    if (!cameraWanted) {
                        try { device.close() } catch (_: Throwable) {
                        }
                        return
                    }
                    cameraDevice = device
                    startPreview(device)
                }

                override fun onDisconnected(device: CameraDevice) {
                    opening = false
                    try { device.close() } catch (_: Throwable) {
                    }
                    if (cameraDevice === device) cameraDevice = null
                    if (cameraWanted) {
                        cameraWanted = false
                        showError("相机被其他应用占用，回来后点「重试」或重新进入本页。")
                    }
                }

                override fun onError(device: CameraDevice, error: Int) {
                    opening = false
                    try { device.close() } catch (_: Throwable) {
                    }
                    if (cameraDevice === device) cameraDevice = null
                    if (cameraWanted) {
                        cameraWanted = false
                        showError("相机打开失败（错误码 $error）。")
                    }
                }
            }, cameraHandler)
        } catch (t: Throwable) {
            opening = false
            cameraWanted = false
            android.util.Log.e("UDC-Measure", "打开相机失败", t)
            try {
                showError("相机打开失败：${t.javaClass.simpleName} ${t.message ?: ""}")
            } catch (_: Throwable) {
            }
        }
    }

    private fun startPreview(device: CameraDevice) {
        if (!cameraWanted) {
            try { device.close() } catch (_: Throwable) {
            }
            if (cameraDevice === device) cameraDevice = null
            return
        }
        val st = textureView.surfaceTexture
        if (st == null) {
            try { device.close() } catch (_: Throwable) {
            }
            if (cameraDevice === device) cameraDevice = null
            showError("相机预览启动失败：取景表面未就绪")
            return
        }
        val sz = previewSize ?: Size(1280, 720)
        st.setDefaultBufferSize(sz.width, sz.height)
        val surface = Surface(st)
        try {
            val request = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                addTarget(surface)
                set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                // 前置多是定焦，个别机型不支持连续对焦：这一项失败不影响预览，
                // 不能因为它把整条预览链路判死
                try {
                    set(
                        CaptureRequest.CONTROL_AF_MODE,
                        CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE,
                    )
                } catch (_: Throwable) {
                }
            }
            device.createCaptureSession(
                listOf(surface),
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(s: CameraCaptureSession) {
                        if (!cameraWanted || cameraDevice !== device) {
                            try { s.close() } catch (_: Throwable) {
                            }
                            return
                        }
                        session = s
                        try {
                            s.setRepeatingRequest(request.build(), null, cameraHandler)
                        } catch (_: Throwable) {
                        }
                        textureView.post { applyTransform() }
                    }

                    override fun onConfigureFailed(s: CameraCaptureSession) {
                        try { s.close() } catch (_: Throwable) {
                        }
                        if (cameraWanted && cameraDevice === device) {
                            cameraWanted = false
                            cameraDevice = null
                            session = null
                            try { device.close() } catch (_: Throwable) {
                            }
                            showError("相机预览启动失败，可能被其他应用占用。")
                        }
                    }
                },
                cameraHandler,
            )
        } catch (t: Throwable) {
            showError("相机预览启动失败：${t.message}")
        }
    }

    // ------------------------------------------------------------------
    // 测光：让屏下模组读「这块屏这一刻到底发了多少光」
    // ------------------------------------------------------------------

    /**
     * 测一次屏幕实际发光强度（[ScreenLum.RelativeLux] 口径的原始读数）。
     *
     * ## 为什么要锁 AE
     *
     * 相机默认自动曝光：屏幕一亮，它立刻把曝光压回去，读数恒定 —— 测出来永远是
     * "一样亮"，等于没测。所以先让 AE 自然收敛 8 帧，拿到收敛后的 ISO 与曝光时间，
     * 再把 `CONTROL_AE_LOCK` 钉死，取一帧。归一化用**当帧**的 `Y/(ISO×曝光秒)`，
     * 这样不同曝光下才可比（相机测光的标准做法）。
     *
     * ## 为什么取中位数而不是均值
     *
     * 相机一出流，屏下那块像素就被驱动关掉了，画面正中是个纯黑块，它会按面积
     * 把均值往下拽；而黑块占画面的比例会随预览分辨率/裁切变化，比例一变，
     * 跨亮度档的比值就不成立了。中位数只要黑块不占一半以上就完全不受影响 ——
     * 正常发光的屏幕占绝大多数，所以直接取中位数，比任何"扣掉黑块"的补丁都稳。
     *
     * ## 为什么采样区不是遮罩那块
     *
     * 遮罩那块正好被关掉了，是黑的。要读的是"周围正常屏幕发了多少光"，
     * 整帧中位数天然落在正常区域，不需要再做区域映射（前置相机的镜像、裁切
     * 各机型都不一样，做区域映射反而引入一堆不可控的偏差）。
     */
    private fun measureLux() {
        if (luxBusy) return
        val dev = cameraDevice
        val st = textureView.surfaceTexture
        val id = cameraId
        if (dev == null || st == null || id == null) {
            Toast.makeText(this, "相机还没就绪，等画面出来再点", Toast.LENGTH_SHORT).show()
            return
        }
        val sz = run {
            val mgr = getSystemService(CAMERA_SERVICE) as CameraManager
            val map = mgr.getCameraCharacteristics(id)
                .get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            val sizes = map?.getOutputSizes(ImageFormat.YUV_420_888)
            // 只要够算中位数，越小越快；不参与成像质量
            sizes?.filter { it.width >= 320 && it.height >= 240 }
                ?.minByOrNull { it.width.toLong() * it.height }
                ?: sizes?.minByOrNull { it.width.toLong() * it.height }
                ?: Size(320, 240)
        }
        luxBusy = true
        lastIso = Float.NaN
        lastExp = 0L
        val seq = ++luxSeq
        luxBtn.text = "测光中…"
        luxResult.text = "正在锁定曝光…"
        // 正常情况下上一轮 reader 已关闭；若残留占位先关掉，避免 newInstance/回调串帧
        try { yuvReader?.close() } catch (_: Throwable) {
        }
        yuvReader = null
        val reader = try {
            ImageReader.newInstance(sz.width, sz.height, ImageFormat.YUV_420_888, 2)
        } catch (t: Throwable) {
            luxBusy = false
            luxResult.text = "测光启动失败：${t.javaClass.simpleName} ${t.message ?: ""}"
            return
        }
        yuvReader = reader
        // 超时兜底：某些 ROM 的 capture 单帧回调会丢，不能把页面卡在"测光中"。
        // 这个 Runnable 跑在 cameraHandler 后台线程上，View 更新必须切回主线程，
        // 否则直接触发 CalledFromWrongThreadException。
        val timeout = Runnable {
            if (!luxBusy || seq != luxSeq) return@Runnable
            luxBusy = false
            runOnUiThread {
                if (seq != luxSeq) return@runOnUiThread
                luxBtn.text = "测一次屏幕光"
                luxResult.text = "测光超时：相机没有回帧（这个机型可能不支持单帧抓取）"
                restorePreview()
            }
        }
        luxTimeout = timeout
        cameraHandler.postDelayed(timeout, 8000L)

        val previewSurface = Surface(st)
        try {
            session?.stopRepeating()
            session?.close()
        } catch (_: Throwable) {
        }
        session = null

        // 先挂监听再建会话：会话配置是异步的，设备快时第一帧可能在监听挂上之前就送到
        reader.setOnImageAvailableListener({ r ->
            if (seq != luxSeq) {
                try {
                    r.acquireLatestImage()?.close()
                } catch (_: Throwable) {
                }
                return@setOnImageAvailableListener
            }
            val img = try {
                r.acquireLatestImage()
            } catch (t: Throwable) {
                null
            } ?: return@setOnImageAvailableListener
            var yMed = Float.NaN
            var yMean = Float.NaN
            try {
                val plane = img.planes[0]
                val buf = plane.buffer
                val data = ByteArray(buf.remaining())
                buf.get(data)
                // YUV_420_888 的 Y plane 可能有 pixelStride > 1（个别机型带行内 padding）
                yMed = ScreenLum.medianY(
                    data, plane.rowStride, img.width, img.height, plane.pixelStride,
                )
                yMean = ScreenLum.meanY(
                    data, plane.rowStride, img.width, img.height, plane.pixelStride,
                )
            } catch (t: Throwable) {
                android.util.Log.e("UDC-Measure", "读取 YUV 失败", t)
            } finally {
                try {
                    img.close()
                } catch (_: Throwable) {
                }
            }
            cameraHandler.removeCallbacks(timeout)
            if (luxTimeout === timeout) luxTimeout = null
            val b = MaskState.brightnessNow()
            val reading = ScreenLum.Reading(
                y = yMed,
                iso = lastIso,
                exposureNs = lastExp,
                // 采样的是屏幕本体，不是某块色块：按"白"折算，量到的就是屏幕能力
                patch = 0xFFFFFFFF.toInt(),
                brightness = b,
            )
            runOnUiThread {
                if (seq == luxSeq) onLuxDone(seq, reading, yMean)
            }
        }, cameraHandler)

        val onFrame = object : CameraCaptureSession.CaptureCallback() {
            private var frames = 0
            private var sent = false

            override fun onCaptureCompleted(
                s: CameraCaptureSession,
                request: CaptureRequest,
                result: TotalCaptureResult,
            ) {
                if (sent || seq != luxSeq) return
                val iso = result.get(CaptureResult.SENSOR_SENSITIVITY)?.toFloat()
                val exp = result.get(CaptureResult.SENSOR_EXPOSURE_TIME)
                if (iso == null || iso <= 0f || exp == null || exp <= 0L) return
                // 等 AE 收敛：前几帧 ISO/曝光还在爬，读出来的不是稳态
                frames++
                if (frames < 8) return
                sent = true
                try {
                    s.stopRepeating()
                    val locked = dev.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                        addTarget(reader.surface)
                        set(CaptureRequest.CONTROL_AE_LOCK, true)
                        // 顺手把这一帧的曝光钉住：个别机型只认手动值，不认 AE_LOCK
                        set(CaptureRequest.SENSOR_SENSITIVITY, iso.toInt().coerceAtLeast(1))
                        set(CaptureRequest.SENSOR_EXPOSURE_TIME, exp)
                    }
                    // 先写当帧参数再提交：回调线程按顺序取用时不会读到上一轮的旧值
                    this@MeasureActivity.lastIso = iso
                    this@MeasureActivity.lastExp = exp
                    s.capture(locked.build(), null, cameraHandler)
                } catch (t: Throwable) {
                    android.util.Log.e("UDC-Measure", "锁定曝光失败", t)
                    onLuxFailed(seq, "锁定曝光失败：${t.message}")
                }
            }
        }

        @Suppress("DEPRECATION")
        try {
            dev.createCaptureSession(
                listOf(previewSurface, reader.surface),
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(s: CameraCaptureSession) {
                        if (!cameraWanted || cameraDevice !== dev || seq != luxSeq) {
                            try { s.close() } catch (_: Throwable) {
                            }
                            return
                        }
                        session = s
                        try {
                            val req = dev.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                                addTarget(previewSurface)
                                set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                            }
                            s.setRepeatingRequest(req.build(), onFrame, cameraHandler)
                        } catch (t: Throwable) {
                            onLuxFailed(seq, "启动测光会话失败：${t.message}")
                        }
                    }

                    override fun onConfigureFailed(s: CameraCaptureSession) {
                        onLuxFailed(seq, "测光会话配置失败，相机可能被别的应用占用")
                    }
                },
                cameraHandler,
            )
        } catch (t: Throwable) {
            onLuxFailed(seq, "测光启动失败：${t.message}")
        }
    }

    /** 当帧相机参数：测光算归一化要用，跨回调传（相机回调线程与 ImageReader 回调需可见） */
    @Volatile
    private var lastIso: Float = Float.NaN
    @Volatile
    private var lastExp: Long = 0L

    private fun onLuxFailed(seq: Int, msg: String) {
        // 相机回调线程可能调用这里；统一回主线程与 onPause/closeCamera 串行，
        // 避免后台线程关闭/重建相机会话与页面退出并发
        runOnUiThread {
            if (!luxBusy || seq != luxSeq) return@runOnUiThread
            luxBusy = false
            luxTimeout?.let { cameraHandler.removeCallbacks(it) }
            luxTimeout = null
            restorePreview()
            if (seq != luxSeq) return@runOnUiThread
            luxBtn.text = "测一次屏幕光"
            luxResult.text = msg
        }
    }

    private fun onLuxDone(seq: Int, r: ScreenLum.Reading, yMean: Float) {
        if (!luxBusy || seq != luxSeq) return
        luxBusy = false
        luxTimeout?.let { cameraHandler.removeCallbacks(it) }
        luxTimeout = null
        restorePreview()
        luxBtn.text = "测一次屏幕光"
        val lux = ScreenLum.relativeLux(r)
        val b = r.brightness
        if (!lux.isFinite()) {
            luxResult.text = "测光无效：${ScreenLum.describe(r)}\n" +
                "屏幕太暗或色块太暗时读不出可靠值，调亮一点再测。"
            return
        }
        // 存成 (系统亮度, 相对照度) 一条，供亮度曲线用
        if (b.isFinite()) {
            val list = MaskState.addLuxReading(b, lux)
            luxResult.text = "系统亮度 ${(b * 100f).toInt()}% · 照度 ${String.format("%.3f", lux)}\n" +
                "Y中位 ${String.format("%.1f", r.y)} / 均值 ${String.format("%.1f", yMean)}" +
                " · ISO ${String.format("%.0f", r.iso)} · ${String.format("%.2f", r.exposureNs / 1e6f)}ms\n" +
                "已记录 ${list.size} 档，去「校色」看亮度曲线"
        } else {
            luxResult.text = "照度 ${String.format("%.3f", lux)}，但读不到系统亮度，没法归到曲线上"
        }
    }

    /** 测完把预览会话恢复成"只预览"，否则画面会冻结在最后一帧 */
    private fun restorePreview() {
        val reader = yuvReader
        yuvReader = null
        try {
            reader?.close()
        } catch (_: Throwable) {
        }
        try {
            session?.close()
        } catch (_: Throwable) {
        }
        session = null
        if (!cameraWanted) return
        val dev = cameraDevice ?: return
        startPreview(dev)
    }

    /** 预览按 center-crop 铺满全屏，不留黑边；画面比例不参与测量，线只认屏幕坐标 */
    private fun applyTransform() {
        val sz = previewSize ?: return
        val vw = textureView.width.toFloat()
        val vh = textureView.height.toFloat()
        if (vw <= 0f || vh <= 0f || sz.width <= 0 || sz.height <= 0) return
        val scale = max(vw / sz.width, vh / sz.height)
        val m = Matrix()
        m.setScale(scale, scale)
        m.postTranslate((vw - sz.width * scale) / 2f, (vh - sz.height * scale) / 2f)
        textureView.setTransform(m)
    }

    private fun pickPreviewSize(sizes: Array<Size>?): Size? {
        if (sizes == null || sizes.isEmpty()) return null
        // 常见尺寸优先，够用就好；预览只是为了看清黑块，不需要 4K
        val prefer = listOf(
            1280 to 720,
            1920 to 1080,
            1440 to 1080,
            1280 to 960,
            960 to 720,
            640 to 480,
        )
        for ((w, h) in prefer) {
            sizes.firstOrNull { it.width == w && it.height == h }?.let { return it }
        }
        return sizes.filter { it.width <= 1920 }.minByOrNull { abs(it.width - 1280) }
            ?: sizes.minByOrNull { it.width * it.height }
    }

    /** 取消进行中的测光：关掉 ImageReader、清掉超时任务并作废旧会话回调 */
    private fun cancelLux() {
        luxSeq++
        luxTimeout?.let { cameraHandler.removeCallbacks(it) }
        luxTimeout = null
        try {
            yuvReader?.close()
        } catch (_: Throwable) {
        }
        yuvReader = null
        if (luxBusy) {
            luxBusy = false
            try {
                if (::luxBtn.isInitialized) luxBtn.text = "测一次屏幕光"
                if (::luxResult.isInitialized) luxResult.text = "测光已取消"
            } catch (_: Throwable) {
            }
        }
    }

    private fun closeCamera() {
        // 先关“希望打开”标志：在途的 openCamera 回调回来后自行关闭，不再占相机
        cameraWanted = false
        cancelLux()
        try {
            session?.stopRepeating()
        } catch (_: Throwable) {
        }
        try {
            session?.close()
        } catch (_: Throwable) {
        }
        session = null
        try {
            cameraDevice?.close()
        } catch (_: Throwable) {
        }
        cameraDevice = null
        opening = false
    }

    /**
     * 提示一行错误。
     *
     * **必须切回主线程**：相机的 StateCallback / CaptureSession 回调都跑在
     * [cameraHandler] 那条后台线程上，直接 `hint.text = ...` 会撞上 ViewRootImpl 的
     * 线程检查（CalledFromWrongThreadException）—— 表现就是"相机被占用"时不弹提示、
     * 而是直接闪退。主线程调用时 runOnUiThread 会原地执行，顺序不变。
     */
    private fun showError(msg: String, keepPermissionButton: Boolean = false) {
        runOnUiThread {
            try {
                hint.text = msg
                hint.setTextColor(0xFFFFB4A9.toInt())
                if (!keepPermissionButton) permissionBtn.visibility = View.GONE
            } catch (_: Throwable) {
            }
        }
    }

    // ------------------------------------------------------------------
    // 生命周期
    // ------------------------------------------------------------------

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQ_CAMERA) return
        if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
            hint.text = "真开前置相机（只预览，不拍照、不保存画面）。屏下区域变黑后，选中一条线，用下面的 −/+ 按步长推到黑块边缘。"
            hint.setTextColor(0xFFAEB8C7.toInt())
            permissionBtn.visibility = View.GONE
            if (textureView.isAvailable) openCameraIfPossible()
        } else {
            // 用 keepPermissionButton：这条提示要留着「再授权一次」的按钮
            showError(
                "没有相机权限就没法让屏下区域变黑，四条线只能靠猜。点上面按钮再授权一次。",
                keepPermissionButton = true,
            )
            permissionBtn.visibility = View.VISIBLE
        }
    }

    override fun onResume() {
        super.onResume()
        // 这里的任何一次异常都会发生在 onCreate 的 try 之外，等于"进页面立刻闪退"，
        // 所以单独兜一层：失败只提示，不让页面被带走
        try {
            if (original == null) {
                original = MaskState.config.copy()
                originalLandscape = MaskState.landscape
            }
            // 先写「正在测量」标记，再把遮罩关掉。顺序反过来的话，
            // 两句之间进程被杀 = 磁盘上留着 enabled=false 却没有标记，
            // 启动时的 repairMeasuringLeftover() 就无从判断，遮罩会整个消失。
            markMeasuring(true)
            // 测量期间让所有通道的遮罩让位：悬浮窗/无障碍层靠 appForeground 也会让，
            // 但 LSPosed 那层只认落盘配置 + notifyChange，所以这里统一走 enabled=false
            MaskState.edit(persist = true) { it.enabled = false }
            if (::textureView.isInitialized && textureView.isAvailable) openCameraIfPossible()
        } catch (t: Throwable) {
            android.util.Log.e("UDC-Measure", "onResume 失败", t)
            if (this::hint.isInitialized) {
                hint.text = "初始化失败：${t.javaClass.simpleName} ${t.message ?: ""}"
                hint.setTextColor(0xFFFFB4A9.toInt())
            } else {
                showStartupFailure(t)
            }
        }
    }

    override fun onPause() {
        // 先关相机再还原遮罩，两步都兜住：任何一步抛异常都不该让"退出测量页"变成闪退，
        // 更不能把遮罩留在 enabled=false 状态（那会看起来像遮罩彻底坏了）
        try {
            closeCamera()
        } catch (t: Throwable) {
            android.util.Log.e("UDC-Measure", "关闭相机失败", t)
        }
        // restoreMask 的 finally 会清空 original，先把快照存一份给失败兜底用
        val fallback = original
        try {
            restoreMask()
        } catch (t: Throwable) {
            android.util.Log.e("UDC-Measure", "还原遮罩失败", t)
            // 还原失败时再试一次最朴素的恢复，避免遮罩一直关着
            try {
                fallback?.let {
                    MaskState.set(it, persist = true)
                    MaskState.flush()
                    markMeasuring(false)
                }
            } catch (_: Throwable) {
            }
        }
        super.onPause()
    }

    /**
     * 退出时一次性还原：以进页面的快照为底，套用过就把几何换掉。
     *
     * 用快照而不是当前 config，是为了不让测量期间任何临时状态（enabled=false、
     * 亮度可用性重算等）混进磁盘配置。
     */
    private fun restoreMask() {
        val o = original ?: return
        val r = appliedRect
        var restoreOk = false
        try {
            // 快照方向和当前方向不一致 = 测量期间屏幕转过（从横屏点进来，本页锁竖屏，
            // 屏幕会先转成竖屏，MaskState 随之切到竖屏那份配置）。
            // 那份快照的几何属于另一个方向，套回当前方向就是错位；颜色/不透明度/羽化
            // 同样是分方向存的，也不该被另一个方向的值顶掉。这种情况下以「当前方向的
            // 配置」为底，只继承开关状态，再叠上这次量到的框。
            val sameDir = originalLandscape == MaskState.landscape
            val base = (if (sameDir) o else MaskState.config.copy()).copy(enabled = o.enabled)
            val restored = if (r == null) {
                base
            } else {
                base.copy(
                    centerX = r.centerX(),
                    centerY = r.centerY(),
                    width = r.width(),
                    height = r.height(),
                    edgeLeft = 0f,
                    edgeRight = 0f,
                    edgeTop = 0f,
                    edgeBottom = 0f,
                    scale = 1f,
                    rotation = 0f,
                    // 向外羽化会把遮罩再多画出去一圈（看起来比框大 1~几 px）；
                    // 取景测量求的是贴合黑块的精确边界，所以套用时把羽化归零，
                    // 需要柔和过渡再回「校准 → 边缘羽化」加 1~3px。
                    feather = 0f,
                )
            }
            MaskState.set(restored, persist = true)
            // set() 是 260ms 防抖落盘；这里必须立刻写真，否则「退出测量页 → 马上被系统
            // 杀掉」这一段里磁盘上还是 enabled=false，而标记文件已经删了，
            // 下次启动就成了"遮罩莫名其妙没了"。
            MaskState.flush()
            restoreOk = true
        } finally {
            // 无论成功与否都要清掉快照，否则下次进页面 original != null，
            // 会跳过重新快照，把"测量时关掉的遮罩"当成用户原本的状态还原回去
            original = null
            appliedRect = null
            // 还原失败时保留 measuring 标记：进程若在之后被杀，下次启动还能据此修回 enabled
            if (restoreOk) markMeasuring(false)
        }
    }

    /**
     * 落盘标记：「现在正在测量，遮罩是被我临时关掉的」。
     *
     * 测量期间为了看清黑块必须把遮罩关掉，而 LSPosed 那层只认落盘配置，
     * 所以这个 `enabled=false` 是**真的写进磁盘**的。正常退出时 onPause 会用快照还原，
     * 但如果进程在测量页被系统杀掉（内存回收、从最近任务划掉），onPause 不一定执行，
     * 磁盘上就留下一个 `enabled=false`——下次打开 App 遮罩直接没了，看起来像坏了。
     *
     * 所以进页面写这个标记、离开就删；[com.udcmask.app.App] 启动时如果发现标记还在，
     * 说明上次没收尾，直接把遮罩恢复成启用。
     */
    private fun markMeasuring(on: Boolean) {
        try {
            val f = java.io.File(filesDir, MEASURING_FLAG)
            if (on) f.writeText("1") else f.delete()
        } catch (_: Throwable) {
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        closeCamera()
        cameraThread.quitSafely()
    }

    private fun fmt(v: Float, decimals: Int): String =
        if (decimals <= 0) v.toInt().toString() else String.format("%.${decimals}f", v)

    companion object {
        const val REQ_CAMERA = 71

        /** 测量期间关遮罩的落盘标记，见 [markMeasuring] */
        const val MEASURING_FLAG = "measuring.flag"

        /**
         * 盖住画面时铺的底色。
         *
         * 必须是浅色：屏下区域是**像素被物理关掉**，App 画什么都盖不住它，
         * 所以那块永远是纯黑。底色跟着用黑的话，黑块和底同色，边界就"消失"了 ——
         * 这正是这个页面存在的唯一目的被抹掉。
         *
         * 取值是带一丝冷调的浅灰（B 略高于 R，灰而不脏）：比纯白低一档，
         * 长时间盯着不刺眼；与纯黑的对比仍有 18:1 上下，远超"看得清"所需。
         * 上浅下深（这块 + 底部深色面板）也刚好形成层次。
         */
        val BACKDROP_LIGHT = 0xFFF0F2F5.toInt()
    }
}
