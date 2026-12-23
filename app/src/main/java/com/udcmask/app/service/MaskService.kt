package com.udcmask.app.service

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.view.WindowManager
import com.udcmask.app.MaskState
import com.udcmask.core.MaskConfig

/**
 * 通道 A：前台服务 + TYPE_APPLICATION_OVERLAY。
 *
 * 这是默认通道：无需无障碍，靠 SYSTEM_ALERT_WINDOW 悬浮窗绘制，
 * 由前台服务 + START_STICKY + 看门狗 Alarm 保活。
 *
 * 注意：即使当前选择的是无障碍通道，这个服务也会常驻，只负责
 * "常驻通知 + 保活 + 看门狗"，此时不添加自己的悬浮窗，避免两层叠加变黑。
 */
class MaskService : Service() {

    private var window: MaskWindow? = null
    private var foregroundStarted = false

    /** 当前这条常驻通知是按哪个通道生成的；通道热切换后据此重建，避免文案停在旧通道 */
    @Volatile
    private var notifiedChannel: Int = Int.MIN_VALUE

    private val listener: (MaskConfig) -> Unit = {
        syncVisibility()
        syncNotification()
    }

    /**
     * 无障碍通道的快速自愈：只要本服务（前台常驻）还活着，就每 12 秒检查一次
     * 无障碍服务是否被系统断开；断了立即走 Root/Shizuku/WRITE_SECURE_SETTINGS 重新挂上。
     * 原来只靠 15 分钟的闹钟，断开后要等十几分钟甚至永远回不来。
     */
    private val keepHandler = Handler(Looper.getMainLooper())
    private val keepTask = object : Runnable {
        override fun run() {
            try {
                if (MaskState.config.enabled &&
                    MaskState.channel == MaskState.CHANNEL_ACCESSIBILITY &&
                    !MaskAccessibilityService.isRunning() &&
                    com.udcmask.app.priv.Priv.canReviveNow(applicationContext)
                ) {
                    PrivilegeBridge.reviveAccessibilityAsync(applicationContext)
                }
            } catch (_: Throwable) {
            }
            keepHandler.postDelayed(this, 12_000L)
        }
    }

    override fun onCreate() {
        super.onCreate()
        // 存储未解锁/未初始化时不能启动：MaskState 会是默认值，拿它去画会出错，写回还会覆盖配置
        val app = application as? com.udcmask.app.App
        if (app != null && !app.ensureInitialized()) {
            stopSelf()
            return
        }
        running = true
        startAsForeground()
        applyNotificationVisibility()
        MaskState.addListener(listener)
        syncVisibility()
        Watchdog.schedule(this)
        keepHandler.postDelayed(keepTask, 6_000L)
        // 服务起来了：运行页的「已启用/启用」快照需要刷新
        try { MaskState.notifyChannelStateChanged() } catch (_: Throwable) {
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val app = application as? com.udcmask.app.App
        if (app != null && !app.ensureInitialized()) {
            stopSelf()
            return START_NOT_STICKY
        }
        // onCreate 因未初始化提前 stopSelf 时 running 仍为 false：此时即便这一瞬已解锁，
        // 也不能继续走 startForeground（listener / 窗口 / 看门狗都没挂上，会变成半死服务）
        if (!running) {
            stopSelf()
            return START_NOT_STICKY
        }
        when (intent?.action) {
            NotificationHelper.ACTION_STOP -> {
                MaskState.setChannel(MaskState.CHANNEL_OFF)
                MaskState.edit { it.enabled = false }
                // 停了就把看门狗一起撤掉，否则它每 15 分钟还会把设备唤醒一次
                Watchdog.cancel(this)
                stopSelf()
                return START_NOT_STICKY
            }
        }
        if (!foregroundStarted) startAsForeground()
        applyNotificationVisibility()
        syncVisibility()
        return START_STICKY
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        MaskState.reloadForCurrentRotation()
        syncVisibility()
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // 用户从最近任务划掉时，尽快把服务拉回来
        Watchdog.schedule(this, 1500L)
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        val wasRunning = running
        running = false
        keepHandler.removeCallbacks(keepTask)
        MaskState.removeListener(listener)
        window?.hide()
        window = null
        if (wasRunning) {
            try { MaskState.notifyChannelStateChanged() } catch (_: Throwable) {
            }
        }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    // ------------------------------------------------------------------

    private fun syncVisibility() {
        val want = MaskState.config.enabled && MaskState.channel == MaskState.CHANNEL_SERVICE
        val w = window ?: if (want) MaskWindow(this).also { window = it } else null
        if (w == null) return
        if (want) {
            if (!w.isShowing) {
                val wm = getSystemService(WindowManager::class.java)
                val ok = w.show(wm, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY)
                if (!ok) {
                    // 悬浮窗加不上（权限被撤 / 被系统拒绝）：先退到无障碍通道 ——
                    // 那条路本来就只需要无障碍，能真的把东西画出来；
                    // 实在没有可用通道才置 OFF，并把原因留给 UI 显示。
                    fallbackFromOverlay()
                }
            } else {
                w.refresh()
            }
        } else if (w.isShowing) {
            w.hide()
        }
    }

    /**
     * 悬浮窗失败后的降级：
     *   1. 无障碍已在系统里启用 → 切到无障碍通道（那条路本来就能画），服务没连上就顺手拉一把；
     *   2. 都没有 → 置 OFF，界面会显示「没有遮罩在运行」，不会假装在跑。
     */
    private fun fallbackFromOverlay() {
        val accEnabled = try {
            com.udcmask.app.priv.Priv.accessibilityEnabled(this)
        } catch (t: Throwable) {
            false
        }
        if (accEnabled) {
            MaskState.setChannel(MaskState.CHANNEL_ACCESSIBILITY)
            if (!MaskAccessibilityService.isRunning()) {
                // revive 会走 su / Shizuku，绝不能放在主线程
                PrivilegeBridge.reviveAccessibilityAsync(applicationContext)
            }
        } else {
            MaskState.setChannel(MaskState.CHANNEL_OFF)
        }
    }

    /**
     * 关掉常驻通知。
     *
     * 前台服务在 Android 上必须有一条通知（不给会被系统直接杀掉进程），
     * 所以做法是「先转前台满足系统要求，再立刻撤掉通知」：服务继续跑，
     * 只是降级成普通服务 —— 代价是更容易被回收，建议配合 Root/LSPosed 保活。
     */
    fun applyNotificationVisibility() {
        try {
            if (com.udcmask.app.ConfigStore.hideNotification) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                } else {
                    @Suppress("DEPRECATION")
                    stopForeground(true)
                }
                // 撤掉通知后服务已经不是前台状态了，标志必须跟着复位：
                // 否则下一次 startForegroundService() 进来时 !foregroundStarted 成立不了，
                // 就没人再调 startForeground() —— 系统会按
                // "startForegroundService() 之后没有调用 startForeground()" 直接崩进程。
                foregroundStarted = false
                try {
                    getSystemService(android.app.NotificationManager::class.java)
                        ?.cancel(NotificationHelper.NOTIF_ID)
                } catch (t: Throwable) {
                }
            } else if (!foregroundStarted) {
                startAsForeground()
            }
        } catch (t: Throwable) {
        }
    }

