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

/**
 * 悬浮窗宿主。前台服务通道和无障碍通道共用这一层，
 * 只是 [WindowManager.LayoutParams.type] 不同：
 *  - TYPE_APPLICATION_OVERLAY  = 2038（需要悬浮窗权限）
 *  - TYPE_ACCESSIBILITY_OVERLAY = 2032（跟随无障碍服务生命周期，无需悬浮窗权限）
 */
class MaskWindow(private val context: Context) {

    private var wm: WindowManager? = null
    private var view: CalibrationOverlayView? = null
    private var params: WindowManager.LayoutParams? = null

    var touchable: Boolean = false
        private set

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
        val v = CalibrationOverlayView(context)
        v.autoFit = false
        v.config = MaskState.config
        v.brightnessFactor = readBrightness()
        val cal = MaskState.calibration && MaskState.config.enabled
        v.calibration = cal
        // 双重保险：只有全屏校准态才允许铺测试底色；普通常驻层只画遮罩本体
        v.fullScreenBackdrop = cal
        v.backdropEnabled = cal
        v.suppressed = MaskState.temporarilySuppressed()
        v.onExitCalibration = {
            MaskState.setCalibration(false)
            setTouchable(false)
        }

        touchable = cal
        val lp = buildParams(type)
        return try {
            manager.addView(v, lp)
            wm = manager
            view = v
            params = lp
            windowType = type
            registerBrightnessObserver()
            true
        } catch (t: Throwable) {
            view = null
            params = null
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
        params = null
    }

    /** 校准模式下窗口需要接收触摸；平时整层穿透，不影响正常使用 */
    fun setTouchable(value: Boolean) {
        val v = view ?: return
        val lp = params ?: return
        val manager = wm ?: return
        val notTouchableSet = (lp.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE) != 0
        // 已经与目标状态一致（含标志位）就直接返回，避免每帧 updateViewLayout
        if (touchable == value && notTouchableSet == !value) return
        touchable = value
        lp.flags = if (value) {
            lp.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
        } else {
            lp.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        }
        try {
            manager.updateViewLayout(v, lp)
        } catch (t: Throwable) {
        }
        val cal = MaskState.calibration && MaskState.config.enabled
        v.calibration = cal
        v.fullScreenBackdrop = cal
        v.backdropEnabled = cal
        v.suppressed = MaskState.temporarilySuppressed()
        v.invalidate()
    }

    fun refresh() {
        val v = view ?: return
        v.config = MaskState.config
        v.brightnessFactor = readBrightness()
        // 只有“校准态 + 总开关开着”才铺全屏底色/收触摸；没启动遮罩时校准态绝不能单独
        // 驱动 backdropEnabled（否则就是整屏被上一次的 testBackdrop 糊住）。
        val cal = MaskState.calibration && MaskState.config.enabled
        v.calibration = cal
        v.fullScreenBackdrop = cal
        v.backdropEnabled = cal
        // 本 App 在前台就整层让位：不把自己的界面糊上色块（顶部条幅已经显示了）
        v.suppressed = MaskState.temporarilySuppressed()
        setTouchable(cal)
    }

    private fun buildParams(type: Int): WindowManager.LayoutParams {
        var flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
            WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED
        if (!(MaskState.calibration && MaskState.config.enabled)) {
            flags = flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        }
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
