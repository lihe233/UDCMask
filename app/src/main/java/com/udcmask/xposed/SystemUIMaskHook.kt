package com.udcmask.xposed

import android.app.Application
import android.os.Handler
import android.os.Looper
import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage

/**
 * LSPosed 入口。
 *
 * 只 hook SystemUI 一个进程：在 SystemUIApplication.onCreate 之后延迟挂上遮罩窗口。
 * 这样遮罩属于 SystemUI 进程，只要系统界面活着就一直在，
 * 完全不受"清理后台""省电策略"影响 —— 这是六种策略里最稳的一条路。
 */
class SystemUIMaskHook : IXposedHookLoadPackage {

    override fun handleLoadPackage(lpparam: XC_LoadPackage.LoadPackageParam) {
        if (lpparam.packageName != "com.android.systemui") return
        val loader = lpparam.classLoader ?: return
        XposedBridge.log("[UDCMask] loading into SystemUI")

        val callback = object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                val app = param.thisObject as? Application ?: return
                // SystemUI 启动早期不要抢窗口，等它把基础界面搭好
                Handler(Looper.getMainLooper()).postDelayed({
                    try {
                        SystemUIMask.attach(app)
                    } catch (t: Throwable) {
                        XposedBridge.log("[UDCMask] attach failed: $t")
                    }
                }, 4000L)
            }
        }

        // 不同 ROM 的类名略有差异，逐个尝试
        val candidates = listOf(
            "com.android.systemui.SystemUIApplication",
            "com.android.systemui.SystemUIApplication\$Companion",
        )
        for (cls in candidates) {
            try {
                XposedHelpers.findAndHookMethod(cls, loader, "onCreate", callback)
                XposedBridge.log("[UDCMask] hooked $cls")
                return
            } catch (t: Throwable) {
                // 继续尝试下一个
            }
        }
        XposedBridge.log("[UDCMask] no hook point found, trying fallback")
        // 兜底 1：SystemUIApplication.startServicesIfNeeded
        try {
            XposedHelpers.findAndHookMethod(
                "com.android.systemui.SystemUIApplication",
                loader,
                "startServicesIfNeeded",
                callback,
            )
            XposedBridge.log("[UDCMask] fallback hooked startServicesIfNeeded")
            return
        } catch (t: Throwable) {
            XposedBridge.log("[UDCMask] startServicesIfNeeded hook failed: $t")
        }
        // 兜底 2：直接 hook Application.onCreate（SystemUIApplication 一定会调 super）
        try {
            XposedHelpers.findAndHookMethod(
                "android.app.Application",
                loader,
                "onCreate",
                callback,
            )
            XposedBridge.log("[UDCMask] fallback hooked Application.onCreate")
        } catch (t: Throwable) {
            XposedBridge.log("[UDCMask] Application.onCreate hook failed: $t")
        }
    }
}
