package com.udcmask.app.service

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.RectF
import android.hardware.HardwareBuffer
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Display
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import com.udcmask.app.ConfigStore
import com.udcmask.app.DeviceEnv
import com.udcmask.app.MaskState
import com.udcmask.core.MaskConfig
import java.util.concurrent.Executors
import kotlin.math.max
import kotlin.math.min

/**
 * 通道 B：无障碍服务 + TYPE_ACCESSIBILITY_OVERLAY。
 *
 * 优点：不需要悬浮窗权限，且悬浮层位于几乎所有应用之上（包括全屏应用）；
 * 缺点：Android 会把无障碍服务当成"高耗电/高权限"组件，部分 ROM 锁屏或清理时会断开。
 * 因此这里配合主 App 的看门狗与 WRITE_SECURE_SETTINGS 自动恢复（Root/ADB/Shizuku 授予后）。
 */
class MaskAccessibilityService : AccessibilityService() {

    private var window: MaskWindow? = null

    private val listener: (MaskConfig) -> Unit = { syncVisibility() }

    /**
     * 自动取色：低频截屏，取「遮罩框外邻域」的真实屏色，
     * 供运行期「OLED 暗场抑制」判断当前画面是否纯黑
     * （常驻遮罩下没有测试底色，只有拿到实测屏色才知道画面是不是纯黑）。
     * 不参与标定 —— 标定一律用色卡上的测试底色。
     * 默认关闭；连续失败 3 次自动停，
     * 因为 FLAG_SECURE 窗口（银行/视频 DRM）会被系统直接拒绝截图。
     */
    private val sampleHandler = Handler(Looper.getMainLooper())
    /** 解绑后的本地自动回连：同一时刻只留一个待执行任务，重连后立刻作废 */
    private var reviveToken = 0
    private var pendingRevive: Runnable? = null
    private var sampleFailures = 0
    private var sampleBusy = false
    /** 本次取色的发起时刻。takeScreenshot 的回调并不保证会到（见 [SAMPLE_TIMEOUT_MS]） */
    private var sampleStartedAt = 0L
    /**
     * 取色请求序号：超时后把旧请求作废。
     * 个别 ROM 超时后才补发上一次的 onSuccess；不核对序号的话，迟到回调会把新请求的
     * sampleBusy 清成 false（导致并发截图），还会拿过期的屏色覆盖当前值。
     */
    private var sampleSeq = 0
    /** 当前在途取色的超时兜底任务（按请求独立排，不依赖周期轮询） */
    private var sampleTimeoutTask: Runnable? = null
    /** 连续失败后的冷却截止时刻：失败不永久关开关，暂停一会儿自动重试 */
    private var retryAt = 0L

    /** 自适应间隔：画面稳定就拉长（省电），一变化就缩回最快档（保亮度跟手） */
    private var stableRounds = 0
    private var lastSampledBg: Int? = null

    /** 两帧底色的最大通道差；≤ 阈值视为"画面没动" */
    private fun colorDiff(a: Int, b: Int): Int = max(
        max(kotlin.math.abs(((a shr 16) and 255) - ((b shr 16) and 255)),
            kotlin.math.abs(((a shr 8) and 255) - ((b shr 8) and 255))),
        kotlin.math.abs((a and 255) - (b and 255)),
    )
    /**
     * 截图回调用的执行器。
     *
     * 以前是每截一帧就 `Executors.newSingleThreadExecutor()` 建一个新的、而且从不 shutdown：
     * 自动取色的默认间隔是 1.8s，挂着跑一小时就是 2000 个常驻线程，进程直接被拖死。
     * 现在整个服务共用一个，服务销毁时一起收掉。
     */
    private val shotExecutor = Executors.newSingleThreadExecutor()
    private val sampleTask = object : Runnable {
        override fun run() {
            if (instance !== this@MaskAccessibilityService) return
            val enabled = try { ConfigStore.autoSampleScreen } catch (t: Throwable) { false }
            // 只在"遮罩确实需要按屏色工作"时才取色，省掉无谓截图：
            //  - 熄屏 / 摄像头占用 / 本 App 前台操作 / 校准页：遮罩要么隐藏、要么用测试底色，实测屏色用不上；
            //  - 暗场抑制关闭时：底色也不参与渲染，取了没用。
            val idle = MaskState.screenOff || MaskState.cameraInUse || MaskState.calibration ||
                MaskState.appForeground || !MaskState.config.darkSuppress
            val now = System.currentTimeMillis()
            if (enabled && !idle && sampleFailures < 3 && !sampleBusy && now >= retryAt) {
                startSampleNow()
                return
            }
            // 不取样时按内部节奏轮询：自动取色关闭 8s 看一次开关；
            // 在途请求由回调/超时负责排下一次；冷却等 retryAt；
            // 空闲态用隐藏下限避免用户把间隔设成 1ms 时在暂停状态空转
            val delay = when {
                !enabled -> DISABLED_POLL_MS
                sampleBusy -> return
                retryAt > now -> retryAt - now
                else -> IDLE_POLL_MIN_MS
            }
            scheduleSampleTask(delay)
        }
    }

