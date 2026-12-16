package com.udcmask.app

import android.app.Application
import com.udcmask.app.service.NotificationHelper

class App : Application() {

    override fun onCreate() {
        super.onCreate()
        installCrashLogger()
        instance = this
        ConfigStore.init(this)
        // 首次启动 / 刚清除过数据：如果之前用 Root 装过看门狗脚本，它不在应用数据目录里，
        // 清数据带不走，会继续把 App 和无障碍拉起来；这里顺手把它清掉
        val freshStart = ConfigStore.isFirstRun()
        MaskState.init()
        repairMeasuringLeftover()
        NotificationHelper.createChannel(this)
        // 锁屏/熄屏 + 摄像头占用：运行时才拿得到的状态，统一在这里挂一次监听。
        // 命中时三条渲染通道都临时让位（见 MaskState.temporarilySuppressed）。
        com.udcmask.app.service.ScreenStateWatcher.start(this)
        restoreChannel()
        // 后台先把 root / 看门狗状态探一遍，避免「运行」页首次进入时卡顿
        Thread {
            try {
                com.udcmask.app.priv.Priv.prewarmRoot()
            } catch (t: Throwable) {
            }
            if (freshStart) {
                try {
                    com.udcmask.app.priv.Priv.removeWatchdog(markWanted = false)
                } catch (_: Throwable) {
                }
            }
            try {
                com.udcmask.app.priv.Priv.watchdogRunning()
            } catch (t: Throwable) {
            }
        }.start()
    }

    /**
     * 上次在「相机实测位置」页里进程被杀掉的话，磁盘上留着 `enabled=false`
     * （测量时为了让黑块露出来真写进去的），下次启动遮罩就整个没了。
     *
     * 有标记 = 上次没走 onPause 收尾，这里直接兜回启用，并删掉标记。
     * 用户自己主动关掉遮罩不会被误伤：那种情况没有标记文件。
     */
    private fun repairMeasuringLeftover() {
        try {
            val f = java.io.File(filesDir, com.udcmask.app.ui.MeasureActivity.MEASURING_FLAG)
            if (!f.exists()) return
            f.delete()
            // 两个方向都要兜：那次 enabled=false 是按当时的方向写进磁盘的，
            // 这次启动的方向可能正好是另一份（上次竖屏测量、这次横屏启动）。
            // 只修当前方向会留下另一方向那份，用户转过去才发现"遮罩没了"。
            if (!MaskState.config.enabled) {
                MaskState.edit { it.enabled = true }
            }
            ConfigStore.reenable(!MaskState.landscape)
        } catch (_: Throwable) {
        }
    }

    /**
     * 上次选了常驻通道的话，进程起来就把服务接上。
     * 否则界面显示"运行中"、实际没有窗口，用户会以为坏了。
     * 权限已经不在（被撤销/卸载重装）时把通道清回关闭，别装作在跑。
     */
    private fun restoreChannel() {
        val ch = ConfigStore.channel
        // OFF / LSPosed 都不需要拉起前台服务：LSP 由 SystemUI 里的模块自己挂载
        if (ch == MaskState.CHANNEL_OFF || ch == MaskState.CHANNEL_LSP) return
        // 总开关关着时不偷偷恢复服务；等用户打开总开关时再由界面拉起
        if (!MaskState.config.enabled) return
        val usable = when (ch) {
            MaskState.CHANNEL_SERVICE -> android.provider.Settings.canDrawOverlays(this)
            MaskState.CHANNEL_ACCESSIBILITY -> com.udcmask.app.priv.Priv.accessibilityEnabled(this)
            else -> false
        }
        if (usable) {
            com.udcmask.app.service.MaskService.start(this)
        } else {
            ConfigStore.channel = MaskState.CHANNEL_OFF
        }
    }

    /**
     * 崩溃留痕。
     *
     * 崩溃日志只有 adb 能看，而多数人手机上没开 adb —— 出问题时只能靠"会闪退"这种描述，
     * 排查全靠猜。这里在崩溃瞬间把栈写到私有目录，下次打开 App 直接把栈显示出来、
     * 可长按复制。代价只有一次文件写入，不影响正常流程，也不接管系统原有的崩溃处理。
     */
    private fun installCrashLogger() {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            try {
                val text = buildString {
                    append("time=")
                    append(
                        java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.US)
                            .format(java.util.Date()),
                    )
                    append("\ndevice=")
                    append(android.os.Build.MANUFACTURER).append(' ')
                    append(android.os.Build.MODEL)
                    append(" / API ").append(android.os.Build.VERSION.SDK_INT)
                    append("\nthread=").append(thread.name)
                    append("\n\n")
                    append(android.util.Log.getStackTraceString(error).take(8000))
                }
                java.io.File(filesDir, CRASH_FILE).writeText(text)
            } catch (_: Throwable) {
            }
            if (previous != null) {
                previous.uncaughtException(thread, error)
            } else {
                android.os.Process.killProcess(android.os.Process.myPid())
                kotlin.system.exitProcess(10)
            }
        }
    }

    companion object {
        /** 最近一次崩溃的栈；下次启动时由 MainActivity 读取并展示后删除 */
        const val CRASH_FILE = "last_crash.txt"

        lateinit var instance: App
            private set
    }
}
