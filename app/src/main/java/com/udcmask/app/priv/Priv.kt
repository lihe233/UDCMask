package com.udcmask.app.priv

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings

/**
 * 权限与"运行策略"中枢。
 *
 * 支持的提权/常驻路线（按强度从高到低）：
 *  - ROOT      : su 直接改 appops / secure settings / 装看门狗脚本，常驻能力最强
 *  - SHIZUKU   : 借用 Shizuku 的 shell 身份做同样的事，不需要 root
 *  - ADB(一次性): 用户自己粘一条命令，效果与 root 相同但重启后需要重来（除非用 pm grant 持久授权）
 *  - 无障碍     : 免权限但容易被系统回收
 *  - 悬浮窗     : 只需 SYSTEM_ALERT_WINDOW，配合前台服务
 *  - LSPosed   : 独立模块，挂在 SystemUI 里，不受杀后台影响（需装模块 + 重启）
 */
object Priv {

    const val PKG = "com.udcmask.app"
    const val ACC_SVC = "com.udcmask.app.service.MaskAccessibilityService"
    const val WATCHDOG_PATH = "/data/local/tmp/udcmask_watchdog.sh"

    enum class ShellKind { NONE, ROOT, SHIZUKU }

    @Volatile
    private var rootChecked = false

    @Volatile
    private var rootOk = false

    @Volatile
    private var rootProbing = false

    /** 等本次 root 探测结果的回调（主线程投递）：并发调用时追加而不是直接丢弃 */
    private val rootLock = Any()
    private val rootWaiters = ArrayList<(Boolean) -> Unit>()
    /** 串行化真正的 su 探测：不同后台线程同时判 root 时不弹两次授权框 */
    private val probeMutex = Any()

