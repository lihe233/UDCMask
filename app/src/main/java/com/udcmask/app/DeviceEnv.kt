package com.udcmask.app

import android.content.Context
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.os.Build
import android.view.Display
import android.view.Surface

object DeviceEnv {

    fun screenSize(ctx: Context): Point {
        val p = Point()
        try {
            val dm = ctx.getSystemService(DisplayManager::class.java)
            val d = dm.getDisplay(Display.DEFAULT_DISPLAY)
            @Suppress("DEPRECATION")
            d.getRealSize(p)
        } catch (t: Throwable) {
            val dm = ctx.resources.displayMetrics
            p.set(dm.widthPixels, dm.heightPixels)
        }
        return p
    }

    fun rotation(ctx: Context): Int = try {
        val dm = ctx.getSystemService(DisplayManager::class.java)
        dm.getDisplay(Display.DEFAULT_DISPLAY).rotation
    } catch (t: Throwable) {
        Surface.ROTATION_0
    }

    fun isLandscape(ctx: Context): Boolean {
        val r = rotation(ctx)
        return r == Surface.ROTATION_90 || r == Surface.ROTATION_270
    }

    fun density(ctx: Context): Float = ctx.resources.displayMetrics.density

    fun deviceName(): String {
        val m = Build.MANUFACTURER ?: ""
        val model = Build.MODEL ?: ""
        return if (model.startsWith(m, true)) model else "$m $model"
    }

    fun spec(ctx: Context): String {
        val p = screenSize(ctx)
        return "${p.x}×${p.y} · ${density(ctx).let { if (it == it.toInt().toFloat()) it.toInt().toString() else String.format("%.2f", it) }}x · Android ${Build.VERSION.RELEASE}"
    }
}
