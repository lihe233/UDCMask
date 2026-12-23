package com.udcmask.app.service

import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.udcmask.app.MaskState

class NotificationActionReceiver : BroadcastReceiver() {

    override fun onReceive(ctx: Context, intent: Intent) {
        val app = ctx.applicationContext as? com.udcmask.app.App
        if (app != null && !app.ensureInitialized()) return
        when (intent.action) {
            NotificationHelper.ACTION_STOP -> {
                MaskState.setChannel(MaskState.CHANNEL_OFF)
                MaskState.edit { it.enabled = false }
                MaskService.stop(ctx)
                // 停止时也把守护脚本暂停（保留「曾启用」标记，界面重开总开关会装回）
                if (com.udcmask.app.ConfigStore.watchdogWanted) {
                    Thread {
                        try {
                            if (com.udcmask.app.priv.Priv.canReviveNow(ctx)) {
                                com.udcmask.app.priv.Priv.removeWatchdog(markWanted = false)
                            }
                        } catch (_: Throwable) {
                        }
                    }.start()
                }
                try {
                    ctx.getSystemService(NotificationManager::class.java)
                        ?.cancel(NotificationHelper.NOTIF_ID)
                } catch (t: Throwable) {
                }
            }
        }
    }
}