    /**
     * 发起一帧取色。
     *
     * 下一帧不在发起时就排时间，而是等本帧计算并 setScreenSample() 真正生效后再排：
     * 间隔设得比截图+解析+应用耗时还小时，实际自动顺延到上一帧生效之后，
     * 避免旧结果与下一帧互相覆盖/抵消。顺延后的实际时长不显示给用户。
     */
    private fun startSampleNow() {
        sampleBusy = true
        sampleStartedAt = System.currentTimeMillis()
        val seq = ++sampleSeq
        val rect = try { MaskState.config.rect(RectF()) } catch (t: Throwable) { RectF() }
        // 单帧超时兜底：回调丢失时清 busy、作废迟到回调并继续按正常间隔排下一帧
        val timeout = Runnable {
            if (instance !== this@MaskAccessibilityService) return@Runnable
            if (!sampleBusy || seq != sampleSeq) return@Runnable
            val started = sampleStartedAt
            sampleBusy = false
            sampleStartedAt = 0L
            sampleSeq++
            sampleTimeoutTask = null
            val enabled = try { ConfigStore.autoSampleScreen } catch (_: Throwable) { false }
            if (enabled) noteSampleFailure("截图回调超时（${SAMPLE_TIMEOUT_MS / 1000} 秒无响应）")
            val elapsed = (System.currentTimeMillis() - started.coerceAtLeast(1L)).coerceAtLeast(0L)
            scheduleSampleTask(nextSampleDelay(elapsed))
        }
        sampleTimeoutTask?.let { sampleHandler.removeCallbacks(it) }
        sampleTimeoutTask = timeout
        sampleHandler.postDelayed(timeout, SAMPLE_TIMEOUT_MS)

        var done = false
        sampleScreen(rect) { s, err ->
            // 已被超时作废的旧请求：直接丢掉，不能碰当前这轮的 sampleBusy
            if (seq != sampleSeq) return@sampleScreen
            // 个别 ROM 在 onFailure 之后还会补一次 onSuccess，只认第一次
            if (done) return@sampleScreen
            done = true
            sampleHandler.removeCallbacks(timeout)
            if (sampleTimeoutTask === timeout) sampleTimeoutTask = null
            val started = sampleStartedAt
            sampleBusy = false
            sampleStartedAt = 0L
            // 请求飞行期间用户已关掉自动取色：不要把旧结果/失败文案写回状态
            if (!ConfigStore.autoSampleScreen) {
                scheduleSampleTask(DISABLED_POLL_MS)
                return@sampleScreen
            }
            if (s == null) {
                noteSampleFailure(err.ifEmpty { "未知原因" })
            } else {
                sampleFailures = 0
                // 实测屏色喂给运行期暗场抑制（常驻遮罩下唯一的屏色来源）。
                // 「按画面自动改参数」的旧三维拟合已删除，曲线只在用户主动应用时生效。
                MaskState.setScreenSample(s.bg, s.comp)
                // 自适应节奏：底色几乎没变＝画面静止，按用户设定的基础间隔逐级放慢；
                // 一变就缩回最快档。用户可关掉「静止自动放慢」严格按设定间隔采样。
                val prev = lastSampledBg
                lastSampledBg = s.bg
                if (prev != null && colorDiff(prev, s.bg) <= STABLE_DIFF) {
                    stableRounds = (stableRounds + 1).coerceAtMost(2)
                } else {
                    stableRounds = 0
                }
                // 只显示用户设定的间隔；内部顺延时长不展示
                MaskState.noteAutoSample(
                    "已启用 · 每 ${ConfigStore.sampleIntervalMs}ms · 底色 #${Integer.toHexString(s.bg)}",
                )
            }
            val elapsed = (System.currentTimeMillis() - started.coerceAtLeast(1L)).coerceAtLeast(0L)
            scheduleSampleTask(nextSampleDelay(elapsed))
        }
    }

