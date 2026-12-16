package com.udcmask.app.service

import android.content.Context
import android.database.ContentObserver
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.WindowManager
import com.udcmask.app.MaskState
import com.udcmask.core.MaskRenderer

/**
 * 悬浮窗宿主。前台服务通道和无障碍通道共用这一层，
 * 只是 [WindowManager.LayoutParams.type] 不同：
 *  - TYPE_APPLICATION_OVERLAY  = 2038（需要悬浮窗权限）
 *  - TYPE_ACCESSIBILITY_OVERLAY = 2032（跟随无障碍服务生命周期，无需悬浮窗权限）
 *
 * 整层始终不可触摸（FLAG_NOT_TOUCHABLE），不影响正常操作手机。
 */
class MaskWindow(private val context: Context) {

    private var wm: WindowManager? = null
    private var view: MaskRenderer? = null

    var windowType: Int = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        private set

    val isShowing: Boolean
        get() = view != null

    private val brightnessObserver = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean) {
            view?.brightnessFactor = readBrightness()
        }
    }

    fun show(manager: WindowManager, type: Int): Boolean {
        if (view != null) {
            refresh()
            return true
        }
        val v = MaskRenderer(context)
        v.autoFit = false
        v.config = MaskState.config
        v.showGuides = MaskState.config.showGuides
        v.brightnessFactor = readBrightness()
        // 常驻悬浮层只画遮罩本体，不铺测试底色（App 顶部条幅已显示同一份底色）
        v.fullScreenBackdrop = false
        v.backdropEnabled = false
        v.suppressed = MaskState.temporarilySuppressed()
        val lp = buildParams(type)
        return try {
            manager.addView(v, lp)
            wm = manager
            view = v
            windowType = type
            registerBrightnessObserver()
            true
        } catch (t: Throwable) {
            view = null
            false
        }
    }

    fun hide() {
        val v = view ?: return
        unregisterBrightnessObserver()
        try {
            wm?.removeViewImmediate(v)
        } catch (t: Throwable) {
            try {
                wm?.removeView(v)
            } catch (_: Throwable) {
            }
        }
        view = null
    }

    fun refresh() {
        val v = view ?: return
        v.config = MaskState.config
        v.showGuides = MaskState.config.showGuides
        v.brightnessFactor = readBrightness()
        // 本 App 在前台就让位：不把自己的界面糊上色块
        v.suppressed = MaskState.temporarilySuppressed()
        v.invalidate()
    }

    private fun buildParams(type: Int): WindowManager.LayoutParams {
        val flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
            WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            type,
            flags,
            PixelFormat.TRANSLUCENT,
        )
        lp.gravity = Gravity.TOP or Gravity.START
        lp.x = 0
        lp.y = 0
        lp.setTitle("UDCMask-Overlay")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            lp.layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            // 不避让状态栏/导航栏/挖孔，保证能覆盖整块屏幕（屏下摄像头常在状态栏区域）
            lp.fitInsetsTypes = 0
            lp.fitInsetsSides = 0
        }
        return lp
    }

    private fun readBrightness(): Float = try {
        val v = Settings.System.getInt(
            context.contentResolver,
            Settings.System.SCREEN_BRIGHTNESS,
            128,
        )
        (v.coerceIn(1, 255)) / 255f
    } catch (t: Throwable) {
        0.5f
    }

    private fun registerBrightnessObserver() {
        try {
            context.contentResolver.registerContentObserver(
                Settings.System.getUriFor(Settings.System.SCREEN_BRIGHTNESS),
                false,
                brightnessObserver,
            )
        } catch (t: Throwable) {
        }
    }

    private fun unregisterBrightnessObserver() {
        try {
            context.contentResolver.unregisterContentObserver(brightnessObserver)
        } catch (t: Throwable) {
        }
    }
}
