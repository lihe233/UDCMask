package com.udcmask.xposed

import android.content.Context
import android.database.ContentObserver
import android.net.Uri
import android.os.Handler
import android.os.Looper
import com.udcmask.core.MaskConfig

/**
 * 从主 App 的只读 ContentProvider 拿实时配置。
 * 主 App 每次改动会 notifyChange，这里注册 ContentObserver 就能即时同步。
 */
object ConfigReader {

    private val URI: Uri = Uri.parse("content://com.udcmask.app.mask/config")

    /** 读不到（App 没装/没启动过）时返回"关闭"状态，绝不乱画 */
    fun read(ctx: Context): MaskConfig {
        return try {
            val cursor = ctx.contentResolver.query(URI, null, null, null, null)
            if (cursor == null) return MaskConfig(enabled = false)
            cursor.use {
                if (!it.moveToFirst()) return MaskConfig(enabled = false)
                val idx = it.getColumnIndex("json")
                if (idx < 0) return MaskConfig(enabled = false)
                // 只有 App 当前选中 F·LSPosed 通道（allow=1）才画，避免与 A/B 层叠加
                val allowIdx = it.getColumnIndex("allow")
                if (allowIdx >= 0 && it.getInt(allowIdx) == 0) return MaskConfig(enabled = false)
                // SystemUI 里的常驻遮罩永远不需要“测试底色”：testBackdrop 只是 App 内的
                // 校准工具态，绝不跨进程带进来。清零后即便哪个版本误开了 backdropEnabled，
                // 也不会把测试色整屏铺到桌面上。calibrating 同理：标定工具态下不抑制，
                // 常驻层必须照常抑制，否则纯黑画面会被遮罩点亮。
                MaskConfig.fromJson(it.getString(idx)).copy(testBackdrop = 0, calibrating = false)
            }
        } catch (t: Throwable) {
            MaskConfig(enabled = false)
        }
    }

    fun observe(ctx: Context, onChange: (MaskConfig) -> Unit) {
        try {
            val handler = Handler(Looper.getMainLooper())
            ctx.contentResolver.registerContentObserver(
                URI,
                true,
                object : ContentObserver(handler) {
                    override fun onChange(selfChange: Boolean) {
                        onChange(read(ctx))
                    }
                },
            )
        } catch (t: Throwable) {
        }
    }
}
