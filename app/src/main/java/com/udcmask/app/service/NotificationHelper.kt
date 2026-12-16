package com.udcmask.app.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.os.Build
import com.udcmask.app.MaskState
import com.udcmask.app.R
import com.udcmask.app.ui.MainActivity

object NotificationHelper {

    const val CHANNEL_ID = "mask_status"
    const val NOTIF_ID = 1001

    const val ACTION_STOP = "com.udcmask.app.STOP"
    const val ACTION_CALIBRATE = "com.udcmask.app.CALIBRATE"

    fun createChannel(ctx: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = ctx.getSystemService(NotificationManager::class.java) ?: return
        val ch = NotificationChannel(
            CHANNEL_ID,
            ctx.getString(R.string.notif_channel),
            NotificationManager.IMPORTANCE_MIN,
        )
        ch.description = ctx.getString(R.string.notif_channel_desc)
        ch.setShowBadge(false)
        ch.lockscreenVisibility = Notification.VISIBILITY_SECRET
        nm.createNotificationChannel(ch)
    }

    fun build(ctx: Context, channel: Int): Notification {
        val open = PendingIntent.getActivity(
            ctx,
            1,
            Intent(ctx, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val calibrate = PendingIntent.getBroadcast(
            ctx,
            2,
            Intent(ctx, NotificationActionReceiver::class.java).setAction(ACTION_CALIBRATE),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stop = PendingIntent.getBroadcast(
            ctx,
            3,
            Intent(ctx, NotificationActionReceiver::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val mode = when (channel) {
            MaskState.CHANNEL_ACCESSIBILITY -> "无障碍通道"
            else -> "前台服务通道"
        }
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(ctx, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(ctx)
        }
        return builder
            .setContentTitle(ctx.getString(R.string.notif_title))
            .setContentText("$mode · ${ctx.getString(R.string.notif_text)}")
            .setSmallIcon(R.drawable.ic_stat_mask)
            .setContentIntent(open)
            .setOngoing(true)
            .setShowWhen(false)
            .addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(ctx, R.drawable.ic_stat_mask),
                    "校准",
                    calibrate,
                ).build(),
            )
            .addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(ctx, R.drawable.ic_stat_mask),
                    "停止",
                    stop,
                ).build(),
            )
            .build()
    }
}
