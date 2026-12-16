package com.udcmask.app.service

import android.content.Context
import com.udcmask.app.priv.Priv

/** 收口一层，避免 service 包直接依赖 priv 包的具体实现 */
object PrivilegeBridge {

    fun reviveAccessibility(ctx: Context): Boolean = Priv.reviveAccessibility(ctx)

    /**
     * 后台线程版 revive。
     *
     * [reviveAccessibility] 会走 `su` 或 Shizuku 起子进程，是**阻塞**的（单次最长 15 秒）。
     * 在 BroadcastReceiver.onReceive 里直接调 = 主线程卡十几秒，够触发 ANR。
     * [MaskService.fallbackFromOverlay] 早就改成后台线程了，两个 Receiver 一直是直调。
     */
    private val reviving = java.util.concurrent.atomic.AtomicBoolean(false)

    fun reviveAccessibilityAsync(ctx: Context, onDone: ((Boolean) -> Unit)? = null) {
        // 多个广播/界面路径可能并发触发：CAS 保证同一时刻只跑一个重绑流程
        if (!reviving.compareAndSet(false, true)) return
        Thread {
            val ok = try {
                reviveAccessibility(ctx)
            } catch (t: Throwable) {
                false
            } finally {
                reviving.set(false)
            }
            try {
                onDone?.invoke(ok)
            } catch (t: Throwable) {
            }
        }.start()
    }
}