    private fun postRootWaiters(list: List<(Boolean) -> Unit>, ok: Boolean) {
        if (list.isEmpty()) return
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            for (cb in list) {
                try {
                    cb(ok)
                } catch (_: Throwable) {
                }
            }
        }
    }

    /** 启动一次后台探测；若已在探测中则只把回调挂到当前这一轮 */
    private fun startRootProbeLocked() {
        rootProbing = true
        try {
            io.execute {
                try {
                    runProbeLocked(force = true)
                } catch (t: Throwable) {
                    rootChecked = true
                }
                // 置位与摘取回调放在同一把锁里：避免上一轮收尾期间新挂进来的回调
                // 被上一轮结果提前领走，而下一轮完成时又无人可通知
                val waiters: List<(Boolean) -> Unit>
                synchronized(rootLock) {
                    rootProbing = false
                    waiters = rootWaiters.toList()
                    rootWaiters.clear()
                }
                postRootWaiters(waiters, rootOk)
            }
        } catch (t: Throwable) {
            rootProbing = false
            val waiters = synchronized(rootLock) {
                val l = rootWaiters.toList()
                rootWaiters.clear()
                l
            }
            postRootWaiters(waiters, rootOk)
        }
    }

    @Volatile
    private var watchdogOk = false

    private val io = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "udcmask-priv").apply { isDaemon = true }
    }

    // ------------------------------------------------------------------
    // 能力探测
    // ------------------------------------------------------------------

    /**
     * 实际执行 su 探测。[force] = false 时若已有缓存直接复用，
     * 让阻塞式后台线程在别的线程探测期间只等待、不重复起一个 su。
     */
    private fun runProbeLocked(force: Boolean): Boolean = synchronized(probeMutex) {
        if (!force && rootChecked) {
            rootOk
        } else {
            val r = Shell.su("id", 10000)
            val ok = r.out.contains("uid=0")
            rootOk = ok
            rootChecked = true
            ok
        }
    }

    /** 冷启动预热：后台协调探测一次，不阻塞调用线程（无 root 时也不重复弹窗） */
    fun prewarmRoot() {
        synchronized(rootLock) {
            if (!rootChecked && !rootProbing) startRootProbeLocked()
        }
    }

    /**
     * 强制重新探测一次 root（已有缓存为 false 时用）。
     *
     * 首次启动的 su 授权弹窗可能超过探测超时，缓存的 false 会一直留着；
     * 「运行」页进页时调一次这个，拿到 root 后让页面重建显示「一键配置」。
     */
    fun reprobeRootAsync(onProbed: (Boolean) -> Unit) {
        synchronized(rootLock) {
            rootWaiters.add(onProbed)
            if (!rootProbing) startRootProbeLocked()
        }
    }

    /**
     * UI 线程安全：立即返回缓存值；尚未探测时在后台探一次，探完回调到主线程。
     * 这样「运行」页不会因为 su 卡住而假死。
     */
    fun rootAvailable(onProbed: ((Boolean) -> Unit)? = null): Boolean {
        var cachedCallback = false
        var cachedOk = false
        synchronized(rootLock) {
            if (rootProbing) {
                // 正在重新探测：当前缓存可能马上翻转，回调挂到这一轮上
                if (onProbed != null) rootWaiters.add(onProbed)
            } else if (!rootChecked) {
                if (onProbed != null) rootWaiters.add(onProbed)
                startRootProbeLocked()
            } else if (onProbed != null) {
                cachedCallback = true
                cachedOk = rootOk
            }
        }
        if (cachedCallback) {
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                try {
                    onProbed?.invoke(cachedOk)
                } catch (_: Throwable) {
                }
            }
        }
        return rootOk
    }

    fun shizukuAvailable(): Boolean = ShizukuBridge.binderAlive()

    /** 是否有 WRITE_SECURE_SETTINGS（由 Root/ADB/Shizuku 授予后长期有效） */
    fun hasSecureWrite(ctx: Context): Boolean = try {
        ctx.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) ==
            PackageManager.PERMISSION_GRANTED
    } catch (t: Throwable) {
        false
    }

    fun hasOverlay(ctx: Context): Boolean = try {
        Settings.canDrawOverlays(ctx)
    } catch (t: Throwable) {
        false
    }

    fun accessibilityEnabled(ctx: Context): Boolean = try {
        val enabled = Settings.Secure.getInt(
            ctx.contentResolver,
            Settings.Secure.ACCESSIBILITY_ENABLED,
            0,
        ) == 1
        if (!enabled) {
            false
        } else {
            val raw = Settings.Secure.getString(
                ctx.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
            ) ?: ""
            // 系统/ROM 可能存全名，也可能存缩写（com.udcmask.app/.service.…），
            // 直接 contains 全名在缩写写法下会误判为「没开」。统一按 ComponentName 比较。
            raw.split(':').any { flat ->
                val cn = android.content.ComponentName.unflattenFromString(flat.trim())
                cn != null && cn.packageName == PKG && cn.className == ACC_SVC
            }
        }
    } catch (t: Throwable) {
        false
    }

    fun batteryWhitelisted(ctx: Context): Boolean = try {
        val pm = ctx.getSystemService(android.os.PowerManager::class.java)
        pm.isIgnoringBatteryOptimizations(PKG)
    } catch (t: Throwable) {
        false
    }

    /**
     * 自启动 / 后台自启动状态。
     *
     * 系统没有公开查询 API：能查到的是系统 AppOps 里的「自启动」op（MIUI 等放在 op 10008，
     * 部分 ROM 另带 auto_start 字符串 op）；查不到时返回 UNKNOWN（由界面显示中性态），
     * 不再硬编码成「未开启」的黄点 —— 用户明明打开了还一直报黄，就是以前的写法造成的。
     */
    const val AUTO_START_UNKNOWN = -1
    const val AUTO_START_OFF = 0
    const val AUTO_START_ON = 1

    @Volatile
    private var autoStartCached: Int? = null

    @Volatile
    private var autoStartProbing = false

    private val autoStartLock = Any()
    private val autoStartWaiters = ArrayList<() -> Unit>()

    fun clearAutoStartCache() {
        autoStartCached = null
    }

    /**
     * 立即返回当前状态（UI 线程安全）；本地查不到时后台尝试 shell 查询一次，
     * 查到结果后回调 [onProbed]（主线程）让界面刷新。
     */
    fun autoStartStatus(ctx: Context, onProbed: (() -> Unit)? = null): Int {
        val local = detectAutoStartLocal(ctx)
        if (local != AUTO_START_UNKNOWN) {
            autoStartCached = local
            synchronized(autoStartLock) { autoStartWaiters.clear() }
            return local
        }
        autoStartCached?.let { return it }
        synchronized(autoStartLock) {
            if (onProbed != null) autoStartWaiters.add(onProbed)
            if (!autoStartProbing) {
                autoStartProbing = true
                try {
                    io.execute {
                        val r = try {
                            detectAutoStartShell()
                        } catch (_: Throwable) {
                            AUTO_START_UNKNOWN
                        }
                        autoStartCached = r
                        autoStartProbing = false
                        val waiters = synchronized(autoStartLock) {
                            val l = autoStartWaiters.toList()
                            autoStartWaiters.clear()
                            l
                        }
                        if (r != AUTO_START_UNKNOWN && waiters.isNotEmpty()) {
                            android.os.Handler(android.os.Looper.getMainLooper()).post {
                                for (cb in waiters) {
                                    try {
                                        cb()
                                    } catch (_: Throwable) {
                                    }
                                }
                            }
                        }
                    }
                } catch (_: Throwable) {
                    autoStartProbing = false
                    autoStartWaiters.clear()
                }
            }
        }
        return AUTO_START_UNKNOWN
    }

    private fun appOpModeToState(mode: Int): Int = when (mode) {
        android.app.AppOpsManager.MODE_ALLOWED -> AUTO_START_ON
        android.app.AppOpsManager.MODE_IGNORED,
        android.app.AppOpsManager.MODE_ERRORED -> AUTO_START_OFF
        else -> AUTO_START_UNKNOWN
    }

    private fun detectAutoStartLocal(ctx: Context): Int {
        val appOps = try {
            ctx.getSystemService(Context.APP_OPS_SERVICE) as? android.app.AppOpsManager
        } catch (_: Throwable) {
            null
        } ?: return AUTO_START_UNKNOWN
        val uid = android.os.Process.myUid()
        val pkg = ctx.packageName
        // 1) 字符串 op：各 ROM 命名不一，逐个试
        val opNames = listOf("android:auto_start", "AUTO_START", "auto_start", "android:autoStart")
        for (op in opNames) {
            try {
                val mode = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                    appOps.unsafeCheckOpNoThrow(op, uid, pkg)
                } else {
                    @Suppress("DEPRECATION")
                    appOps.checkOpNoThrow(op, uid, pkg)
                }
                val st = appOpModeToState(mode)
                if (st != AUTO_START_UNKNOWN) return st
            } catch (_: Throwable) {
            }
        }
        // 2) 整型 op：MIUI / 部分国产 ROM 把自启动放在 10008
        for (name in listOf("unsafeCheckOpNoThrow", "checkOpNoThrow")) {
            try {
                val m = android.app.AppOpsManager::class.java.getDeclaredMethod(
                    name,
                    Int::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType,
                    String::class.java,
                )
                val mode = (m.invoke(appOps, 10008, uid, pkg) as? Int) ?: continue
                val st = appOpModeToState(mode)
                if (st != AUTO_START_UNKNOWN) return st
            } catch (_: Throwable) {
            }
        }
        return AUTO_START_UNKNOWN
    }

    /** Root / Shizuku 下用 appops 命令查一次；只读、不修改任何设置 */
    private fun detectAutoStartShell(): Int {
        if (shellKindBlocking() == ShellKind.NONE) return AUTO_START_UNKNOWN
        val cmds = listOf(
            "appops get $PKG AUTO_START",
            "cmd appops get $PKG AUTO_START",
            "appops get $PKG android:auto_start",
            "cmd appops get $PKG android:auto_start",
        )
        for (c in cmds) {
            val r = try {
                run(c, 4000)
            } catch (_: Throwable) {
                continue
            }
            val out = r.out.lowercase(java.util.Locale.ROOT)
            if (out.contains("allow")) return AUTO_START_ON
            if (out.contains("ignore") || out.contains("deny") || out.contains("errored")) {
                return AUTO_START_OFF
            }
        }
        return AUTO_START_UNKNOWN
    }

    /** 通知权限（Android 13+ 需要用户允许，否则前台服务通知不显示） */
    fun notificationGranted(ctx: Context): Boolean = try {
        if (android.os.Build.VERSION.SDK_INT < 33) true
        else ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
    } catch (t: Throwable) {
        true
    }

    /** Android 9+ 系统级「后台运行受限」；国产 ROM 还有独立的后台/自启动开关（查不到，给跳转） */
    fun backgroundRestricted(ctx: Context): Boolean = try {
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.P) false
        else ctx.getSystemService(android.app.ActivityManager::class.java)?.isBackgroundRestricted == true
    } catch (t: Throwable) {
        false
    }

    fun isPackageInstalled(ctx: Context, pkg: String): Boolean = try {
        ctx.packageManager.getPackageInfo(pkg, 0)
        true
    } catch (t: Throwable) {
        false
    }

    /** 只在后台线程调用（会同步探测 root） */
    fun shellKindBlocking(): ShellKind = when {
        // 用缓存，避免每条命令都重新 su 一次；未探过才现探（与协调探测共用 probeMutex）
        rootOk || (!rootChecked && runProbeLocked(force = false)) -> ShellKind.ROOT
        shizukuAvailable() && ShizukuBridge.granted() -> ShellKind.SHIZUKU
        else -> ShellKind.NONE
    }

    /** 当前有没有「重新挂上无障碍」的手段（不触发 su 弹窗，只读缓存/权限） */
    fun canReviveNow(ctx: Context): Boolean =
        hasSecureWrite(ctx) || rootOk || (shizukuAvailable() && ShizukuBridge.granted())

    fun run(cmd: String, timeoutMs: Long = 15000): Shell.R = when (shellKindBlocking()) {
        ShellKind.ROOT -> Shell.su(cmd, timeoutMs)
        ShellKind.SHIZUKU -> ShizukuBridge.exec(cmd, timeoutMs)
        ShellKind.NONE -> Shell.R(-4, "没有可用的提权通道（既没有 root，也没有 Shizuku 授权）")
    }

    // ------------------------------------------------------------------
    // 命令集
    // ------------------------------------------------------------------

    /**
     * 开启无障碍服务（保留用户已有的其它无障碍服务）。
     *
     * [rebind] = true 用于「服务已被系统断开后自动复活」：如果设置里本来就写着
     * 我们的服务、accessibility_enabled 也已是 1，再写同样的值系统不会触发
     * 重新绑定；所以先把总开关关一下再开，强制 AccessibilityManagerService 重绑。
     */
    fun accessibilityCommand(rebind: Boolean = false): String {
        val svc = "$PKG/$ACC_SVC"
        val ensure = "CUR=\$(settings get secure enabled_accessibility_services | tr -d '\\r');" +
            "case \"\$CUR\" in *MaskAccessibilityService*) : ;; *) " +
            "if [ \"\$CUR\" = null ] || [ -z \"\$CUR\" ]; then NEW=$svc; else NEW=\"\$CUR:$svc\"; fi;" +
            "settings put secure enabled_accessibility_services \"\$NEW\";; esac;"
        return if (!rebind) {
            ensure + "settings put secure accessibility_enabled 1"
        } else {
            "settings put secure accessibility_enabled 0; sleep 0.3; " + ensure +
                "settings put secure accessibility_enabled 1"
        }
    }

    fun setupCommands(): List<String> = listOf(
        "appops set $PKG SYSTEM_ALERT_WINDOW allow",
        "pm grant $PKG android.permission.WRITE_SECURE_SETTINGS",
        "pm grant $PKG android.permission.POST_NOTIFICATIONS",
        "cmd appops set $PKG RUN_ANY_IN_BACKGROUND allow",
        "cmd deviceidle whitelist +$PKG",
        accessibilityCommand(),
        "am start-foreground-service -n $PKG/.service.MaskService",
    )

    /** 给 ADB 用户看的命令（逐条可粘贴） */
    fun adbCommandText(): String = buildString {
        appendLine("# 1) 授予悬浮窗与设置写入权限（一次性，重启不丢）")
        appendLine("adb shell appops set $PKG SYSTEM_ALERT_WINDOW allow")
        appendLine("adb shell pm grant $PKG android.permission.WRITE_SECURE_SETTINGS")
        appendLine("adb shell cmd appops set $PKG RUN_ANY_IN_BACKGROUND allow")
        appendLine("adb shell cmd deviceidle whitelist +$PKG")
        appendLine()
        appendLine("# 2) 免手动打开无障碍（可选，但保活更稳）")
        appendLine("adb shell settings put secure enabled_accessibility_services $PKG/$ACC_SVC")
        appendLine("adb shell settings put secure accessibility_enabled 1")
        appendLine()
        appendLine("# 3) 启动遮罩")
        appendLine("adb shell am start-foreground-service -n $PKG/.service.MaskService")
    }

    /**
     * 用当前可用的提权通道把上面所有命令跑一遍。
     * Root / Shizuku 下顺带安装保活守护脚本（Root 再写一份开机自启）。
     */
    fun applySetup(): String {
        val kind = shellKindBlocking()
        if (kind == ShellKind.NONE) return "没有可用的提权通道"
        val log = StringBuilder()
        log.appendLine("通道：${if (kind == ShellKind.ROOT) "Root" else "Shizuku"}")
        for (cmd in setupCommands()) {
            val r = run(cmd)
            val short = cmd.substringBefore(" | ").take(64)
            log.appendLine(if (r.ok) "✓ $short" else "· $short  →  ${r.out.trim().take(120)}")
        }
        val wd = installWatchdog()
        log.appendLine("看门狗：$wd")
        return log.toString()
    }

    fun enableAccessibilityViaResolver(ctx: Context, rebind: Boolean = false) {
        val cr = ctx.contentResolver
        val target = "$PKG/$ACC_SVC"
        if (rebind) {
            try {
                Settings.Secure.putInt(cr, Settings.Secure.ACCESSIBILITY_ENABLED, 0)
                Thread.sleep(300)
            } catch (t: Throwable) {
            }
        }
        val cur = Settings.Secure.getString(
            cr,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
        ) ?: ""
        val newValue = when {
            cur.isBlank() || cur == "null" -> target
            cur.contains(target) -> cur
            else -> "$cur:$target"
        }
        Settings.Secure.putString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, newValue)
        Settings.Secure.putInt(cr, Settings.Secure.ACCESSIBILITY_ENABLED, 1)
    }

    /** 看门狗自愈：无障碍被杀后重新挂上（rebind：强制系统重新绑定） */
    fun reviveAccessibility(ctx: Context): Boolean = try {
        if (hasSecureWrite(ctx)) {
            enableAccessibilityViaResolver(ctx, rebind = true)
            true
        } else {
            when (shellKindBlocking()) {
                ShellKind.NONE -> false
                else -> run(accessibilityCommand(rebind = true)).ok
            }
        }
    } catch (t: Throwable) {
        false
    }

    // ------------------------------------------------------------------
    // Root 级看门狗（真正意义上的"杀不死"）
    // ------------------------------------------------------------------

    private fun watchdogScript(): String = listOf(
        "#!/system/bin/sh",
        "# UDCMask keep-alive：每 28 秒自检 App 进程 + 无障碍开关",
        "SVC=$PKG/$ACC_SVC",
        "while true; do",
        "  if ! pm path $PKG >/dev/null 2>&1; then",
        "    rm -f $WATCHDOG_PATH /data/adb/service.d/udcmask_watchdog.sh",
        "    exit 0",
        "  fi",
        "  if ! pidof $PKG >/dev/null 2>&1; then",
        "    am start-foreground-service -n $PKG/.service.MaskService >/dev/null 2>&1",
        "  fi",
        "  CUR=\$(settings get secure enabled_accessibility_services | tr -d '\\r')",
        "  case \"\$CUR\" in",
        "    *MaskAccessibilityService*) ;;",
        "    *) if [ -z \"\$CUR\" ] || [ \"\$CUR\" = \"null\" ]; then NEW=\"\$SVC\"; else NEW=\"\$CUR:\$SVC\"; fi;",
        "       settings put secure enabled_accessibility_services \"\$NEW\";",
        "       settings put secure accessibility_enabled 1 ;;",
        "  esac",
        "  sleep 28",
        "done",
    ).joinToString("\n")

    /**
     * 探测守护脚本进程，返回 PID / 进程标识列表；空 = 没在跑。
     *
     * - 首选 `pgrep -f '[u]dcmask_watchdog.sh'`：它只输出 PID，**只判输出非空**，不拿内容匹配脚本名
     *   （旧代码 `pgrep ... .contains("udcmask_watchdog")` 永远 false，状态一直显示未安装）。
     *   `[u]` 写法保证不会匹配到探测命令自身的命令行。
     * - 没有 pgrep 或输出异常时退回 ps 输出按命令行过滤，仍排除探测命令自身。
     */
    private fun watchdogPids(): List<String> {
        try {
            val out = run("pgrep -f '[u]dcmask_watchdog.sh' 2>/dev/null").out.trim()
            if (out.isNotEmpty() && out.all { it.isDigit() || it.isWhitespace() }) {
                return out.split(Regex("\\s+")).filter { it.isNotEmpty() }
            }
            val ps = run("(ps -A -o PID,ARGS 2>/dev/null || ps -A 2>/dev/null)").out
            return ps.lineSequence()
                .map { it.trim() }
                .filter {
                    it.contains("udcmask_watchdog.sh") &&
                        !it.contains("[u]dcmask") &&
                        !it.contains("pgrep") &&
                        !it.contains("watchdogPids")
                }
                .toList()
        } catch (t: Throwable) {
            return emptyList()
        }
    }

    fun installWatchdog(markWanted: Boolean = true): String {
        if (shellKindBlocking() == ShellKind.NONE) return "需要 Root 或 Shizuku 才能安装守护脚本"
        val quoted = watchdogScript().lines().joinToString(" ") { "'" + it.replace("'", "'\\''") + "'" }
        val write = "printf '%s\\n' $quoted > $WATCHDOG_PATH; chmod 755 $WATCHDOG_PATH"
        val r1 = run(write)
        if (!r1.ok) return "写入脚本失败：${r1.out.trim().take(150)}"
        // 已经在跑就不重复起第二个循环
        if (watchdogPids().isEmpty()) {
            run("(setsid sh $WATCHDOG_PATH >/dev/null 2>&1 </dev/null &); sleep 1")
            var on = watchdogPids().isNotEmpty()
            if (!on) {
                run("(nohup sh $WATCHDOG_PATH >/dev/null 2>&1 </dev/null &); sleep 1")
                on = watchdogPids().isNotEmpty()
            }
            if (!on) {
                return "脚本已写入，但进程没起来（可重启后由开机服务拉起）；当前进程列表：${watchdogPids().take(3)}"
            }
        }
        var bootNote = ""
        if (shellKindBlocking() == ShellKind.ROOT) {
            val rb = run(
                "if [ -d /data/adb/service.d ]; then " +
                    "printf '#!/system/bin/sh\\nsh $WATCHDOG_PATH >/dev/null 2>&1 &\\n' " +
                    "> /data/adb/service.d/udcmask_watchdog.sh; chmod 755 /data/adb/service.d/udcmask_watchdog.sh; echo ok; fi",
            )
            if (rb.out.contains("ok")) bootNote = " · 开机自启已写入 service.d"
        }
        if (markWanted) {
            try {
                com.udcmask.app.ConfigStore.watchdogWanted = true
            } catch (t: Throwable) {
            }
        }
        return "✓ 守护脚本运行中（每 28 秒自检：App 进程 + 无障碍开关）$bootNote"
    }

    fun removeWatchdog(markWanted: Boolean = true): String {
        if (shellKindBlocking() == ShellKind.NONE) return "需要 Root 或 Shizuku"
        run("pkill -f '[u]dcmask_watchdog.sh'; rm -f $WATCHDOG_PATH; rm -f /data/adb/service.d/udcmask_watchdog.sh")
        val left = try {
            watchdogPids()
        } catch (t: Throwable) {
            emptyList()
        }
        if (markWanted) {
            try {
                com.udcmask.app.ConfigStore.watchdogWanted = false
            } catch (t: Throwable) {
            }
        }
        return if (left.isNotEmpty()) {
            "脚本已删除，但旧进程还在（${left.take(3)}），它不会再自启"
        } else {
            "✓ 已移除守护脚本"
        }
    }

    @Volatile
    private var lastWatchdogQuery = 0L

    /** UI 线程安全：返回缓存值，并在后台刷新（8 秒内不重复查，避免刷状态时刷爆 shell） */
    fun watchdogRunning(onDone: ((Boolean) -> Unit)? = null): Boolean {
        val now = System.currentTimeMillis()
        if (onDone == null && now - lastWatchdogQuery < 8000L) return watchdogOk
        lastWatchdogQuery = now
        io.execute {
            watchdogOk = try {
                if (shellKindBlocking() == ShellKind.NONE) {
                    false
                } else {
                    watchdogPids().isNotEmpty()
                }
            } catch (t: Throwable) {
                false
            }
            if (onDone != null) {
                android.os.Handler(android.os.Looper.getMainLooper()).post { onDone(watchdogOk) }
            }
        }
        return watchdogOk
    }

    // ------------------------------------------------------------------
    // 跳转系统页面
    // ------------------------------------------------------------------

    fun openAccessibilitySettings(ctx: Context) {
        if (!tryLaunch(ctx, Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))) {
            openAppInfo(ctx, PKG)
        }
    }

    fun openOverlaySettings(ctx: Context) {
        // 优先直达本 App 的「显示在其他应用上层」；个别 ROM 不认带 package 的跳法就退通用页
        if (tryLaunch(
                ctx,
                Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$PKG")),
            )
        ) return
        if (tryLaunch(ctx, Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION))) return
        openAppInfo(ctx, PKG)
    }

    fun openBatterySettings(ctx: Context) {
        // 先弹系统「忽略电池优化」确认框；不支持/被 ROM 拦就退到电池优化列表；再不行去应用信息
        if (tryLaunch(
                ctx,
                Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$PKG")),
            )
        ) return
        if (tryLaunch(ctx, Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))) return
        // 部分 ROM（如 MIUI/ColorOS）省电策略在应用详情页里
        openAppInfo(ctx, PKG)
    }

    fun openNotificationSettings(ctx: Context) {
        val i = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
            .putExtra(Settings.EXTRA_APP_PACKAGE, PKG)
        if (tryLaunch(ctx, i)) return
        if (tryLaunch(ctx, Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS))) return
        openAppInfo(ctx, PKG)
    }

    /**
     * 各厂商「自启动 / 后台运行」管理页。
     *
     * 普通 App 没有统一接口能查询或一键打开这两项，各家入口包名/类名也不同；
     * 这里按厂商逐个尝试直达，找不到（或 ROM 改了类名）就退到应用信息页让用户手动找。
     * 返回 true 表示成功跳出了厂商页面（或应用信息兜底），false 表示完全失败。
     */
    fun openAutoStartSettings(ctx: Context): Boolean {
        val brand = try {
            (android.os.Build.MANUFACTURER ?: "").lowercase(java.util.Locale.ROOT)
        } catch (t: Throwable) {
            ""
        }
        val list = ArrayList<Intent>()
        fun add(pkg: String, cls: String) {
            try {
                list.add(
                    Intent().setComponent(android.content.ComponentName(pkg, cls))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        .putExtra("packageName", PKG),
                )
            } catch (_: Throwable) {
            }
        }
        when {
            brand.contains("xiaomi") || brand.contains("redmi") || brand.contains("poco") -> {
                add("com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity")
                add("com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartDetailActivity")
            }
            brand.contains("huawei") || brand.contains("honor") -> {
                add("com.huawei.systemmanager", "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity")
                add("com.huawei.systemmanager", "com.huawei.systemmanager.appcontrol.activity.StartupAppControlActivity")
                add("com.huawei.systemmanager", "com.huawei.systemmanager.optimize.process.ProtectActivity")
            }
            brand.contains("oppo") || brand.contains("realme") || brand.contains("oneplus") -> {
                add("com.coloros.safecenter", "com.coloros.safecenter.permission.startup.StartupAppListActivity")
                add("com.oppo.safe", "com.oppo.safe.permission.startup.StartupAppListActivity")
                add("com.coloros.safecenter", "com.coloros.safecenter.startupapp.StartupAppListActivity")
                add("com.oplus.safecenter", "com.oplus.safecenter.permission.startup.StartupAppListActivity")
            }
            brand.contains("vivo") || brand.contains("iqoo") -> {
                add("com.iqoo.secure", "com.iqoo.secure.ui.phoneoptimize.BgStartUpManager")
                add("com.vivo.permissionmanager", "com.vivo.permissionmanager.activity.BgStartUpManagerActivity")
                add("com.iqoo.secure", "com.iqoo.secure.safeguard.PurviewTabActivity")
            }
            brand.contains("samsung") -> {
                add("com.samsung.android.lool", "com.samsung.android.sm.ui.battery.BatteryActivity")
                add("com.samsung.android.lool", "com.samsung.android.sm.battery.ui.BatteryActivity")
                add("com.samsung.android.sm_cn", "com.samsung.android.sm.ui.battery.BatteryActivity")
            }
            brand.contains("meizu") -> {
                add("com.meizu.safe", "com.meizu.safe.permission.SmartBGActivity")
                add("com.meizu.safe", "com.meizu.safe.security.SHOW_APPSEC")
            }
            brand.contains("asus") ->
                add("com.asus.mobilemanager", "com.asus.mobilemanager.autostart.AutoStartActivity")
            brand.contains("lenovo") || brand.contains("zuk") || brand.contains("motorola") ->
                add("com.lenovo.security", "com.lenovo.security.purebackground.PureBackgroundActivity")
            brand.contains("nubia") || brand.contains("zte") ->
                add("cn.nubia.security2", "cn.nubia.security2.background.StartupActivity")
        }
        // 厂商页面一个都打不开：退到应用信息页，返回 false 让界面提示用户手动找
        for (i in list) {
            if (tryLaunch(ctx, i)) return true
        }
        openAppInfo(ctx, PKG)
        return false
    }

    fun openLsposed(ctx: Context) {
        val i = ctx.packageManager.getLaunchIntentForPackage("org.lsposed.manager")
        if (i != null) {
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            safeStart(ctx, i)
        } else {
            openAppInfo(ctx, PKG)
        }
    }

    fun openAppInfo(ctx: Context, pkg: String) {
        if (tryLaunch(
                ctx,
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$pkg")),
            )
        ) return
        tryLaunch(ctx, Intent(Settings.ACTION_APPLICATION_SETTINGS))
    }

    /** 尝试启动系统页面：没有对应 Activity / 被 ROM 拒绝时返回 false，交给调用方换下一个兜底 */
    private fun tryLaunch(ctx: Context, intent: Intent): Boolean = try {
        if (ctx !is android.app.Activity &&
            intent.flags and Intent.FLAG_ACTIVITY_NEW_TASK == 0
        ) {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        ctx.startActivity(intent)
        true
    } catch (t: Throwable) {
        false
    }

    private fun safeStart(ctx: Context, intent: Intent) {
        try {
            if (ctx !is android.app.Activity) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ctx.startActivity(intent)
        } catch (t: Throwable) {
        }
    }
}
