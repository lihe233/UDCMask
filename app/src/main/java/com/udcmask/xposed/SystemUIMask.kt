package com.udcmask.xposed

import android.content.Context
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.WindowManager
import com.udcmask.core.MaskRenderer

/**
 * 在 SystemUI 进程里挂一个全屏、不可触摸的遮罩窗口。
 *
 * 用 TYPE_NAVIGATION_BAR_PANEL(2014) —— SystemUI 拥有 INTERNAL_SYSTEM_WINDOW 权限，
 * 可以添加这类系统窗口，层级在所有普通应用之上（含全屏应用、游戏）。
 * 若个别 ROM 拒绝，退到 TYPE_SYSTEM_ERROR(2010)。
 */
object SystemUIMask {

    private var view: MaskView? = null

    private val CANDIDATE_TYPES = intArrayOf(
        2014, // TYPE_NAVIGATION_BAR_PANEL（@hide，只能写常量）
        2010, // TYPE_SYSTEM_ERROR
        2006, // TYPE_SYSTEM_OVERLAY（老 ROM 兜底）
    )

    /** 窗口偶发加不上（SystemUI 刚起来窗口服务还没就绪）时的重试计数 */
    private var retries = 0
    private const val MAX_RETRIES = 3

    private fun scheduleRetry(ctx: Context) {
        if (retries >= MAX_RETRIES) return
        retries++
        val appCtx = ctx.applicationContext ?: ctx
        Handler(Looper.getMainLooper()).postDelayed({
            try {
                attach(appCtx)
            } catch (_: Throwable) {
            }
        }, 4000L)
    }

    fun attach(ctx: Context) {
        if (view != null) return
        val wm = ctx.getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: run {
            scheduleRetry(ctx)
            return
        }

        val v = MaskView(ctx)
        v.autoFit = false
        // LSP 层只画遮罩本体：不能铺测试底色/示例屏/辅助线。
        // MaskRenderer 默认 fullScreenBackdrop+backdropEnabled 会把运行期配置里的 testBackdrop
        // 整屏涂满（校色页选块绿色后，退回 App 仍然全屏绿），而且底色不受 cfg.enabled 控制。
        v.backdropEnabled = false
        v.fullScreenBackdrop = false
        v.showMockScreen = false
        v.showScreenFrame = false
        v.showGuides = false
        v.outlineMask = false
        v.config = ConfigReader.read(ctx)
        // 亮度系数必须跟着系统亮度走：亮度曲线（α 随屏幕亮度变）和亮度增益都读这个值。
        // 以前这里写死 1f，等于在这条通道上把「亮度越低越浓」整个关掉了 ——
        // 同配置在悬浮窗/无障碍通道正常，切到 LSPosed 就变成恒定 α，很难查。
        v.brightnessFactor = readBrightness(ctx)

        var added = false
        for (type in CANDIDATE_TYPES) {
            val lp = buildParams(type)
            try {
                wm.addView(v, lp)
                added = true
                break
            } catch (t: Throwable) {
                // 换下一个窗口类型
            }
        }
        // 窗口没挂上就不要注册监听：否则这个 ContentObserver 会一直持有 View，
        // 且下次 attach 重试还会再注册一份
        if (!added) {
            scheduleRetry(ctx)
            return
        }
        retries = 0

        view = v
        registerBrightnessObserver(ctx, v)
        ConfigReader.observe(ctx) { cfg ->
            v.config = cfg
            v.invalidate()
            // App 每次初始化 / 回到前台 / 切通道都会 notifyChange 这个 URI：
            // 收到就立刻回一次心跳。否则心跳循环有 60 秒间隔，App 大退重开后
            // 要等下一拍才能确认模块在跑，期间一直显示黄色「未开启」。
            requestPing(ctx)
        }
        startPing(ctx)
    }