    /** 等本帧生效后，下一帧还要等多久：max(用户间隔 - 本轮耗时, 0)，冷却期另算 */
    private fun nextSampleDelay(elapsed: Long): Long {
        val now = System.currentTimeMillis()
        val enabled = try { ConfigStore.autoSampleScreen } catch (_: Throwable) { false }
        if (!enabled) return DISABLED_POLL_MS
        if (retryAt > now) return maxOf(retryAt - now, 1L)
        return (effectiveIntervalMs() - elapsed).coerceAtLeast(0L)
    }

    private fun scheduleSampleTask(delayMs: Long) {
        if (instance !== this@MaskAccessibilityService) return
        sampleHandler.removeCallbacks(sampleTask)
        sampleHandler.postDelayed(sampleTask, delayMs.coerceAtLeast(0L))
    }

    /** 当前采样间隔：用户设定值 × 静止放慢倍率（可关自适应）；实测耗时不展示 */
    private fun effectiveIntervalMs(): Long {
        val base = try { ConfigStore.sampleBaseIntervalMs() } catch (t: Throwable) { SAMPLE_INTERVAL_FAST }
        val adaptive = try { ConfigStore.sampleAdaptive } catch (t: Throwable) { true }
        val mult = if (adaptive) when (stableRounds) {
            0 -> 1L
            1 -> 2L
            else -> 4L
        } else 1L
        return (base * mult).coerceAtLeast(1L)
    }

    /**
     * 记一次取色失败；连续 3 次只暂停 30 秒再自动重试。
     *
     * 以前这里直接 setAutoSample(false) 把开关持久化关掉：进一次 FLAG_SECURE 页面
     * （银行/部分视频）或偶发超时，就会悄悄把用户打开的「实时精算」永久关掉，
     * 表现为「有时候会失败」。现在保持开关开启，冷却后自行恢复。
     */
    private fun noteSampleFailure(why: String) {
        sampleFailures++
        if (sampleFailures >= 3) {
            sampleFailures = 0
            retryAt = System.currentTimeMillis() + RETRY_COOLDOWN_MS
            MaskState.noteAutoSample(
                "连续 3 次取色失败（$why）：暂停 ${RETRY_COOLDOWN_MS / 1000} 秒后自动重试",
            )
        } else {
            MaskState.noteAutoSample("取色失败：$why（$sampleFailures/3）")
        }
    }

    fun kickNow(reset: Boolean) {
        if (reset) {
            sampleFailures = 0
            retryAt = 0L
            stableRounds = 0
            lastSampledBg = null
        }
        scheduleSampleTask(0L)
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        // 重连成功了：上一次解绑排的延迟回连必须作废，否则会对新绑定再拉一次
        cancelPendingRevive()
        instance = this
        MaskState.addListener(listener)
        syncVisibility()
        sampleHandler.removeCallbacks(sampleTask)
        sampleTimeoutTask?.let { sampleHandler.removeCallbacks(it) }
        sampleTimeoutTask = null
        sampleSeq++
        sampleBusy = false
        sampleStartedAt = 0L
        scheduleSampleTask(0L)
        // 服务重新连上（首次或断开后被系统重绑）：让界面把"已断开"改回"正在跑"
        MaskState.notifyChannelStateChanged()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // 不读取任何窗口内容，只借无障碍通道挂一个悬浮层
    }

    override fun onInterrupt() {
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        MaskState.reloadForCurrentRotation()
        syncVisibility()
    }

    override fun onUnbind(intent: Intent?): Boolean {
        teardown()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        // 只有真正销毁才收执行器：onUnbind 之后系统可能用同一个实例重新绑定
        teardown(shutdownExecutor = true)
        super.onDestroy()
    }

    private fun cancelPendingRevive() {
        reviveToken++
        pendingRevive?.let { sampleHandler.removeCallbacks(it) }
        pendingRevive = null
    }

