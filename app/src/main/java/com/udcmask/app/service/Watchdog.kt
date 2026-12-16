package com.udcmask.app.service

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build

/**
 * 轻量看门狗：每 15 分钟自检一次，服务被杀就拉起来。
 * 配合 START_STICKY、前台服务、省电白名单一起用。
 *
 * **为什么尽量用精确闹钟**：
 * Android 12+ 禁止应用在后台启动前台服务，只给少数豁免。豁免名单里明确有一条是
 * 「应用调用了精确闹钟来完成用户请求的操作」，而没有列「非精确闹钟」。
 * 所以这里优先 setExactAndAllowWhileIdle；系统没给精确闹钟权限
 * （canScheduleExactAlarms() == false，Android 14+ 默认如此）时，
 * 退回 setAndAllowWhileIdle —— 那种情况下闹钟回调里拉服务可能被拒，
 * 拒不掉/被拒都会由 [MaskService.lastStartError] 反映到界面。
 *
 * 它不能替代 Root/LSPosed 级别的常驻，但能把"偶发被杀"的恢复时间从
 * "下次手动打开 App"缩短到分钟级。
 */
object Watchdog {

    private const val ACTION_TICK = "com.udcmask.app.WATCHDOG_TICK"
    private const val REQ = 9001
    private const val INTERVAL = 15 * 60 * 1000L

    fun schedule(ctx: Context, delayMs: Long = INTERVAL) {
        val am = ctx.getSystemService(AlarmManager::class.java) ?: return
        val pi = pending(ctx)
        val triggerAt = System.currentTimeMillis() + delayMs
        try {
            if (canUseExact(am)) {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi)
            } else {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi)
            }
        } catch (t: Throwable) {
            // 精确闹钟被拒（权限刚被撤等）时退回非精确，至少还能跑
            try {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi)
            } catch (t2: Throwable) {
            }
        }
    }

    fun cancel(ctx: Context) {
        val am = ctx.getSystemService(AlarmManager::class.java) ?: return
        try {
            am.cancel(pending(ctx))
        } catch (t: Throwable) {
        }
    }

    private fun canUseExact(am: AlarmManager): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            try {
                am.canScheduleExactAlarms()
            } catch (t: Throwable) {
                false
            }
        } else {
            true
        }

    private fun pending(ctx: Context): PendingIntent {
        val i = Intent(ctx, WatchdogReceiver::class.java).setAction(ACTION_TICK)
        return PendingIntent.getBroadcast(
            ctx,
            REQ,
            i,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }
}