    /**
     * 心跳：告诉主 App「模块真的挂进 SystemUI 并加上了窗口」。
     * 走主 App 的 ContentProvider.call("xposed_ping")，App 侧记时间戳，
     * 「运行」页就能显示真实的生效状态，而不是只看 LSPosed 管理器装没装。
     */
    private var pingStarted = false

    /** 立即心跳的节流时间（elapsedRealtime）；拖动参数时 notifyChange 很密，不能每次都跨进程打 */
    private val lastPingAt = java.util.concurrent.atomic.AtomicLong(0L)

    private fun sendPing(appCtx: Context) {
        try {
            val extras = android.os.Bundle().apply {
                putString("v", com.udcmask.app.BuildConfig.VERSION_NAME)
                putString("b", com.udcmask.app.BuildConfig.BUILD_STAMP)
            }
            appCtx.contentResolver.call(
                android.net.Uri.parse("content://com.udcmask.app.mask/ping"),
                "xposed_ping",
                null,
                extras,
            )
        } catch (_: Throwable) {
        }
    }

    /**
     * 收到 App 的配置变更通知后立刻回一拍心跳。
     * 放后台线程：App 进程可能刚被拉起，跨进程 call 会阻塞到 App 初始化完成，不能卡 SystemUI 主线程。
     */
    private fun requestPing(ctx: Context) {
        val now = android.os.SystemClock.elapsedRealtime()
        val prev = lastPingAt.get()
        if (now - prev < 1500L) return
        if (!lastPingAt.compareAndSet(prev, now)) return
        val appCtx = ctx.applicationContext ?: ctx
        Thread {
            sendPing(appCtx)
        }.apply {
            isDaemon = true
            name = "udcmask-lsp-ping-now"
            start()
        }
    }

    private fun startPing(ctx: Context) {
        if (pingStarted) return
        pingStarted = true
        val appCtx = ctx.applicationContext ?: ctx
        Thread {
            while (true) {
                sendPing(appCtx)
                try {
                    Thread.sleep(60_000L)
                } catch (_: InterruptedException) {
                    break
                }
            }
        }.apply {
            isDaemon = true
            name = "udcmask-lsp-ping"
            start()
        }
    }

    /** SystemUI 进程里读系统亮度（0..1，最低 1/255） */
    private fun readBrightness(ctx: Context): Float = try {
        val raw = android.provider.Settings.System.getInt(
            ctx.contentResolver,
            android.provider.Settings.System.SCREEN_BRIGHTNESS,
            128,
        )
        (raw.coerceIn(1, 255)) / 255f
    } catch (t: Throwable) {
        0.5f
    }

    /** 系统亮度变化时刷新（拖亮度条、自动亮度调整都会触发） */
    private fun registerBrightnessObserver(ctx: Context, v: MaskView) {
        try {
            ctx.contentResolver.registerContentObserver(
                android.provider.Settings.System.getUriFor(
                    android.provider.Settings.System.SCREEN_BRIGHTNESS,
                ),
                false,
                object : android.database.ContentObserver(android.os.Handler(android.os.Looper.getMainLooper())) {
                    override fun onChange(selfChange: Boolean) {
                        v.brightnessFactor = readBrightness(ctx)
                    }
                },
            )
        } catch (t: Throwable) {
        }
    }

    private fun buildParams(type: Int): android.view.WindowManager.LayoutParams {
        val flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
            WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            type,
            flags,
            PixelFormat.TRANSLUCENT,
        )
        lp.gravity = android.view.Gravity.TOP or android.view.Gravity.START
        lp.setTitle("UDCMask-SystemUI")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            lp.layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            lp.fitInsetsTypes = 0
            lp.fitInsetsSides = 0
        }
        return lp
    }

    /** 尺寸/方向变化时重新读一次配置（横竖屏是两份配置） */
    class MaskView(ctx: Context) : MaskRenderer(ctx) {
        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            try {
                config = ConfigReader.read(context)
            } catch (t: Throwable) {
            }
        }
    }
}