    private fun teardown(shutdownExecutor: Boolean = false) {
        sampleHandler.removeCallbacks(sampleTask)
        sampleTimeoutTask?.let { sampleHandler.removeCallbacks(it) }
        sampleTimeoutTask = null
        // 作废正在飞行的截图请求：解绑/销毁后迟到的 onSuccess 不能再更新屏色或踩 sampleBusy
        sampleSeq++
        sampleBusy = false
        sampleStartedAt = 0L
        cancelPendingRevive()
        if (shutdownExecutor) {
            try {
                shotExecutor.shutdownNow()
            } catch (t: Throwable) {
            }
        }
        if (instance === this) instance = null
        MaskState.removeListener(listener)
        window?.hide()
        window = null
        // 服务被系统断开时，通道设置还停在「无障碍」，但屏幕上已经没有东西了。
        // 以前这种情况界面继续显示"已常驻"，用户以为坏了。这里做两件事：
        //   1. 立刻刷新 UI（channelLive() 会变成 false，界面改显示"已断开"）
        //   2. 几秒后让看门狗试一次自动救回（有 Root / Shizuku 时才有效）
        if (MaskState.channel == MaskState.CHANNEL_ACCESSIBILITY) {
            MaskState.notifyChannelStateChanged()
            Watchdog.schedule(this, 4000L)
            // 不依赖闹钟（可能被系统延后）：1.5 秒后本地直接试一次强制重绑
            val token = reviveToken
            val r = Runnable {
                pendingRevive = null
                if (token != reviveToken) return@Runnable
                try {
                    if (MaskState.config.enabled &&
                        MaskState.channel == MaskState.CHANNEL_ACCESSIBILITY &&
                        !isRunning() &&
                        com.udcmask.app.priv.Priv.canReviveNow(applicationContext)
                    ) {
                        PrivilegeBridge.reviveAccessibilityAsync(applicationContext)
                    }
                } catch (_: Throwable) {
                }
            }
            pendingRevive = r
            sampleHandler.postDelayed(r, 1500L)
        }
    }

    private fun syncVisibility() {
        val want = MaskState.config.enabled && MaskState.channel == MaskState.CHANNEL_ACCESSIBILITY
        val w = window ?: if (want) MaskWindow(this).also { window = it } else null
        if (w == null) return
        if (want) {
            if (!w.isShowing) {
                val wm = getSystemService(WindowManager::class.java)
                val ok = w.show(wm, WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY)
                if (!ok) MaskState.setChannel(MaskState.CHANNEL_OFF)
            } else {
                // refresh() 会把 temporarilySuppressed（锁屏/摄像头占用/本 App 前台）
                // 写进 view.suppressed，onDraw 直接 return —— 窗口还在但整层不画。
                w.refresh()
            }
        } else if (w.isShowing) {
            w.hide()
        }
    }


    /**
     * 校色式闭环测量：截一帧屏幕，量出「遮罩中心实际显示的合成色」和
     * 「遮罩外一圈的真实底色」。
     *
     * 关键点：截图拿到的是**所有窗口合成之后**的画面，遮罩本身也在里面，
     * 所以不能拿遮罩框内的像素当底色，必须取框外邻域；框内中心才是合成色 P。
     * 有了 (B, P) 就能把模型预测 P' = B·(1−α)+C·α 跟真机实测对比，
     * 偏了就用实测点去修正拟合曲线——这就是"校色"里的测量环节。
     *
     * 限制：Android 11+ 且无障碍服务已连接；FLAG_SECURE 窗口会被系统拒绝。
     */
    /** 最近一次取色失败的原因，给 UI 显示用 */
    @Volatile
    var lastError: String = ""
        private set

