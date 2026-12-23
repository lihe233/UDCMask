package com.udcmask.app

import android.content.ContentProvider
import android.content.ContentValues
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Binder
import android.os.Build
import android.os.Bundle
import android.os.Process
import com.udcmask.core.MaskConfig

/**
 * 只读配置出口。
 *
 * LSPosed 模块运行在 SystemUI 进程里，通过
 * content://com.udcmask.app.mask/config 读取实时配置；
 * 主 App 每次改动后会 notifyChange，模块注册 ContentObserver 即可同步。
 *
 * 这里只暴露"遮罩几何 + 颜色"，不含任何用户隐私数据。
 *
 * **访问控制**：provider 必须 exported（SystemUI 是另一个 uid），但又不能对
 * 任意第三方 App 开放 —— 否则任何一个装了的 App 都能读到你的屏幕尺寸和
 * 遮罩位置。不能加自定义签名权限：SystemUI 不会持有我们的签名，加了就把
 * LSPosed 通道直接掐死。所以改成运行时按调用方 uid 判断：
 *   · 自己 / root / system(1000)
 *   · 调用方是系统应用（FLAG_SYSTEM 或 FLAG_UPDATED_SYSTEM_APP）
 * SystemUI 正是系统应用；普通第三方 App 一律拒绝。
 */
class MaskProvider : ContentProvider() {

    private companion object {
        /** 对外固定的列集合：任何一条早退分支都必须返回同一套列，模块按列名取值 */
        val COLUMNS = arrayOf("json", "orientation", "width", "height", "version", "allow")

        /** 零行的空游标：调用方 moveToFirst() 失败即退回「遮罩关闭」 */
        fun emptyCursor(): MatrixCursor = MatrixCursor(COLUMNS)
    }

    override fun onCreate(): Boolean {
        // ContentProvider.onCreate 早于 Application.onCreate：SystemUI 若在这个窗口来 query，
        // MaskState.channel 会读 ConfigStore 的 SharedPreferences —— 没初始化会在 Binder 线程
        // 抛 UninitializedPropertyAccessException（未捕获会直接带走进程）。这里幂等补一次。
        //
        // 但开机未解锁（CE 存储不可用）时绝不能初始化：LSPosed 模块挂在 SystemUI 里，
        // 开机解锁前就会来查本 provider，把进程提前拉起来；此时读写 SharedPreferences
        // 只会读到空配置，随后按首次运行写回默认值会把用户真实配置覆盖掉。
        // 未解锁时留给 App.initWithStorage() 在解锁后处理，这里保持不碰存储。
        try {
            context?.let { ConfigStore.init(it) }
        } catch (_: Throwable) {
        }
        return true
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor {
        if (!callerTrusted()) {
            // 不抛异常：调用方（比如被注入的 SystemUI）拿不到行就会退回「遮罩关闭」，
            // 抛异常反而可能把宿主的 ContentObserver 链路打断
            return emptyCursor()
        }
        val size = DeviceEnv.screenSize(context ?: return emptyCursor())
        // 配置本身不落盘 testBackdrop/appForeground；LSPosed 模块在 SystemUI 进程里
        // 只看 provider 这一份：App 在前台时把 enabled 置 false 让它让位，
        // 行为与 A/B 悬浮层的 suppressed 一致，避免 LSP 遮罩盖住 App 自己的界面。
        // Provider 可能早于 Application.onCreate 被查询：init 之前 config 还是默认的
        // enabled=true 黑色遮罩，绝不能交出去（等 init 后 notifyChange 再重读）。
        val ready = MaskState.initialized
        val raw = if (ready) MaskState.config else MaskConfig(enabled = false)
        // 只有主 App 当前明确选中 C 通道（LSPosed）时才把"可绘制"配置交出去；
        // 通道为 OFF / A / B、或 App 在前台需要让位时，一律交 disabled + 无测试底色。
        // 这样即使 SystemUI 里还驻留着旧版模块（不认 allow 列），也绝不会在 App 界面
        // 或桌面上铺出遮罩/灰色测试底色。
        val allowDraw = ready && MaskState.channel == MaskState.CHANNEL_LSP &&
            !MaskState.temporarilySuppressed()
        val drawCfg = if (allowDraw) {
            raw.copy(testBackdrop = 0)
        } else {
            raw.copy(enabled = false, testBackdrop = 0, showGuides = false)
        }
        val c = MatrixCursor(COLUMNS)
        c.addRow(
            arrayOf(
                drawCfg.toRuntimeJson(),
                if (MaskState.landscape) "landscape" else "portrait",
                size.x,
                size.y,
                1,
                // LSPosed 模块只在 App 选中「F · LSPosed」通道时绘制，
                // 避免 A/B 和 SystemUI 两层同时画导致颜色叠深。
                if (allowDraw) 1 else 0,
            ),
        )
        return c
    }

    override fun getType(uri: Uri): String = "application/vnd.udcmask.config"

    /**
     * LSPosed 模块心跳：模块在 SystemUI 里把遮罩窗口真正挂上后，每 60 秒调一次
     * `call("xposed_ping")`。只有 SystemUI 等受信任调用方可以写。
     */
    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        if (method == "xposed_ping") {
            if (callerTrusted()) {
                MaskState.noteXposedPing(extras?.getString("v"), extras?.getString("b"))
                return Bundle().apply { putBoolean("ok", true) }
            }
            return Bundle().apply { putBoolean("ok", false) }
        }
        return super.call(method, arg, extras)
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?,
    ): Int = 0

    /** 自己 / root / system，或者调用方是系统应用（SystemUI 就在这里） */
    private fun callerTrusted(): Boolean {
        val uid = try {
            Binder.getCallingUid()
        } catch (t: Throwable) {
            return false
        }
        if (uid == Process.myUid() || uid == Process.ROOT_UID || uid == Process.SYSTEM_UID) return true
        val pm = context?.packageManager ?: return false
        val pkgs = try {
            pm.getPackagesForUid(uid)
        } catch (t: Throwable) {
            null
        } ?: return false
        for (p in pkgs) {
            // 显式放行 SystemUI：LSPosed 模块就是跑在它里面的。
            // 正常 ROM 上 SystemUI 一定是系统应用（下面的 FLAG_SYSTEM 就能放过），
            // 这里再按包名兜一层，避免个别 ROM 的标志位不标准导致遮罩静默失效。
            if (p == "com.android.systemui") return true
            val flags = try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    pm.getApplicationInfo(p, PackageManager.ApplicationInfoFlags.of(0)).flags
                } else {
                    @Suppress("DEPRECATION")
                    pm.getApplicationInfo(p, 0).flags
                }
            } catch (t: Throwable) {
                continue
            }
            if (flags and (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0) {
                return true
            }
        }
        return false
    }
}
