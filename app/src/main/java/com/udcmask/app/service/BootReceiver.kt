package com.udcmask.app.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.udcmask.app.MaskState

/**
 * 开机 / 覆盖安装 / 解锁后把遮罩接回来。
 *
 * 只处理三种真能收到的广播（见 Manifest 里的注释）：
 * BOOT_COMPLETED、MY_PACKAGE_REPLACED、USER_PRESENT。
 *
 * 前两者在 AOSP 的「后台启动前台服务」豁免名单里；USER_PRESENT 用来补
 * 「开机后先锁屏、解锁时才真正可用」这一段。
 */
class BootReceiver : BroadcastReceiver() {

    override fun onReceive(ctx: Context, intent: Intent?) {
        val action = intent?.action ?: return
        // 存储未解锁/未初始化时直接返回，绝不拿默认值去覆盖配置
        val app = ctx.applicationContext as? com.udcmask.app.App
        if (app != null && !app.ensureInitialized()) return
        val ch = MaskState.channel
        // LSPosed 通道由 SystemUI 里的模块自己恢复，不需要拉起前台服务；
        // 总开关关着也不偷偷启动。
        if (ch == MaskState.CHANNEL_OFF || ch == MaskState.CHANNEL_LSP || !MaskState.config.enabled) return
        when (action) {
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED,
            Intent.ACTION_USER_PRESENT,
            -> {
                MaskService.start(ctx)
                // 开机后系统有时不会主动重绑无障碍服务，这里补一刀（有 Root/Shizuku 才生效）。
                // 走后台线程：su/Shizuku 是阻塞调用，onReceive 里直调会卡主线程。
                if (ch == MaskState.CHANNEL_ACCESSIBILITY &&
                    !MaskAccessibilityService.isRunning()
                ) {
                    PrivilegeBridge.reviveAccessibilityAsync(ctx)
                }
                Watchdog.schedule(ctx)
            }
        }
    }
}
