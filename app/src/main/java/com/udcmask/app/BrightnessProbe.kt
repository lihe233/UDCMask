package com.udcmask.app

import android.content.Context
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.provider.Settings

/**
 * 屏幕亮度读取。
 *
 * 读 [Settings.System.SCREEN_BRIGHTNESS] 不需要任何权限，也不联网，
 * 所以"按亮度拟合颜色"这条路在所有机型上都能用。
 *
 * 注意：自动亮度模式下，系统会持续改写这个值，采样时建议先临时关掉自动亮度，
 * 或至少在同一个亮度档位多确认一次。
 */
object BrightnessProbe {

    /**
     * 当前屏幕亮度 0..1（映射自系统的 0..255），**读不到时返回 null**。
     *
     * 读 `Settings.System.SCREEN_BRIGHTNESS` 本身不需要任何权限；但在部分厂商 ROM、
     * 工作资料 / 多用户、或系统设置被限制时会抛异常或压根没有这个键。返回 null 就是
     * 让上层把「亮度拟合」这一维关掉并置灰，而不是偷偷拿 0.5 假装采到了样。
     */
    fun read(ctx: Context): Float? = try {
        val v = Settings.System.getInt(
            ctx.contentResolver,
            Settings.System.SCREEN_BRIGHTNESS,
            -1,
        )
        if (v < 0) null else (v.coerceIn(1, 255)) / 255f
    } catch (t: Throwable) {
        null
    }

    /** 当前屏幕亮度 0..1；读不到时退回 0.5，仅供渲染/读数这类不需要精确采样的地方用 */
    fun screen(ctx: Context): Float = read(ctx) ?: 0.5f

    /** 亮度通道是否可用（决定拟合里的第三维要不要启用） */
    fun available(ctx: Context): Boolean = read(ctx) != null

    /** 给 UI 的一句话诊断 */
    fun status(ctx: Context): String {
        val v = read(ctx)
        return if (v == null) {
            "读不到当前亮度：系统未提供 SCREEN_BRIGHTNESS（厂商限制 / 多用户 / 设置被禁用）。亮度维度已关闭。"
        } else if (autoMode(ctx)) {
            "当前亮度 ${percentText(v)}（系统正在自动亮度，读数会跳；标定前建议先关掉）。读这个值不需要任何权限。"
        } else {
            "当前亮度 ${percentText(v)}。读 Settings.System.SCREEN_BRIGHTNESS 不需要任何权限。"
        }
    }

    /** 系统是否处于自动亮度 */
    fun autoMode(ctx: Context): Boolean = try {
        Settings.System.getInt(
            ctx.contentResolver,
            Settings.System.SCREEN_BRIGHTNESS_MODE,
            Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL,
        ) == Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC
    } catch (t: Throwable) {
        false
    }

    /** 统一两位小数：拟合曲线里的亮度与不透明度不能按整数截断 */
    fun percentText(v: Float): String = String.format("%.2f%%", v * 100f)

    /** 监听亮度变化；返回的 observer 用 [stop] 注销 */
    fun start(ctx: Context, onChange: (Float) -> Unit): ContentObserver? = try {
        val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) {
                onChange(screen(ctx))
            }
        }
        ctx.contentResolver.registerContentObserver(
            Settings.System.getUriFor(Settings.System.SCREEN_BRIGHTNESS),
            false,
            observer,
        )
        observer
    } catch (t: Throwable) {
        null
    }

    fun stop(ctx: Context, observer: ContentObserver?) {
        if (observer == null) return
        try {
            ctx.contentResolver.unregisterContentObserver(observer)
        } catch (t: Throwable) {
        }
    }
}