    /**
     * 通道热切换（A↔B↔F）后重建常驻通知。
     *
     * 通知文案在 [startAsForeground] 里按当时的 MaskState.channel 生成一次；之后在界面里
     * 直接切通道时服务并没有重启，以前就没人再重建通知，通知栏便一直停在旧通道文案上。
     * 这里只在通道真的变了时才用同一个 NOTIF_ID notify 一次（更新内容，不会多出一条）。
     */
    private fun syncNotification() {
        val ch = MaskState.channel
        if (ch == notifiedChannel) return
        notifiedChannel = ch
        if (!foregroundStarted) return
        if (com.udcmask.app.ConfigStore.hideNotification) return
        try {
            getSystemService(android.app.NotificationManager::class.java)
                ?.notify(NotificationHelper.NOTIF_ID, NotificationHelper.build(this, ch))
        } catch (_: Throwable) {
        }
    }

    private fun startAsForeground() {
        try {
            val ch = MaskState.channel
            val notif = NotificationHelper.build(this, ch)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(
                    NotificationHelper.NOTIF_ID,
                    notif,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
                )
            } else {
                startForeground(NotificationHelper.NOTIF_ID, notif)
            }
            notifiedChannel = ch
            foregroundStarted = true
        } catch (t: Throwable) {
            foregroundStarted = false
        }
    }

    companion object {
        @Volatile
        var running: Boolean = false
            private set

        /**
         * 最近一次「拉服务」失败的原因；空串表示上一次成功了。
         *
         * Android 12+ 在后台（比如看门狗闹钟里）调 startForegroundService 会被
         * 系统用 ForegroundServiceStartNotAllowedException 拒掉。这个异常以前
         * 被这里吞掉了，界面上表现成"选了通道但什么都没发生"，很难查。
         * 现在留下来给 UI 显示。
         */
        @Volatile
        var lastStartError: String = ""
            private set

        /** @return 系统是否接受了这次启动请求（不代表服务已经跑起来） */
        fun start(ctx: Context): Boolean {
            val i = Intent(ctx, MaskService::class.java)
            return try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    ctx.startForegroundService(i)
                } else {
                    ctx.startService(i)
                }
                lastStartError = ""
                true
            } catch (t: Throwable) {
                lastStartError = describeStartFailure(t)
                false
            }
        }

        private fun describeStartFailure(t: Throwable): String {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                t is android.app.ForegroundServiceStartNotAllowedException
            ) {
                return "系统禁止后台启动前台服务（Android 12+）：需要悬浮窗权限或精确闹钟，或改用 LSPosed/无障碍"
            }
            return "${t.javaClass.simpleName}${t.message?.let { "：$it" } ?: ""}"
        }

        fun stop(ctx: Context) {
            // 停服务 = 用户不要遮罩了，看门狗也一起停；要让遮罩回来时
            // onCreate 会重新 schedule，链路自动恢复。
            Watchdog.cancel(ctx)
            try {
                ctx.stopService(Intent(ctx, MaskService::class.java))
            } catch (t: Throwable) {
            }
        }
    }
}
