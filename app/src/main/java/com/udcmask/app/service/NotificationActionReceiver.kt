package com.udcmask.app.service

import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.udcmask.app.MaskState

class NotificationActionReceiver : BroadcastReceiver() {

    override fun onReceive(ctx: Context, intent: Intent) {
        when (intent.action) {
            NotificationHelper.ACTION_STOP -> {
                MaskState.setChannel(MaskState.CHANNEL_OFF)
                MaskState.setCalibration(false)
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

            NotificationHelper.ACTION_CALIBRATE -> {
                if (MaskState.channel == MaskState.CHANNEL_LSP) {
                    // LSP 层挂在 SystemUI 里，没有可拖动的校准悬浮窗；别让 calibration
                    // 挂在一个永远不会出现的窗口上，提示用户走 A/B 通道
                    try {
                        android.widget.Toast.makeText(
                            ctx.applicationContext,
                            "LSP 通道没有可拖动的校准层，请在「运行」页切到悬浮窗/无障碍后再校准",
                            android.widget.Toast.LENGTH_SHORT,
                        ).show()
                    } catch (_: Throwable) {
                    }
                    return
                }
                if (MaskState.channel == MaskState.CHANNEL_OFF) {
                    MaskState.setChannel(MaskState.CHANNEL_SERVICE)
                }
                if (!MaskState.config.enabled) MaskState.edit { it.enabled = true }
                if (MaskState.channel == MaskState.CHANNEL_SERVICE ||
                    MaskState.channel == MaskState.CHANNEL_ACCESSIBILITY
                ) {
                    MaskService.start(ctx)
                }
                MaskState.setCalibration(true)
            }
        }
    }
}
