package com.udcmask.app.ui

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.RectF
import android.graphics.drawable.ColorDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.udcmask.app.BrightnessProbe
import com.udcmask.app.ConfigStore
import com.udcmask.app.DeviceEnv
import com.udcmask.app.MaskState
import com.udcmask.core.MaskConfig
import com.udcmask.core.Presets
import kotlin.math.max

class MainActivity : Activity() {

    private companion object {
        const val REQ_EXPORT_BACKUP = 301
        const val REQ_IMPORT_BACKUP = 302
        const val MAX_BACKUP_BYTES = 4 * 1024 * 1024
    }

    private val refreshers = ArrayList<() -> Unit>()
    private lateinit var contentHost: FrameLayout
    /** 壳层容器：主界面 + 可选的首次引导遮罩层叠放在这里 */
    private lateinit var shellContainer: FrameLayout
    private var onboarding: OnboardingScreen? = null
    private lateinit var tabViews: List<TextView>
    private lateinit var statusDot: View
    private lateinit var statusText: TextView
    private var pageIndex = -1

    /**
     * 真机摄像头位置实况层。
     *
     * 它就是窗口最顶上那一条（屏幕 y=0 起、1:1、不缩放），遮罩画在这上面 = 遮罩直接
     * 出现在手机真实的摄像头位置上，而不是页面里另找一个地方"模拟"一块出来。
     */
    private lateinit var liveStrip: CameraPreview
    private lateinit var stripStatus: TextView
    private var stripHeightPx = 0

    private val uiHandler = Handler(Looper.getMainLooper())
    private var refreshPending = false
    private val refreshTask = Runnable {
        refreshPending = false
        refreshAll()
    }

    /**
     * 亮度 / 底色读数的高频轮询（只刷文字，不重画投影）。
     *
     * 系统亮度 observer 只在 Settings.System.SCREEN_BRIGHTNESS 被写时触发；自动亮度
     * 下不少 ROM 直接写背光寄存器、不更新这个键，observer 就不来，读数会卡在打开那一刻。
     * 这里每 250ms 把注册的读数回调重算一次（现读 currentBrightness / sceneColor），
     * 保证 S 补偿值始终跟随真实亮度与底色，而不是只在打开时采样一次。
     * 只在前台页面活着时跑，onPause 停、切页清空，开销可忽略。
     */
    private val liveTickers = ArrayList<() -> Unit>()
    private val liveTickTask = object : Runnable {
        override fun run() {
            for (f in liveTickers.toList()) {
                try { f() } catch (t: Throwable) {}
            }
            // 顶栏状态（含 LSPosed 心跳是否还在、服务是否断开）跟着轮询刷新
            try { updateStatus() } catch (t: Throwable) {}
            uiHandler.postDelayed(this, 250L)
        }
    }
    fun registerLiveTicker(f: () -> Unit) { liveTickers.add(f) }

    // 拖动遮罩时配置会以 60fps 变化：遮罩本体每帧都跟着重画，界面读数节流到 ~60ms 一次
    private var lastChannel = MaskState.channel
    /** 延迟刷新/重建的句柄：切页或销毁时要能撤掉，不能对已移除的页面动手 */
    private var pendingRefresh: Runnable? = null
    private var pendingRecreate: Runnable? = null

    /** 系统亮度监听：三维拟合模式下亮度一变就重新解 (颜色, α) */
    private var brightnessObserver: android.database.ContentObserver? = null

    private val listener: (MaskConfig) -> Unit = {
        // 通道变了（启用 / 停止 / 被系统清权限后退回）：运行页的路线卡片是按旧状态
        // 画的一次性快照，不重建会出现"卡片写着已启用、顶栏却写着已关闭"的矛盾。
        // 只在主线程排一次重建，重建后 lastChannel 已同步，不会反复触发。
        if (MaskState.channel != lastChannel) {
            lastChannel = MaskState.channel
            if (pageIndex == 2) {
                uiHandler.post {
                    if (!isFinishing && !isDestroyed && pageIndex == 2) recreateCurrentPage()
                }
            }
        }
        // ① 遮罩本体：配置一变立刻重画顶部那一条，不等下面的节流
        if (Looper.myLooper() == Looper.getMainLooper()) {
            syncStripConfig()
        } else {
            uiHandler.post { if (!isFinishing && !isDestroyed) syncStripConfig() }
        }
        // ② 界面读数 / 按钮态：节流（而不是"每次变化都把计时重置"）
        //    原来用 removeCallbacks + postDelayed，拖动这种连续事件会把刷新无限推迟，
        //    手指不抬起来读数就一直不更新。
        if (!refreshPending) {
            refreshPending = true
            uiHandler.postDelayed(refreshTask, 60)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        goEdgeToEdge()
        buildShell()
        // 首次启动：先把引导页挂上去，再建主页。
        // 顺序很重要：主界面建页时会自动拉起「实时投影」并把测试底色设成灰，
        // 引导页期间这样做会让悬浮层/底色在引导页上铺满整屏（清除数据后必现灰屏）。
        if (!ConfigStore.onboardingDone()) showOnboarding()
        selectPage(0)
        // 第一帧的兜底：个别 ROM 上窗口第一帧的可见区域尺寸还算不出来，
        // 首绘会落空；布局稳定后强制再同步/重画一次，避免"进 App 顶部是空白，
        // 非要改一下配置（比如点个预设）才显示"。
        liveStrip.post { syncStripConfig() }
        // 引导页会自带通知权限引导，避免两个系统弹窗叠在一起
        if (onboarding == null) requestNotificationPermissionIfNeeded()
        // 上次如果崩过，把栈摆出来：否则用户只能描述"点一下就闪退"，没法定位
        uiHandler.post { if (!isFinishing && !isDestroyed) showLastCrashIfAny() }
    }

    /** 打开首次引导页（首次启动自动调用；「更多」页可手动重新打开） */
    fun showOnboarding() {
        if (onboarding != null || !::shellContainer.isInitialized) return
        val ov = OnboardingScreen(
            this,
            onFinish = { closeOnboarding(goRun = true) },
            onSkip = { closeOnboarding(goRun = false) },
        )
        onboarding = ov
        shellContainer.addView(
            ov,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ),
        )
    }

