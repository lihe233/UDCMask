package com.udcmask.app.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.udcmask.app.MaskState

/**
 * 看门狗回调。
 *
 * 走到这里时应用一定在后台，所以 `startForegroundService` 可能被系统直接拒绝
 * （Android 12+）。被拒的原因记录在 [MaskService.lastStartError]，界面会显示；
 * 这里能做的是：
 *   · 失败就顺带试一次无障碍复活（有 Root/Shizuku 才有效）
 *   · 无论成败都把下一次闹钟排上，别让看门狗自己断了
 */
class WatchdogReceiver : BroadcastReceiver() {

    override fun onReceive(ctx: Context, intent: Intent) {
        val app = ctx.applicationContext as? com.udcmask.app.App
        if (app != null && !app.ensureInitialized()) return
        val ch = MaskState.channel
        // 用户主动停了 / 选了 LSPosed 通道（不需要前台服务）/ 总开关关着：不要再唤醒
        if (ch == MaskState.CHANNEL_OFF || ch == MaskState.CHANNEL_LSP || !MaskState.config.enabled) {
            Watchdog.cancel(ctx)
            return
        }
        if (!MaskService.running) MaskService.start(ctx)
        if (ch == MaskState.CHANNEL_ACCESSIBILITY &&
            !MaskAccessibilityService.isRunning()
        ) {
            // 有 Root/ADB/Shizuku 授权时，自动把无障碍服务重新挂上。
            // 必须走后台线程：su/Shizuku 起子进程是阻塞的，onReceive 里直调会卡主线程。
            PrivilegeBridge.reviveAccessibilityAsync(ctx)
        }
        Watchdog.schedule(ctx)
    }
}
