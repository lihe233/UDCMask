package com.udcmask.app.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.camera2.CameraManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.udcmask.app.MaskState
import java.util.Collections

/**
 * 运行期「临时让位」状态源：锁屏/熄屏 + 摄像头占用。
 *
 * 两者都必须运行时注册监听（SCREEN_ON/OFF 静态声明收不到；摄像头占用只有系统回调能知道），
 * 所以在 [start] 里一次性挂上，进程活着就一直监听。
 *
 * - 熄屏：屏幕不显示内容，遮罩留着没意义；亮屏时按当前是否锁屏再判一次。
 * - 摄像头占用：任何 App（人脸解锁、自拍、视频通话，也包括我们自己的测量页）打开摄像头时，
 *   系统会把挖孔那块屏关黑让光透过，遮罩若继续盖着就挡住取景 —— 临时隐藏，释放后恢复。
 */
object ScreenStateWatcher {

    private const val TAG = "UDCMask-Watcher"
    private val handler = Handler(Looper.getMainLooper())

    private var screenRegistered = false
    private var cameraRegistered = false
    private var initialApplied = false
    private var retries = 0
    private const val MAX_RETRIES = 3

    private val openCameras = Collections.synchronizedSet(HashSet<String>())

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                Intent.ACTION_SCREEN_OFF -> MaskState.setScreenOff(true)
                Intent.ACTION_SCREEN_ON -> {
                    // 亮屏时若还在锁屏，仍算"屏幕不显示我们的内容"，先置 false 再用 keyguard 覆写
                    MaskState.setScreenOff(isKeyguardLocked(context))
                }
                Intent.ACTION_USER_PRESENT -> MaskState.setScreenOff(false) // 用户解锁
            }
        }
    }

    /**
     * 相机可用性回调：系统里任何进程占用某颗摄像头 → 我们这侧收到 [onCameraUnavailable]；
     * 释放 → [onCameraAvailable]。人脸解锁 / 自拍 / 视频通话都会走这条，不需要截图。
     * 用 set 记住被占用的 id，全部释放后才恢复，避免多摄设备误判。
     */
    private val cameraCallback = object : CameraManager.AvailabilityCallback() {
        override fun onCameraUnavailable(cameraId: String) {
            openCameras.add(cameraId)
            MaskState.setCameraInUse(true)
        }

        override fun onCameraAvailable(cameraId: String) {
            openCameras.remove(cameraId)
            // 只有全部摄像头都释放才恢复，避免一个还没关就提前把遮罩盖回去
            if (openCameras.isEmpty()) MaskState.setCameraInUse(false)
        }
    }

    fun start(ctx: Context) {
        val app = ctx.applicationContext ?: ctx
        if (screenRegistered && cameraRegistered) {
            if (!initialApplied) {
                initialApplied = true
                MaskState.setScreenOff(isKeyguardLocked(app))
            }
            return
        }

        if (!screenRegistered) {
            try {
                val filter = IntentFilter().apply {
                    addAction(Intent.ACTION_SCREEN_OFF)
                    addAction(Intent.ACTION_SCREEN_ON)
                    addAction(Intent.ACTION_USER_PRESENT)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    app.registerReceiver(screenReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
                } else {
                    app.registerReceiver(screenReceiver, filter)
                }
                screenRegistered = true
            } catch (t: Throwable) {
                Log.w(TAG, "register screen receiver failed: $t")
            }
        }

        if (!cameraRegistered) {
            try {
                val mgr = app.getSystemService(Context.CAMERA_SERVICE) as? CameraManager
                if (mgr != null) {
                    mgr.registerAvailabilityCallback(cameraCallback, handler)
                    cameraRegistered = true
                }
            } catch (t: Throwable) {
                Log.w(TAG, "register camera callback failed: $t")
            }
        }

        // 初始化当前锁屏状态：进程可能在锁屏时被拉起，
        // 不主动查一次的话会默认 screenOff=false，遮罩在锁屏界面上多画一会儿
        if (!initialApplied) {
            initialApplied = true
            MaskState.setScreenOff(isKeyguardLocked(app))
        }
        // 某一路注册失败时短暂重试，不要因为一次瞬时异常永久丢掉锁屏/相机让位
        if ((!screenRegistered || !cameraRegistered) && retries < MAX_RETRIES) {
            retries++
            handler.postDelayed({ try { start(app) } catch (_: Throwable) {} }, 5000L)
        }
    }

    private fun isKeyguardLocked(ctx: Context): Boolean = try {
        val km = ctx.getSystemService(Context.KEYGUARD_SERVICE)
            as? android.app.KeyguardManager
        km?.isKeyguardLocked == true
    } catch (_: Throwable) {
        false
    }
}