    private fun closeOnboarding(goRun: Boolean) {
        val ov = onboarding ?: return
        onboarding = null
        shellContainer.removeView(ov)
        if (goRun) {
            selectPage(2)
        } else {
            // 跳过引导后落在校色页：补上该页本来就会有的实时投影与对照底色
            if (pageIndex == 0 || pageIndex == 1) {
                ensureLivePreview()
                MaskState.autoBackdropOn()
            }
            refreshAll()
        }
        updateStatus()
    }

    /** 读取上次崩溃栈并展示（可长按全选复制），展示后立刻删除，不会每次启动都弹 */
    private fun showLastCrashIfAny() {
        try {
            val f = java.io.File(filesDir, com.udcmask.app.App.CRASH_FILE)
            if (!f.exists()) return
            val text = try {
                f.readText()
            } catch (_: Throwable) {
                ""
            }
            try {
                f.delete()
            } catch (_: Throwable) {
            }
            if (text.isBlank()) return
            val pad = (12 * resources.displayMetrics.density).toInt()
            val tv = TextView(this).apply {
                this.text = text.take(6000)
                setTextIsSelectable(true)
                setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 10.5f)
                setTextColor(0xFF20242B.toInt())
                typeface = android.graphics.Typeface.MONOSPACE
                setPadding(pad, pad, pad, pad)
            }
            val sv = ScrollView(this).apply { addView(tv) }
            android.app.AlertDialog.Builder(this)
                .setTitle("上次打开时崩溃了")
                .setMessage("下面这段就是原因，长按可以全选复制发给我：")
                .setView(sv)
                .setPositiveButton("知道了", null)
                .show()
        } catch (_: Throwable) {
            // 崩溃提示本身绝不能再制造一次崩溃
        }
    }

    /**
     * 让窗口内容顶上屏幕最上一行（钻进状态栏区域）。
     *
     * 屏下摄像头就在状态栏那一条里，窗口如果从状态栏下面才开始，我们画的遮罩就会
     * 整体下移一个状态栏的高度 —— 那就又不是"真机位置"了。所以这里铺满整屏，
     * 实测坐标 1:1 对上真实像素。
     */
    private fun goEdgeToEdge() {
        try {
            window.setBackgroundDrawable(ColorDrawable(C.window))
            window.statusBarColor = Color.TRANSPARENT
            window.navigationBarColor = C.window
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                window.attributes = window.attributes.apply {
                    layoutInDisplayCutoutMode =
                        android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                }
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                window.setDecorFitsSystemWindows(false)
            } else {
                @Suppress("DEPRECATION")
                window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
                    View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
            }
        } catch (t: Throwable) {
            try {
                window.statusBarColor = C.window
                window.navigationBarColor = C.window
            } catch (_: Throwable) {
            }
        }
    }

    override fun onResume() {
        super.onResume()
        MaskState.addListener(listener)
        // 亮度/底色读数轮询：启动时先摘掉旧回调，避免多份叠加
        uiHandler.removeCallbacks(liveTickTask)
        uiHandler.post(liveTickTask)
        // 回到界面刷新一次亮度可用性：读不到时双曲线里的亮度组要整组降级置灰
        MaskState.brightnessAvailable()
        brightnessObserver = BrightnessProbe.start(this) { b ->
            if (::liveStrip.isInitialized) liveStrip.brightnessFactor = b
            // 只有「三维拟合」会跟亮度走；固定解 / 等价反推刻意不动用户调好的值
            MaskState.onBrightnessChanged()
        }
        MaskState.setAppForeground(true)
        // 通道是"上次选的"，服务不一定还活着（被系统杀掉 / 刚重装 APK）：
        // 回到界面就补一次，否则会出现"设置里写着服务通道，屏幕上却什么都没有"。
        // 只有 A/B 需要前台服务；LSPosed 由 SystemUI 自己挂载，不拉起服务（避免多余通知/闹钟）。
        if ((MaskState.channel == MaskState.CHANNEL_SERVICE ||
                MaskState.channel == MaskState.CHANNEL_ACCESSIBILITY) &&
            MaskState.config.enabled &&
            !com.udcmask.app.service.MaskService.running
        ) {
            com.udcmask.app.service.MaskService.start(this)
        }
        // 从系统设置页授权回来时，自动把实时投影接上；
        // 对照底色在 onPause 里收掉了，回来要补上，否则页面顶部又变成一片黑。
        // 引导页在前台时只刷新它的授权状态，不铺对照底色/临时投影（避免盖在引导页后干扰）。
        if (onboarding != null) {
            onboarding?.refreshStatuses()
        } else if (pageIndex == 0 || pageIndex == 1) {
            MaskState.autoBackdropOn()
            ensureLivePreview()
        }
        // 权限刚在系统设置里改过：清掉自启动缓存，回来重建一次状态
        com.udcmask.app.priv.Priv.clearAutoStartCache()
        // 「运行」页的状态是构建时算的：权限可能刚在系统设置里改过，回来重建一次
        if (pageIndex == 2) recreateCurrentPage()
        updateStatus()
        refreshAll()
        // 从后台回来时窗口可能被系统重建过一层，补一次重绘（同上，只影响首帧空白）
        if (::liveStrip.isInitialized) liveStrip.post { syncStripConfig() }
    }

    override fun onPause() {
        BrightnessProbe.stop(this, brightnessObserver)
        brightnessObserver = null
        uiHandler.removeCallbacks(refreshTask)
        uiHandler.removeCallbacks(liveTickTask)
        refreshPending = false
        pendingRefresh?.let { if (::contentHost.isInitialized) contentHost.removeCallbacks(it) }
        pendingRefresh = null
        pendingRecreate?.let { if (::contentHost.isInitialized) contentHost.removeCallbacks(it) }
        pendingRecreate = null
        MaskState.removeListener(listener)
        // 拖动亮度 S 时只在顶部实况上做了临时覆盖：离开页面必须清掉，否则回来仍是预览色
        if (::liveStrip.isInitialized) clearStripPreview()
        // 全屏校准是临时工具态：离开 App 必须退出。calibration 残留时 temporarilySuppressed()
        // 会一直是 false（App 前台也不让位），悬浮层就会整屏铺着测试底色留在所有界面上。
        if (MaskState.calibration) MaskState.setCalibration(false)
        MaskState.setAppForeground(false)
        // 预览是临时起的：离开页面就撤掉，避免用户以为"关掉了其实还在画"
        if (previewOwned) stopLivePreview()
        // 对照底色也是调试用的：离开 App 就收掉，别让它一直盖在状态栏上
        MaskState.autoBackdropOff()
        // 刚调完颜色就切走时，别让 260ms 的防抖还没落盘——否则回来一看颜色又变回去了
        MaskState.flush()
        super.onPause()
    }

    override fun onDestroy() {
        pendingRefresh?.let { if (::contentHost.isInitialized) contentHost.removeCallbacks(it) }
        pendingRecreate?.let { if (::contentHost.isInitialized) contentHost.removeCallbacks(it) }
        pendingRefresh = null
        pendingRecreate = null
        stopLivePreview()
        // 旧页面日志 View 不再被异步回调引用，允许 Activity 正常回收
        Pages.LogStore.view = null
        super.onDestroy()
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        MaskState.reloadForCurrentRotation()
        // 必须重建页面，不能只 selectPage(pageIndex)：
        // selectPage 在「索引没变」时是早退分支，只跑一遍 refreshAll，
        // 而页面里有一批**构建时**捕获的量（最典型是 calibrate() 里的 size.x）——
        // 转屏后点「水平居中」仍然按竖屏宽度算，遮罩会被挪到半个屏幕的位置。
        // recreateCurrentPage() 会把 pageIndex 置 -1 再重建，拿到的是新方向的值。
        recreateCurrentPage()
    }

    // ------------------------------------------------------------------

    private fun buildShell() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(C.window)
        }

        // ① 真机摄像头位置（屏幕最顶端，1:1）
        root.addView(
            buildStripBlock(),
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT),
        )

        // ② 顶栏
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18f), dp(14f), dp(18f), dp(10f))
        }
        val titleRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        titleRow.addView(
            tv("屏下遮罩", 20f, C.text, bold = true),
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
        )
        val pill = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = roundRect(C.card, dpf(20f), C.stroke, dpf(1f))
            setPadding(dp(10f), dp(5f), dp(12f), dp(5f))
        }
        statusDot = View(this).apply {
            background = roundRect(C.dim, dpf(5f))
        }
        pill.addView(statusDot, LinearLayout.LayoutParams(dp(10f), dp(10f)))
        statusText = tv("已关闭", 11.5f, C.sub, bold = true)
        val slp = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        )
        slp.marginStart = dp(6f)
        pill.addView(statusText, slp)
        titleRow.addView(pill)
        header.addView(titleRow)

        val sub = tv("${DeviceEnv.deviceName()} · ${DeviceEnv.spec(this)}", 11f, C.sub)
        val subLp = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        )
        subLp.topMargin = dp(4f)
        header.addView(sub, subLp)

        root.addView(header, LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)

        // 分页
        val tabs = listOf("校色", "校准", "运行", "更多")
        val tabRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(12f), dp(4f), dp(12f), dp(12f))
        }
        val views = ArrayList<TextView>()
        for ((i, name) in tabs.withIndex()) {
            val t = tv(name, 14.5f, C.sub, bold = true).apply {
                gravity = Gravity.CENTER
                minimumHeight = dp(50f)
                setPadding(0, dp(13f), 0, dp(13f))
                isClickable = true
                isFocusable = true
                setOnClickListener { selectPage(i) }
            }
            val lp = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            lp.marginStart = dp(3f)
            lp.marginEnd = dp(3f)
            tabRow.addView(t, lp)
            views.add(t)
        }
        tabViews = views
        root.addView(tabRow, LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)

        contentHost = FrameLayout(this)
        root.addView(
            contentHost,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f),
        )

        // 用容器包一层：首次引导页作为最上层的全屏覆盖层叠在壳层之上
        val container = FrameLayout(this)
        container.addView(
            root,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ),
        )
        shellContainer = container
        setContentView(container)
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        val ov = onboarding
        if (ov != null) {
            ov.handleBack()
            return
        }
        @Suppress("DEPRECATION")
        super.onBackPressed()
    }

    // ------------------------------------------------------------------
    // 真机摄像头位置实况（屏幕最顶格，1:1，就是遮罩本身的位置）
    // ------------------------------------------------------------------

    private fun buildStripBlock(): LinearLayout {
        val size = DeviceEnv.screenSize(this)
        val block = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        stripHeightPx = stripHeight()

        liveStrip = CameraPreview(this).apply {
            screenWidth = size.x
            screenHeight = size.y
            config = MaskState.config
            brightnessFactor = BrightnessProbe.screen(this@MainActivity)
            topRegion = stripHeightPx
        }
        // 顶部实况条不接管拖动/缩放手势（会误触改位/改大小）。
        // 只保留"点一下"：遮罩被关掉或挪到条幅外时，点顶部可以一键救回来。
        liveStrip.isClickable = true
        liveStrip.isFocusable = false
        liveStrip.setOnClickListener { restoreMaskFromStrip() }
        block.addView(
            liveStrip,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, stripHeightPx),
        )
        block.addView(
            View(this).apply { setBackgroundColor(C.stroke) },
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1f)),
        )

        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16f), dp(6f), dp(12f), dp(4f))
        }
        stripStatus = tv("", 11.5f, C.sub, bold = true)
        row.addView(
            stripStatus,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
        )
        val peek = chip("按住看原屏", accent = false) {}
        peek.setOnTouchListener { v, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    liveStrip.maskVisible = false
                    v.background = roundRect(C.accent, dpf(10f))
                    true
                }

                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    liveStrip.maskVisible = true
                    v.background = rippleOf(roundRect(C.card2, dpf(10f)))
                    true
                }

                else -> false
            }
        }
        row.addView(peek)
        block.addView(
            row,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT),
        )
        return block
    }

    /**
     * 点顶部条幅时的补救动作。
     *
     * 遮罩"什么都看不见"有四种原因：被关掉、不透明度 0、OLED 暗场自动淡出、被挪到条幅外面。
     * 前两种是开关/滑杆的问题；暗场淡出是物理上正确的结果，只解释不改配置；
     * 最后一种直接把机位恢复成默认模板。
     */
    private fun restoreMaskFromStrip() {
        if (!::liveStrip.isInitialized) return
        when (liveStrip.hiddenReason()) {
            "disabled" -> {
                MaskState.edit { it.enabled = true }
                toast("已恢复遮罩显示")
            }

            "tiny", "outside" -> {
                val size = DeviceEnv.screenSize(this)
                // 只把「在哪、多大」拉回默认（顶部居中 30dp），
                // 颜色/不透明度/形状/圆角/旋转/羽化全部保留
                MaskState.set(MaskState.config.repairedFor(size.x, size.y, DeviceEnv.density(this)))
                toast("已回到默认机位")
            }

            "alpha" -> toast("不透明度是 0%，在下方「遮罩颜色」里调高")

            // OLED 纯黑本来无色差，遮罩淡出是物理上正确的结果，别去改用户配置
            "dark" -> toast("当前是纯黑画面：子像素全灭、无色差，遮罩已自动淡出。可在「校色 → 基础补偿 + 亮度曲线」关闭暗场抑制")

            else -> Unit
        }
    }

    /**
     * 顶部实况要显示多高（屏幕 px）。
     *
     * 要能整块看到遮罩、再看完向下渐隐的那一段底色（和 MaskRenderer.drawBackdrop
     * 的实色段 / 渐隐段对齐），否则条幅底边会把渐变硬切断、看着像多出一道台阶。
     * 上限 42% 屏高：再高就把参数面板挤没了。
     */
    private fun stripHeight(): Int {
        val size = DeviceEnv.screenSize(this)
        val r = MaskState.config.rect(RectF())
        val h = r.height()
        // 和 MaskRenderer.drawBackdrop 的渲染范围一致：底色带底边 = 遮罩下沿 + 一圈余量，
        // 条幅再往下留 12dp 给分隔线和说明行，所以渐变不会被条幅底边硬切一刀
        val need = r.bottom + max(h * 0.12f, dpf(6f)) + dp(12f)
        val lo = max(size.y * 0.13f, (statusBarHeight() + dp(10f)).toFloat())
        val hi = size.y * 0.46f
        return need.coerceIn(lo, hi).toInt().coerceAtLeast(1)
    }

    fun statusBarHeight(): Int = try {
        val id = resources.getIdentifier("status_bar_height", "dimen", "android")
        if (id > 0) resources.getDimensionPixelSize(id) else dp(24f)
    } catch (t: Throwable) {
        dp(24f)
    }

    /**
     * 只把"配置 → 顶部遮罩"这一件事同步掉，别的什么都不做。
     *
     * 为什么单独拆出来：拖滑杆时配置每帧都在变，必须**立刻**重画顶部那一条，
     * 不能等 UI 那个 ~60ms 的节流；否则手指还在拖的时候顶部像卡住不动。
     */
    private fun syncStripConfig() {
        if (!::liveStrip.isInitialized) return
        val c = MaskState.config
        val size = DeviceEnv.screenSize(this)
        if (liveStrip.screenWidth != size.x || liveStrip.screenHeight != size.y) {
            liveStrip.screenWidth = size.x
            liveStrip.screenHeight = size.y
        }
        // edit() 会换一个新对象，必须每帧重新绑定
        liveStrip.config = c
        // 亮度只在"真的会用亮度"时才去读（读系统设置是一次跨进程调用，
        // 拖滑杆时每帧都读没必要）；其余情况沿用旧值就够了。
        if (c.curveEnabled) {
            liveStrip.brightnessFactor = BrightnessProbe.screen(this)
        }
        liveStrip.showGuides = c.showGuides

        // 变高立刻跟（不然遮罩被条幅底边切掉），变矮留一点余量再收，避免抖动
        val h = stripHeight()
        if (h > stripHeightPx || stripHeightPx - h > dp(12f)) {
            stripHeightPx = h
            liveStrip.topRegion = h
            val lp = liveStrip.layoutParams
            if (lp != null) {
                lp.height = h
                liveStrip.layoutParams = lp
            }
        } else if (liveStrip.topRegion != stripHeightPx) {
            liveStrip.topRegion = stripHeightPx
        }
        liveStrip.invalidate()
    }

    /** 每次配置变化都同步一次：颜色 / 位置 / 高度全跟着走 */
    private fun updateStrip() {
        if (!::liveStrip.isInitialized) return
        syncStripConfig()

        stripStatus.text = when {
            !MaskState.config.enabled -> "真机摄像头位置 · 遮罩已关闭（点上面恢复）"
            previewOwned -> "真机摄像头位置 · 实时（离开本页自动收起）"
            // 通道是用户的意愿，服务是否还活着要单独判断：无障碍被 ROM 清掉、
            // 悬浮窗进程被杀之后，channel 仍然停在原值，不能再报"已常驻"
            MaskState.channelLive() -> "真机摄像头位置 · 已常驻（切到别的应用也在）"
            MaskState.channel != MaskState.CHANNEL_OFF ->
                "真机摄像头位置 · 通道已选，但服务没连上（点上面重试）"

            else -> "真机摄像头位置 · 现在只在本页显示"
        }
        stripStatus.setTextColor(
            if (MaskState.config.enabled &&
                (previewOwned || MaskState.channelLive())
            ) {
                C.ok
            } else {
                C.sub
            },
        )

        // 自愈：权限刚在系统设置里打开、或无障碍刚连上时，补一次常驻投影。
        // 只在「校准」「精调」两页补——别的页面上用户是主动关掉的，不能偷偷开回来。
        if ((pageIndex == 0 || pageIndex == 1) && MaskState.channel == MaskState.CHANNEL_OFF &&
            MaskState.config.enabled && livePreviewAvailable()
        ) {
            ensureLivePreview()
        }
    }

    private fun selectPage(index: Int) {
        if (index == pageIndex && contentHost.childCount > 0) {
            refreshAll()
            return
        }
        pageIndex = index
        // 刚按当前状态画完，同步一下，免得紧接着的一次配置回调又触发重建
        lastChannel = MaskState.channel
        // 旧页面的延迟重建/刷新与日志引用都不能带到新页面上
        pendingRecreate?.let { contentHost.removeCallbacks(it) }
        pendingRecreate = null
        pendingRefresh?.let { contentHost.removeCallbacks(it) }
        pendingRefresh = null
        Pages.LogStore.view = null
        if (::liveStrip.isInitialized) clearStripPreview()
        refreshers.clear()
        liveTickers.clear()   // 读数轮询随页面走，旧页面的回调不能留着刷已销毁的 View
        contentHost.removeAllViews()
        for ((i, t) in tabViews.withIndex()) {
            t.setTextColor(if (i == index) C.accent else C.sub)
            t.background = if (i == index) {
                roundRect(C.accentDeep, dpf(9f))
            } else {
                null
            }
        }
        val page = when (index) {
            0 -> Pages.tune(this)
            1 -> Pages.calibrate(this)
            2 -> Pages.run(this)
            else -> Pages.profiles(this)
        }
        // 「校准」「精调」页：只要有一条可用路线，就顺手把真实遮罩投到屏幕上，
        // 这样调位置/大小/颜色时，摄像头位置看到的是真机效果，而不是缩略图。
        // 换到别的页就把这份"临时投影"撤掉，避免用户误以为已经常驻。
        if (index == 0 || index == 1) {
            // 引导页盖在最上面时不要拉起实时投影/对照底色：否则服务窗口会在引导页上
            // 铺测试底色（清除数据后默认配置 enabled=true，必现整屏灰）。等引导结束再铺。
            if (onboarding == null) {
                ensureLivePreview()
                // 进这两页就是为了看色差：在遮罩位置铺一块对照底色（工具态，不落盘）
                MaskState.autoBackdropOn()
            }
        } else {
            stopLivePreview()
            // 离开校色/校准页就退出全屏校准：即使用户走的是常驻通道（previewOwned=false，
            // stopLivePreview 不会收服务），校准态也不能跟着带到运行页/更多页继续铺满屏。
            if (MaskState.calibration) MaskState.setCalibration(false)
            MaskState.autoBackdropOff()
        }
        contentHost.addView(
            page,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ),
        )
        updateStatus()
        refreshAll()
    }

    // ------------------------------------------------------------------
    // 供各页面使用
    // ------------------------------------------------------------------

    fun recreateCurrentPage() {
        // root / Shizuku 等异步回调可能在页面已关闭后才回来，不能对已销毁的 Activity 重建页面
        if (isFinishing || isDestroyed) return
        val i = pageIndex
        pageIndex = -1
        selectPage(i.coerceAtLeast(0))
    }

    // ------------------------------------------------------------------
    // 实时投影（让"调颜色"时手机顶部真实位置也同步显示）
    // ------------------------------------------------------------------

    private var previewOwned = false

    /** 当前有没有任何一条能真正画出遮罩的路线 */
    fun livePreviewAvailable(): Boolean =
        com.udcmask.app.priv.Priv.hasOverlay(this) ||
            com.udcmask.app.priv.Priv.accessibilityEnabled(this)

    /**
     * 进入校准 / 精调页时自动把遮罩投到真实屏幕上（只在还没有常驻通道时）。
     * 用户从「运行」页主动启用时不会被这里接管。
     */
    fun ensureLivePreview() {
        // 首次引导期间一律不自动起预览：引导页不需要、也不该让任何遮罩层盖在它上面
        if (onboarding != null) return
        if (previewOwned) return
        if (MaskState.channel != MaskState.CHANNEL_OFF) return
        if (!MaskState.config.enabled) return
        val ch = when {
            com.udcmask.app.priv.Priv.hasOverlay(this) -> MaskState.CHANNEL_SERVICE
            // 用「已启用」而不是「已连接」：无障碍是系统异步绑定的，
            // 连接好之后它自己会 syncVisibility，不必在这里等
            com.udcmask.app.priv.Priv.accessibilityEnabled(this) -> MaskState.CHANNEL_ACCESSIBILITY
            else -> return
        }
        MaskState.setChannel(ch)
        com.udcmask.app.service.MaskService.start(this)
        previewOwned = true
        // 在校准/精调页调参数，本来就是在看色差：顺手在遮罩位置铺一块对照底色
        MaskState.autoBackdropOn()
        updateStatus()
        refreshLater(600)
    }

    /** 用户主动启用了常驻通道：把所有权交出去，离开页面时不再自动关闭 */
    fun releasePreviewOwnership() {
        previewOwned = false
    }

    fun stopLivePreview() {
        if (!previewOwned) return
        previewOwned = false
        MaskState.autoBackdropOff()
        MaskState.setChannel(MaskState.CHANNEL_OFF)
        MaskState.setCalibration(false)
        com.udcmask.app.service.MaskService.stop(this)
        updateStatus()
    }

    fun registerRefresh(f: () -> Unit) {
        refreshers.add(f)
    }

    /** 服务启动/权限授予是异步的，隔一小会儿再刷一次状态（可被下一次调用/切页/销毁取消） */
    fun refreshLater(delayMs: Long = 700) {
        if (!::contentHost.isInitialized) return
        pendingRefresh?.let { contentHost.removeCallbacks(it) }
        val r = Runnable {
            pendingRefresh = null
            if (!isFinishing && !isDestroyed) refreshAll()
        }
        pendingRefresh = r
        contentHost.postDelayed(r, delayMs)
    }

    /**
     * 隔一会儿重建当前页。
     *
     * 「运行」页的六条路线是**构建时**读一次权限/服务状态的（status、按钮文案、
     * 高亮都在那时候定死），refreshAll 只跑各页注册的 refresher，改不到它们。
     * 所以启用一条路线之后要让页面重建一次，否则会出现"已经点过启用、这一行还写着启用"。
     */
    fun recreateLater(delayMs: Long = 700) {
        if (!::contentHost.isInitialized) return
        pendingRecreate?.let { contentHost.removeCallbacks(it) }
        val r = Runnable {
            pendingRecreate = null
            if (isFinishing || isDestroyed) return@Runnable
            try {
                recreateCurrentPage()
            } catch (t: Throwable) {
            }
        }
        pendingRecreate = r
        contentHost.postDelayed(r, delayMs)
    }

    /** 拖 S 预览：把临时颜色/α 打到顶部实况层，让用户看到真实投影的变化；松手 clear 恢复 */
    fun setStripPreview(color: Int, a: Float) {
        if (::liveStrip.isInitialized) {
            liveStrip.setPreviewColor(color)
            liveStrip.previewAlpha = a
        }
    }

    fun clearStripPreview() {
        if (::liveStrip.isInitialized) {
            liveStrip.clearPreviewColor()
            liveStrip.previewAlpha = Float.NaN
        }
    }

    fun refreshAll() {
        for (f in refreshers.toList()) {
            try {
                f()
            } catch (t: Throwable) {
            }
        }
        updateStrip()
        updateStatus()
    }

    fun updateStatus() {
        if (!::statusDot.isInitialized) return
        // 绿点 = 真的在画，而不只是"选了通道"；总开关关着时所有路线都不画
        val running = MaskState.config.enabled && MaskState.channelLive()
        statusDot.background = roundRect(if (running) C.ok else C.dim, dpf(5f))
        statusText.text = when {
            !MaskState.config.enabled -> "已关闭"
            previewOwned && running -> "实时投影中"
            MaskState.channel == MaskState.CHANNEL_SERVICE && running -> "服务通道"
            MaskState.channel == MaskState.CHANNEL_ACCESSIBILITY && running -> "无障碍通道"
            MaskState.channel == MaskState.CHANNEL_LSP && running -> "LSPosed 通道"
            MaskState.channel == MaskState.CHANNEL_LSP -> "模块未生效"
            MaskState.channel != MaskState.CHANNEL_OFF -> "通道已断"
            else -> "已关闭"
        }
        statusText.setTextColor(if (running) C.ok else C.sub)
    }

    fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    /** 展示可滚动、可选中的长文本（诊断 / 详细报告），避免大段文字直接铺在页面上 */
    fun showTextDialog(title: String, text: String) {
        val pad = dp(14f)
        val tv = tv(text, 11f, C.sub).apply {
            setLineSpacing(dpf(2.5f), 1f)
            setTextIsSelectable(true)
            setPadding(pad, pad, pad, pad)
        }
        val sv = ScrollView(this).apply { addView(tv) }
        android.app.AlertDialog.Builder(this)
            .setTitle(title)
            .setView(sv)
            .setPositiveButton("关闭", null)
            .show()
    }

    /** 清除本机全部配置与校色数据（二次确认） */
    fun confirmWipeAllLocal() {
        android.app.AlertDialog.Builder(this)
            .setTitle("清除本机全部配置？")
            .setMessage(
                "会删除横/竖屏遮罩配置、全部标定点与曲线、测光记录、通道设置和本机缓存，随后重新进入首次引导。\n\n" +
                    "通过「导出配置备份」保存到系统文件管理器的外部备份文件不会被删除；系统云备份中的旧备份也需在系统备份设置里另行清理。此操作不可撤销。",
            )
            .setNegativeButton("取消", null)
            .setPositiveButton("清除") { _, _ -> wipeAllLocal() }
            .show()
    }

    private fun wipeAllLocal() {
        try {
            com.udcmask.app.service.MaskService.stop(this)
        } catch (_: Throwable) {
        }
        try {
            MaskState.setCalibration(false)
        } catch (_: Throwable) {
        }
        try {
            ConfigStore.wipeAllLocal()
        } catch (_: Throwable) {
        }
        try {
            MaskState.resetAllLocal()
        } catch (_: Throwable) {
        }
        // Root 装过的看门狗脚本在 /data/local/tmp 与 /data/adb/service.d，不在应用数据里，
        // 清除数据带不走它；这里一并删掉，避免它继续把 App/无障碍拉起来
        if (com.udcmask.app.priv.Priv.rootAvailable()) {
            Thread {
                try {
                    com.udcmask.app.priv.Priv.removeWatchdog(markWanted = false)
                } catch (_: Throwable) {
                }
            }.start()
        }
        toast("已清除本机全部配置")
        recreate()
    }

    // ------------------------------------------------------------------
    // 配置备份导出 / 导入：调起系统文件管理器，由用户自己选保存位置 / 文件
    // ------------------------------------------------------------------

    /** 导出完整配置备份：先让用户选保存位置，确认后写入 */
    fun exportBackup() {
        try {
            val stamp = java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.US)
                .format(java.util.Date())
            val i = android.content.Intent(android.content.Intent.ACTION_CREATE_DOCUMENT).apply {
                addCategory(android.content.Intent.CATEGORY_OPENABLE)
                type = "application/json"
                putExtra(android.content.Intent.EXTRA_TITLE, "UDCMask-backup-$stamp.json")
            }
            startActivityForResult(i, REQ_EXPORT_BACKUP)
        } catch (t: Throwable) {
            toast("打不开系统文件选择器：${t.javaClass.simpleName}")
        }
    }

    /** 从备份文件导入：打开系统文件管理器挑一个备份 JSON */
    fun importBackup() {
        try {
            val i = android.content.Intent(android.content.Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(android.content.Intent.CATEGORY_OPENABLE)
                type = "*/*"
            }
            startActivityForResult(i, REQ_IMPORT_BACKUP)
        } catch (t: Throwable) {
            toast("打不开系统文件选择器：${t.javaClass.simpleName}")
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: android.content.Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        when (requestCode) {
            REQ_EXPORT_BACKUP -> exportBackupTo(uri)
            REQ_IMPORT_BACKUP -> importBackupFrom(uri)
        }
    }

    private fun exportBackupTo(uri: android.net.Uri) {
        val text = try {
            ConfigStore.exportBackupJson()
        } catch (t: Throwable) {
            toast("生成备份失败：${t.message ?: t.javaClass.simpleName}")
            return
        }
        val resolver = contentResolver
        Thread {
            val err = try {
                val out = resolver.openOutputStream(uri, "wt")
                    ?: throw java.io.IOException("无法写入所选位置")
                out.use { s ->
                    s.write(text.toByteArray(Charsets.UTF_8))
                    s.flush()
                }
                null
            } catch (t: Throwable) {
                t.message ?: t.javaClass.simpleName
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                toast(if (err == null) "配置备份已导出" else "导出失败：$err")
            }
        }.start()
    }

    private fun importBackupFrom(uri: android.net.Uri) {
        // 先把还没落盘的旧改动收尾；真正的导入/重载在主线程做，
        // 避免和界面回调同时改 MaskState / SharedPreferences
        try {
            MaskState.flush()
        } catch (_: Throwable) {
        }
        val resolver = contentResolver
        Thread {
            val res: Pair<String?, String?> = try {
                val text = resolver.openInputStream(uri)?.use { input ->
                    val buf = java.io.ByteArrayOutputStream()
                    val tmp = ByteArray(8192)
                    var total = 0
                    while (true) {
                        val n = input.read(tmp)
                        if (n < 0) break
                        total += n
                        if (total > MAX_BACKUP_BYTES) throw java.io.IOException("备份文件过大")
                        buf.write(tmp, 0, n)
                    }
                    buf.toString("UTF-8")
                } ?: throw java.io.IOException("无法读取所选文件")
                text to null
            } catch (t: Throwable) {
                null to (t.message ?: t.javaClass.simpleName)
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                val text = res.first
                if (text == null) {
                    toast("导入失败：${res.second ?: "读取失败"}")
                    return@runOnUiThread
                }
                val err = try {
                    ConfigStore.importBackupJson(text)
                } catch (t: Throwable) {
                    t.message ?: t.javaClass.simpleName
                }
                if (err != null) {
                    toast("导入失败：$err")
                    return@runOnUiThread
                }
                try {
                    MaskState.reloadAfterImport()
                } catch (t: Throwable) {
                    toast("导入后刷新失败：${t.message ?: t.javaClass.simpleName}")
                    return@runOnUiThread
                }
                // 导入的通道/开关同步到前台服务：
                // 悬浮窗与无障碍都靠这个常驻服务保活（无障碍在无窗口时只挂通知/保活），
                // LSPosed / 关闭 / 总开关关着时再撤掉它。
                val ch = MaskState.channel
                val en = MaskState.config.enabled
                if (en && (ch == MaskState.CHANNEL_SERVICE || ch == MaskState.CHANNEL_ACCESSIBILITY)) {
                    com.udcmask.app.service.MaskService.start(this@MainActivity)
                } else if (com.udcmask.app.service.MaskService.running) {
                    com.udcmask.app.service.MaskService.stop(this@MainActivity)
                }
                toast("已导入备份，配置已生效")
                recreateCurrentPage()
            }
        }.start()
    }

    /** 后台执行命令类操作，回到主线程刷新 */
    fun runAsync(block: () -> String, done: (String) -> Unit) {
        Thread {
            val result = try {
                block()
            } catch (t: Throwable) {
                "出错：${t.javaClass.simpleName} ${t.message ?: ""}"
            }
            runOnUiThread {
                done(result)
                refreshAll()
            }
        }.start()
    }

    fun scrollWrap(content: View): ScrollView = ScrollView(this).apply {
        isFillViewport = true
        setBackgroundColor(C.window)
        addView(
            content,
            ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )
    }

    fun column(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(14f), dp(4f), dp(14f), dp(20f) + navBarHeight())
    }

    /** 手势导航条 / 虚拟导航栏占的高度，用来给内容留出底部安全区 */
    fun navBarHeight(): Int = try {
        val id = resources.getIdentifier("navigation_bar_height", "dimen", "android")
        if (id > 0) resources.getDimensionPixelSize(id) else dp(24f)
    } catch (t: Throwable) {
        dp(24f)
    }

    fun verticalSpacer(hDp: Float): View = View(this).apply {
        layoutParams = LinearLayout.LayoutParams(1, dp(hDp))
    }

    /** 运行页「通知权限」行用：弹系统通知权限请求框 */
    fun requestPostNotifications() {
        requestNotificationPermissionIfNeeded()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        // 通知权限弹窗关掉后，运行页的状态行要按最新授权结果重建
        if (requestCode == 77 && pageIndex == 2) recreateCurrentPage()
        // 引导页里发起的授权弹窗：刷新当前步骤的状态
        if (requestCode == 77 || requestCode == 78) onboarding?.refreshStatuses()
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                try {
                    requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 77)
                } catch (t: Throwable) {
                }
            }
        }
    }
}