    fun sampleScreen(rect: RectF, cb: (ScreenSample?, String) -> Unit) {
        val main = Handler(Looper.getMainLooper())
        lastError = ""
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            val e = "系统版本低于 Android 11"
            lastError = e
            main.post { cb(null, e) }
            return
        }
        try {
            Log.d(TAG, "takeScreenshot requested, rect=$rect")
            takeScreenshot(
                Display.DEFAULT_DISPLAY,
                shotExecutor,
                object : TakeScreenshotCallback {
                    override fun onSuccess(result: ScreenshotResult) {
                        var hb: HardwareBuffer? = null
                        var soft: Bitmap? = null
                        var err = ""
                        val value = try {
                            val buffer = result.hardwareBuffer
                            hb = buffer
                            val wrapped = Bitmap.wrapHardwareBuffer(buffer, result.colorSpace)
                            Log.d(TAG, "buffer=${buffer.width}x${buffer.height} wrapped=$wrapped colorSpace=${result.colorSpace}")
                            if (wrapped == null) {
                                err = "无法包装截图 buffer"
                                null
                            } else if (wrapped.config == Bitmap.Config.HARDWARE) {
                                // 硬件位图不能直接画进软件 Canvas（部分 ROM/帧会抛
                                // "Software rendering doesn't support hardware bitmaps"，
                                // 表现为偶发取色失败）。先转成软件位图（一次拷贝），再按坐标采样。
                                val sw = try {
                                    wrapped.copy(Bitmap.Config.ARGB_8888, false)
                                } catch (t: Throwable) {
                                    Log.d(TAG, "hardware->software copy failed", t)
                                    null
                                }
                                if (sw == null) {
                                    err = "截图位图转换失败"
                                    null
                                } else {
                                    soft = sw
                                    val (v, e) = measure(sw, rect)
                                    err = e
                                    v
                                }
                            } else {
                                val (v, e) = measure(wrapped, rect)
                                err = e
                                v
                            }
                        } catch (t: Throwable) {
                            err = "截图解析异常：${t.javaClass.simpleName}"
                            Log.d(TAG, "decode failed", t)
                            null
                        } finally {
                            try { soft?.recycle() } catch (t: Throwable) { }
                            try { hb?.close() } catch (t: Throwable) { }
                        }
                        if (value == null && err.isEmpty()) err = "采样区域取不到有效像素"
                        lastError = err
                        val finalErr = err
                        main.post { cb(value, finalErr) }
                    }

                    override fun onFailure(errorCode: Int) {
                        val e = "系统拒绝截图（错误码 $errorCode）"
                        lastError = e
                        Log.d(TAG, "takeScreenshot failed: $errorCode")
                        main.post { cb(null, e) }
                    }
                },
            )
        } catch (t: Throwable) {
            val e = "调用截图失败：${t.javaClass.simpleName} / ${t.message}"
            lastError = e
            Log.d(TAG, "takeScreenshot threw", t)
            main.post { cb(null, e) }
        }
    }

    private fun measure(hw: Bitmap, rect: RectF): Pair<ScreenSample?, String> {
        val size = try { DeviceEnv.screenSize(this) } catch (t: Throwable) {
            return null to "读不到屏幕尺寸"
        }
        if (size.x <= 0 || size.y <= 0) {
            return null to "屏幕尺寸异常"
        }
        Log.d(TAG, "hw=${hw.width}x${hw.height} screen=${size.x}x${size.y} rect=$rect")
        val kx = hw.width.toFloat() / size.x
        val ky = hw.height.toFloat() / size.y
        // 遮罩框 → 位图像素坐标
        val l = rect.left * kx
        val r = rect.right * kx
        val t = rect.top * ky
        val b = rect.bottom * ky
        val w = r - l
        val h = b - t
        val cx = (l + r) / 2f
        val cy = (t + b) / 2f
        if (w < 4f || h < 4f) return null to ""

        // 所有采样窗口（位图像素坐标）：中心 1/3 避开圆角/羽化/抗锯齿 = 纯合成色；
        // 框外左右两条带 = 真实底色。averageColor 内部会自行裁到 [0,width/height)。
        val gap = w * 0.35f
        val bw = w * 0.55f
        val bh = h * 0.6f
        val compBox = floatArrayOf(cx - w / 6f, cy - h / 6f, cx + w / 6f, cy + h / 6f)
        val leftBox = floatArrayOf(l - gap - bw, cy - bh / 2f, l - gap, cy + bh / 2f)
        val rightBox = floatArrayOf(r + gap, cy - bh / 2f, r + gap + bw, cy + bh / 2f)
        val belowBox = floatArrayOf(cx - w / 4f, b + h * 0.3f, cx + w / 4f, b + h * 0.8f)
        fun sample(box: FloatArray) = averageColor(
            hw, box[0], box[1], box[2], box[3],
        )

        val comp = sample(compBox)
        if (comp == null) {
            return null to "遮罩中心取不到像素"
        }
        Log.d(TAG, "center comp=#${Integer.toHexString(comp)}")

        val candidates = ArrayList<Int>()
        sample(leftBox)?.let { candidates += it }
        sample(rightBox)?.let { candidates += it }
        // 靠近屏幕边缘时左右会越界，用下方补一枪
        if (candidates.size < 2) sample(belowBox)?.let { candidates += it }
        if (candidates.isEmpty()) {
            return null to "遮罩外邻域取不到像素"
        }
        Log.d(TAG, "neighbors=${candidates.size} bg=#${Integer.toHexString(candidates[0])}")
        var rr = 0L; var gg = 0L; var bb = 0L
        for (c in candidates) {
            rr += (c shr 16) and 255
            gg += (c shr 8) and 255
            bb += c and 255
        }
        val n = candidates.size
        val bg = android.graphics.Color.rgb(
            (rr / n).toInt().coerceIn(0, 255),
            (gg / n).toInt().coerceIn(0, 255),
            (bb / n).toInt().coerceIn(0, 255),
        )
        return ScreenSample(bg, comp) to ""
    }

    /** 取一块区域的稳健平均色：按亮度排序后丢掉最暗/最亮各 25%，抗图标和文字干扰 */
    private fun averageColor(bmp: Bitmap, l0: Float, t0: Float, r0: Float, b0: Float): Int? {
        if (bmp.isRecycled) return null
        val x0 = max(0, l0.toInt())
        val y0 = max(0, t0.toInt())
        val x1 = min(bmp.width, r0.toInt())
        val y1 = min(bmp.height, b0.toInt())
        if (x1 - x0 < 2 || y1 - y0 < 2) return null
        val step = max(1, min(x1 - x0, y1 - y0) / 20)
        val px = ArrayList<Int>()
        var y = y0
        while (y < y1) {
            var x = x0
            while (x < x1) {
                px += bmp.getPixel(x, y)
                x += step
            }
            y += step
        }
        if (px.isEmpty()) return null
        px.sortBy { ((it shr 16) and 255) + ((it shr 8) and 255) + (it and 255) }
        val from = px.size / 4
        val to = max(from + 1, px.size - px.size / 4)
        var rr = 0L; var gg = 0L; var bb = 0L
        var n = 0
        for (i in from until to) {
            val c = px[i]
            rr += (c shr 16) and 255
            gg += (c shr 8) and 255
            bb += c and 255
            n++
        }
        if (n == 0) return null
        return android.graphics.Color.rgb(
            (rr / n).toInt().coerceIn(0, 255),
            (gg / n).toInt().coerceIn(0, 255),
            (bb / n).toInt().coerceIn(0, 255),
        )
    }

    /** 一次测量的结果：框外真实底色 + 遮罩中心实际合成色 */
    data class ScreenSample(val bg: Int, val comp: Int)

    private val TAG = "UDC-Sample"


    companion object {
        /** 单次取色的超时上限：截图回调不是必然到达的，不能无限等 */
        private const val SAMPLE_TIMEOUT_MS = 6000L

        /** 连续失败后的冷却时间：只是暂停重试，不关用户开关 */
        private const val RETRY_COOLDOWN_MS = 30_000L

        /** 立即触发一次取色（开关切换 / 离开 App 时唤醒服务，不用等轮询） */
        fun kickSampling(reset: Boolean = false) {
            try {
                instance?.kickNow(reset)
            } catch (_: Throwable) {
            }
        }

        /** 自适应取色间隔：画面动用快档，静止逐级拉长省电 */
        private const val SAMPLE_INTERVAL_FAST = 1800L
        /** 空闲/暂停状态下的内部轮询间隔：不展示给用户，防止间隔设到 1ms 时空转，也能及时感知状态恢复 */
        private const val IDLE_POLL_MIN_MS = 1000L
        /** 自动取色关闭时的轮询间隔（只看开关是否被打开，不做任何截图） */
        private const val DISABLED_POLL_MS = 8000L

        /** 连续两帧底色各通道差 ≤ 这个值视为"画面没动" */
        private const val STABLE_DIFF = 3

        @Volatile
        var instance: MaskAccessibilityService? = null
            private set

        fun isRunning(): Boolean = instance != null
    }
}
