package com.udcmask.app.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.udcmask.app.ConfigStore
import com.udcmask.app.MaskState
import com.udcmask.app.priv.Priv
import com.udcmask.app.priv.ShizukuBridge

/**
 * 首次启动引导（只在 ConfigStore.onboardingDone == false 时由 MainActivity 自动挂上）。
 *
 * 三步：
 *   ① 权限方案：讲清楚哪条是必需（A 悬浮窗 / B 无障碍 / C LSPosed 三选一）、
 *      哪些是可选、每一项的权限等级 / 开了有什么影响 / 不开有什么损失，并可直接跳去授权；
 *   ② 使用方法：校色 → 生成曲线 → 对准位置 → 开始运行，加界面地图与行为说明；
 *   ③ 确认并开始：实时展示所选路线的权限就绪状态，完成后按就绪情况启用遮罩。
 *
 * 完成后写 onboardingDone=true，第二次启动不再出现；可在「更多」页重新打开。
 */
class OnboardingScreen(
    private val act: MainActivity,
    private val onFinish: () -> Unit,
    private val onSkip: () -> Unit,
) : LinearLayout(act) {

    private companion object {
        const val REQ_CAMERA = 78
    }

    private var step = 0
    private var route: Int = when (ConfigStore.channel) {
        MaskState.CHANNEL_ACCESSIBILITY -> MaskState.CHANNEL_ACCESSIBILITY
        MaskState.CHANNEL_LSP -> MaskState.CHANNEL_LSP
        else -> MaskState.CHANNEL_SERVICE
    }

    private lateinit var scroll: ScrollView
    private lateinit var content: LinearLayout
    private lateinit var stepChips: List<TextView>
    private lateinit var backBtn: TextView
    private lateinit var nextBtn: TextView

    init {
        orientation = VERTICAL
        setBackgroundColor(C.window)
        setClickable(true)
        isClickable = true

        // ---- 顶部标题 ----
        val head = LinearLayout(act).apply {
            orientation = VERTICAL
            setPadding(act.dp(18f), act.statusBarHeight() + act.dp(14f), act.dp(18f), act.dp(10f))
        }
        head.addView(act.tv("欢迎使用 屏下遮罩", 21f, C.text, bold = true))
        val sub = act.tv(
            "首次设置：先选遮罩方式，再看使用方法；之后可在「更多」重新打开。",
            11.5f, C.sub,
        )
        sub.setLineSpacing(act.dpf(2f), 1f)
        head.addView(
            sub,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = act.dp(5f) },
        )
        // 步骤进度条：三个等宽胶囊，当前步高亮
        val stepRow = LinearLayout(act).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val labels = listOf("① 遮罩权限", "② 使用方法", "③ 确认开始")
        stepChips = labels.mapIndexed { i, text ->
            act.tv(text, 11.5f, C.sub, bold = true).apply {
                gravity = Gravity.CENTER
                setPadding(act.dp(4f), act.dp(8f), act.dp(4f), act.dp(8f))
            }.also { chip ->
                stepRow.addView(
                    chip,
                    LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                        if (i > 0) marginStart = act.dp(6f)
                    },
                )
            }
        }
        head.addView(
            stepRow,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = act.dp(10f) },
        )
        addView(
            head,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ),
        )

        // ---- 可滚动内容 ----
        scroll = ScrollView(act).apply { isFillViewport = true }
        content = LinearLayout(act).apply {
            orientation = VERTICAL
            setPadding(act.dp(14f), act.dp(4f), act.dp(14f), act.dp(18f))
        }
        scroll.addView(
            content,
            ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )
        addView(
            scroll,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f),
        )

        // ---- 底部操作栏 ----
        addView(
            View(act).apply { setBackgroundColor(C.stroke) },
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, act.dp(1f)),
        )
        val bar = LinearLayout(act).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(C.card)
            setPadding(act.dp(14f), act.dp(10f), act.dp(14f), act.dp(12f) + act.navBarHeight())
        }
        backBtn = act.button("跳过", primary = false, heightDp = 50f) { onBackTap() }.apply {
            layoutParams = LinearLayout.LayoutParams(0, act.dp(50f), 1f)
        }
        nextBtn = act.button("下一步", primary = true, heightDp = 50f) { onNextTap() }.apply {
            layoutParams = LinearLayout.LayoutParams(0, act.dp(50f), 1.55f).apply {
                marginStart = act.dp(10f)
            }
        }
        bar.addView(backBtn)
        bar.addView(nextBtn)
        addView(
            bar,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ),
        )

        rebuild()
    }

    /** 从系统设置页返回 / 权限弹窗结束后刷新状态（保持在当前步骤） */
    fun refreshStatuses() {
        if (step == 0 || step == 2) rebuild()
    }

    /** 系统返回键：逐步后退，第一步时退出引导直接进入 App */
    fun handleBack() {
        if (step > 0) {
            step--
            rebuild()
        } else {
            skip()
        }
    }

    private fun onBackTap() {
        if (step > 0) {
            step--
            rebuild()
        } else {
            skip()
        }
    }

    private fun onNextTap() {
        if (step < 2) {
            step++
            rebuild()
        } else {
            finishAndStart()
        }
    }

    private fun skip() {
        ConfigStore.setOnboardingDone()
        onSkip()
    }

    private fun finishAndStart() {
        val ch = route
        val ready = when (ch) {
            MaskState.CHANNEL_SERVICE -> Priv.hasOverlay(act)
            MaskState.CHANNEL_ACCESSIBILITY -> Priv.accessibilityEnabled(act)
            // 收到模块心跳就是模块已装且已生效的实证，不再额外要求 org.lsposed.manager
            // （LSPatch / 改名版管理器下包名不同）
            MaskState.CHANNEL_LSP -> MaskState.xposedAlive() && !MaskState.xposedStale()
            else -> false
        }
        if (ready) {
            MaskState.setChannel(ch)
            if (!MaskState.config.enabled) MaskState.edit { it.enabled = true }
            when (ch) {
                MaskState.CHANNEL_SERVICE -> com.udcmask.app.service.MaskService.start(act)
                MaskState.CHANNEL_ACCESSIBILITY -> {
                    // 和运行页 B 路线一致：前台服务负责通知 + 12 秒自愈 + 闹钟看门狗
                    com.udcmask.app.service.MaskService.start(act)
                    // 已连上就别再强制重绑：会先关无障碍再开，把正在工作的服务断一下
                    if (!com.udcmask.app.service.MaskAccessibilityService.isRunning()) {
                        com.udcmask.app.service.PrivilegeBridge.reviveAccessibilityAsync(act)
                    }
                }
                // C 通道由 SystemUI 自绘，不保留前台服务（避免多出通知和闹钟）
                MaskState.CHANNEL_LSP -> com.udcmask.app.service.MaskService.stop(act)
            }
            act.toast("已按「${routeShortName(ch)}」开始运行，可随时在「运行」页调整")
        } else {
            act.toast("所选通道还没授权：已进入「运行」页，点「去开启」授权后启用即可")
        }
        ConfigStore.setOnboardingDone()
        onFinish()
        // 引导结束后单独弹「支持作者」，类似应用好评弹窗；等页面切完再弹，避免和关闭引导的动画抢焦点
        act.window.decorView.post {
            if (!act.isFinishing && !act.isDestroyed) showSupportDialog()
        }
    }

    /** 类似“给个好评”的独立支持作者弹窗：统一圆角卡片样式，先介绍作者再引导支持 */
    private fun showSupportDialog() {
        if (act.isFinishing || act.isDestroyed) return
        act.cardDialog {
            title("喜欢「屏下遮罩」吗？")
            message(
                "作者：lihe233\n" +
                    "B 站主页：${Links.BILI_SPACE_URL}\n" +
                    "项目地址：${Links.PROJECT_URL}\n\n" +
                    "如果这个工具帮到了你，欢迎去 B 站关注作者，或在 GitHub 给项目点个 Star，让更多人看到。",
            )
            button("去 B 站关注作者", primary = true) {
                openBilibiliAuthor()
                true
            }
            button("去 GitHub 点个 Star") {
                openGithubRepo()
                true
            }
            cancel("以后再说")
        }
    }

    // ------------------------------------------------------------------
    // 内容构建
    // ------------------------------------------------------------------

    private fun rebuild() {
        for (i in stepChips.indices) {
            val chip = stepChips[i]
            val active = i == step
            chip.text = when (i) {
                0 -> "① 遮罩权限"
                1 -> "② 使用方法"
                else -> "③ 确认开始"
            }
            chip.setTextColor(
                when {
                    active -> C.accent
                    i < step -> C.ok
                    else -> C.sub
                },
            )
            chip.background = roundRect(
                if (active) C.accentDeep else C.card2,
                act.dpf(9f),
                if (active) C.accent else C.stroke,
                act.dpf(1f),
            )
        }
        backBtn.text = if (step == 0) "跳过" else "上一步"
        nextBtn.text = when (step) {
            0 -> "下一步：使用说明"
            1 -> "下一步：确认权限"
            else -> "完成并开始使用"
        }
        content.removeAllViews()
        when (step) {
            0 -> buildPermissionStep()
            1 -> buildUsageStep()
            else -> buildConfirmStep()
        }
        scroll.post { scroll.scrollTo(0, 0) }
    }

    private fun card(title: String, hint: String? = null): Card =
        Card(act, title, hint).also {
            it.layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = act.dp(12f) }
        }

    private fun badge(text: String, color: Int, bg: Int): TextView =
        act.tv(text, 10.5f, color, bold = true).apply {
            gravity = Gravity.CENTER
            background = roundRect(bg, act.dpf(7f))
            setPadding(act.dp(8f), act.dp(4f), act.dp(8f), act.dp(4f))
        }

    private fun badgeOf(text: String, kind: String): TextView = when (kind) {
        "must" -> badge(text, C.accent, C.accentDeep)
        "optional" -> badge(text, C.sub, C.card2)
        "warn" -> badge(text, C.warn, 0xFFFFF4E0.toInt())
        "advanced" -> badge(text, C.danger, C.dangerBg)
        "ok" -> badge(text, C.ok, 0xFFE7F6F0.toInt())
        else -> badge(text, C.sub, C.card2)
    }

    private fun paragraph(text: String, color: Int = C.sub, size: Float = 11.5f): TextView =
        act.tv(text, size, color).apply { setLineSpacing(act.dpf(2.5f), 1f) }

    // ---- 第 1 步：权限方案 ----

    private fun buildPermissionStep() {
        val must = card(
            "① 遮罩权限（三选一）",
            "点卡片选中，点右侧按钮授权；返回本页会自动刷新。普通用户选 A 或 B 即可。",
        )
        val overlayReady = Priv.hasOverlay(act)
        must.addFull(
            routeOption(
                tag = "A",
                title = "悬浮窗通道",
                badges = listOf("普通用户 · 推荐" to "ok", "遮罩权限" to "must"),
                desc = "特殊权限：允许「显示在其他应用上层」。普通用户推荐；本 App 在前台、锁屏、相机占用时自动让位。",
                ready = overlayReady,
                readyText = "已授权 · 悬浮窗已开",
                missText = "未授权 · 需要「显示在其他应用上层」",
                actionLabel = if (overlayReady) "已启用" else "启用",
                selected = route == MaskState.CHANNEL_SERVICE,
                onSelect = {
                    route = MaskState.CHANNEL_SERVICE
                    rebuild()
                },
                onAction = {
                    if (overlayReady) act.toast("悬浮窗权限已启用")
                    else Priv.openOverlaySettings(act)
                },
            ),
        )
        must.addFull(act.divider())
        val accReady = Priv.accessibilityEnabled(act)
        must.addFull(
            routeOption(
                tag = "B",
                title = "无障碍通道",
                badges = listOf("普通用户" to "ok", "敏感权限" to "warn", "遮罩权限" to "must"),
                desc = "敏感权限：在系统无障碍页启用本应用。不需要悬浮窗；可选「实时取色」（默认关，不保存、不上传）。",
                ready = accReady,
                readyText = "已启用 · 无障碍服务已开",
                missText = "未启用 · 需在系统无障碍页启用本应用",
                actionLabel = if (accReady) "已启用" else "启用",
                selected = route == MaskState.CHANNEL_ACCESSIBILITY,
                onSelect = {
                    route = MaskState.CHANNEL_ACCESSIBILITY
                    rebuild()
                },
                onAction = {
                    if (accReady) act.toast("无障碍服务已启用")
                    else Priv.openAccessibilitySettings(act)
                },
            ),
        )
        must.addFull(act.divider())
        must.addFull(
            paragraph("进阶（需 Root + LSPosed）", C.dim, 11f),
            2f,
        )
        val lspInstalled = Priv.isPackageInstalled(act, "org.lsposed.manager") ||
            Priv.isPackageInstalled(act, "org.lsposed.lspatch")
        // 心跳已经是「模块已加载且挂上窗口」的实证，不再要求必须能查到管理器包名
        val lspReady = MaskState.xposedAlive() && !MaskState.xposedStale()
        must.addFull(
            routeOption(
                tag = "C",
                title = "LSPosed 通道",
                badges = listOf("进阶" to "advanced", "需 LSPosed" to "advanced", "遮罩权限" to "must"),
                desc = "进阶权限：需 Root + LSPosed，在作用域勾选「系统界面」并重启 SystemUI。画进系统层，最不易被清理。",
                ready = lspReady,
                readyText = if (lspReady) "已生效 · 算法 v${com.udcmask.app.BuildConfig.VERSION_NAME}" else "模块未激活",
                missText = when {
                    MaskState.xposedAlive() && MaskState.xposedStale() &&
                        MaskState.xposedVersionMismatch() ->
                        "算法版本不一致：SystemUI 内 v${MaskState.xposedModuleVersion().ifBlank { "未上报" }} ≠ App v${com.udcmask.app.BuildConfig.VERSION_NAME} · 需重启 SystemUI"
                    MaskState.xposedAlive() && MaskState.xposedStale() ->
                        "模块是旧构建（与 App 同版本号但不是同一次打包）· 需重启 SystemUI"
                    !lspInstalled -> "未安装 LSPosed 管理端"
                    else -> "未收到模块心跳 · 请在 LSPosed 里启用本模块并重启"
                },
                actionLabel = if (lspReady) "已启用" else "启用",
                selected = route == MaskState.CHANNEL_LSP,
                onSelect = {
                    route = MaskState.CHANNEL_LSP
                    rebuild()
                },
                onAction = {
                    if (lspReady) act.toast("LSPosed 模块已生效")
                    else Priv.openLsposed(act)
                },
            ),
        )
        content.addView(must)

        // ---- 运行与保活权限（普通权限，可选）----
        val opt = card(
            "② 运行与保活权限（可选）",
            "不影响能否画遮罩，只让后台更稳；普通用户可直接跳过。",
        )
        val notifOk = Priv.notificationGranted(act)
        opt.addFull(
            optionalRow(
                title = "通知权限",
                badge = "可选 · 普通权限",
                desc = "让前台服务通知可见，降低被系统清理的概率。",
                statusText = if (notifOk) "已允许" else "未允许",
                statusOk = notifOk,
                actionLabel = if (notifOk) null else "去开启",
                onAction = {
                    if (android.os.Build.VERSION.SDK_INT >= 33) act.requestPostNotifications()
                    else Priv.openNotificationSettings(act)
                },
            ),
        )
        opt.addFull(act.divider())
        val autoSt = Priv.autoStartStatus(act) {
            act.runOnUiThread {
                // 引导页已关闭/Activity 已销毁后异步回来，不再碰已移除的视图
                if (!isAttachedToWindow) return@runOnUiThread
                if (step == 0 || step == 2) rebuild()
            }
        }
        opt.addFull(
            optionalRow(
                title = "自启动 / 后台自启动",
                badge = "可选 · 厂商权限",
                desc = "重启或被清理后自动恢复遮罩；部分品牌需手动确认。",
                statusText = when (autoSt) {
                    Priv.AUTO_START_ON -> "已开启"
                    Priv.AUTO_START_OFF -> "未开启"
                    else -> "系统不提供查询 · 请到厂商自启动管理里确认"
                },
                statusOk = if (autoSt == Priv.AUTO_START_ON) true else if (autoSt == Priv.AUTO_START_OFF) false else null,
                actionLabel = if (autoSt == Priv.AUTO_START_ON) null else "去开启",
                onAction = {
                    Priv.clearAutoStartCache()
                    if (!Priv.openAutoStartSettings(act)) {
                        act.toast("没找到本机自启动页，已打开应用信息，请手动找「自启动 / 后台运行」")
                    }
                },
            ),
        )
        opt.addFull(act.divider())
        val battOk = Priv.batteryWhitelisted(act)
        opt.addFull(
            optionalRow(
                title = "忽略电池优化",
                badge = "可选 · 普通权限",
                desc = "不受系统省电策略限制，长时间后台更稳。",
                statusText = if (battOk) "已忽略电池优化" else "仍受省电策略限制",
                statusOk = battOk,
                actionLabel = if (battOk) null else "去设置",
                onAction = { Priv.openBatterySettings(act) },
            ),
        )
        content.addView(opt)

        // ---- 附加权限：仅测量页 ----
        val meas = card(
            "附加权限 · 仅相机实测（可选）",
            "只有用「相机实测位置」才需要；不拍照、不保存画面。",
        )
        val camOk = act.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        meas.addFull(
            optionalRow(
                title = "相机权限",
                badge = "可选 · 仅测量页",
                desc = "只用于「相机实测位置」：让屏下区域变黑，方便对准测量线。",
                statusText = if (camOk) "已允许" else "未允许",
                statusOk = camOk,
                actionLabel = if (camOk) null else "去开启",
                onAction = {
                    try {
                        act.requestPermissions(arrayOf(Manifest.permission.CAMERA), REQ_CAMERA)
                    } catch (t: Throwable) {
                        act.toast("当前系统无法弹出相机授权，请到应用信息里手动开启")
                    }
                },
            ),
        )
        content.addView(meas)


        // ---- 进阶可选 ----
        val adv = card(
            "③ 进阶权限（可选）",
            "只用于免手点授权和更强保活，本身不产生遮罩；普通用户可跳过。",
        )
        val shzBinder = ShizukuBridge.binderAlive()
        val shzOk = ShizukuBridge.granted()
        adv.addFull(
            optionalRow(
                title = "Shizuku 授权",
                badge = "进阶 · 非 Root",
                desc = "借用 Shizuku 自动授予权限、安装看门狗（不需要 Root）。",
                statusText = when {
                    shzOk -> "已授权"
                    shzBinder -> "Shizuku 正在运行，尚未授权"
                    else -> "未检测到 Shizuku（需先安装并启动）"
                },
                statusOk = if (shzOk) true else if (shzBinder) false else null,
                actionLabel = if (shzOk) null else "去授权",
                onAction = {
                    if (ShizukuBridge.granted()) {
                        rebuild()
                    } else if (ShizukuBridge.binderAlive()) {
                        ShizukuBridge.request { ok ->
                            act.runOnUiThread {
                                if (isAttachedToWindow && !act.isFinishing && !act.isDestroyed) {
                                    act.toast(if (ok) "Shizuku 已授权" else "Shizuku 授权未通过")
                                    if (step == 0 || step == 2) rebuild()
                                }
                            }
                        }
                    } else {
                        act.toast("请先安装并启动 Shizuku，再回来授权；也可以在「运行 → 路线 D」里一键配置")
                    }
                },
            ),
        )
        adv.addFull(act.divider())
        // 仅当首次探测从「未检测到」变成可用时重建一次；缓存命中时不再触发，避免重建循环
        var rootOk = false
        rootOk = Priv.rootAvailable {
            act.runOnUiThread {
                // 只有确实拿到 root 且当前页仍显示“未检测到”时才重建一次；
                // 否则缓存回调会每次 rebuild 再挂一个回调，形成无限重建
                if (!rootOk && Priv.rootAvailable() && isAttachedToWindow &&
                    !act.isFinishing && !act.isDestroyed && (step == 0 || step == 2)
                ) {
                    rebuild()
                }
            }
        }
        adv.addFull(
            optionalRow(
                title = "Root（超级用户）",
                badge = "进阶 · 最高权限",
                desc = "自动授权、安装看门狗并重绑无障碍；权限最大，仅信任本应用时使用。",
                statusText = if (rootOk) "已检测到 Root" else "未检测到 Root",
                statusOk = if (rootOk) true else null,
                actionLabel = null,
                onAction = null,
            ),
        )
        adv.addFull(act.divider())
        // ADB：与「运行 → 进阶权限 · F」同一条路线，引导页不能漏
        val secureOk = Priv.hasSecureWrite(act)
        adv.addFull(
            optionalRow(
                title = "ADB 一次性命令",
                badge = "进阶 · 电脑执行",
                desc = "电脑上粘贴执行一次，效果接近 Root（重启不丢）；不需要 Root。",
                statusText = if (secureOk) "已具备 WRITE_SECURE_SETTINGS" else "还没执行过",
                statusOk = if (secureOk) true else null,
                actionLabel = "查看 / 复制",
                onAction = { showAdbDialog() },
            ),
        )
        content.addView(adv)
    }

    /** ADB 命令弹窗：与「运行」页 F 路线同一份命令，可整段复制 */
    private fun showAdbDialog() {
        if (act.isFinishing || act.isDestroyed) return
        val text = Priv.adbCommandText()
        act.cardDialog {
            title("ADB 命令（电脑上执行一次，重启不丢）")
            content { addView(context.dialogScrollText(text, mono = true, textSizeSp = 9.5f, maxHeightDp = 260f)) }
            button("复制全部", primary = true) {
                copyText(text)
                act.toast("已复制")
                true
            }
            cancel("关闭")
        }
    }

    private fun copyText(text: String) {
        try {
            val cm = act.getSystemService(android.content.ClipboardManager::class.java)
            cm?.setPrimaryClip(android.content.ClipData.newPlainText("UDCMask", text))
        } catch (_: Throwable) {
        }
    }

    private fun routeOption(
        tag: String,
        title: String,
        badges: List<Pair<String, String>>,
        desc: String,
        ready: Boolean,
        readyText: String,
        missText: String,
        actionLabel: String?,
        selected: Boolean,
        onSelect: () -> Unit,
        onAction: () -> Unit,
    ): LinearLayout {
        val box = LinearLayout(act).apply {
            orientation = VERTICAL
            background = if (selected) {
                roundRect(C.accentDeep, act.dpf(12f), C.accent, act.dpf(1.5f))
            } else {
                roundRect(C.card2, act.dpf(12f), C.stroke, act.dpf(1f))
            }
            setPadding(act.dp(12f), act.dp(11f), act.dp(12f), act.dp(12f))
            isClickable = true
            isFocusable = true
            setOnClickListener { onSelect() }
        }
        val top = LinearLayout(act).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val tagView = act.tv(tag, 13f, if (selected) 0xFFFFFFFF.toInt() else C.accent, bold = true).apply {
            gravity = Gravity.CENTER
            background = roundRect(if (selected) C.accent else C.accentDeep, act.dpf(8f))
        }
        top.addView(tagView, LinearLayout.LayoutParams(act.dp(34f), act.dp(34f)))
        val nameCol = LinearLayout(act).apply { orientation = VERTICAL }
        nameCol.addView(act.tv(title, 14.5f, C.text, bold = true))
        val badgeRow = LinearLayout(act).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        for ((i, b) in badges.withIndex()) {
            val bv = badgeOf(b.first, b.second)
            badgeRow.addView(
                bv,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { if (i > 0) marginStart = act.dp(5f) },
            )
        }
        nameCol.addView(
            badgeRow,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = act.dp(5f) },
        )
        val nameLp = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        nameLp.marginStart = act.dp(10f)
        top.addView(nameCol, nameLp)
        if (selected) {
            top.addView(act.tv("已选", 11.5f, C.accent, bold = true))
        }
        box.addView(top)

        box.addFull(paragraph(desc, C.sub, 11.5f), 8f)

        // 授权状态 + 按钮
        val stRow = LinearLayout(act).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val dot = View(act).apply {
            background = roundRect(if (ready) C.ok else C.warn, act.dpf(4f))
        }
        stRow.addView(dot, LinearLayout.LayoutParams(act.dp(8f), act.dp(8f)))
        val stText = act.tv(if (ready) readyText else missText, 11.5f, if (ready) C.ok else C.warn, bold = true)
        val stLp = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        stLp.marginStart = act.dp(7f)
        stRow.addView(stText, stLp)
        if (actionLabel != null) {
            val b = act.chip(actionLabel, accent = true) { onAction() }
            b.setOnClickListener { onAction() }
            stRow.addView(b)
        }
        box.addFull(stRow, 10f)
        return box
    }

    private fun optionalRow(
        title: String,
        badge: String,
        desc: String,
        statusText: String,
        statusOk: Boolean?,
        actionLabel: String?,
        onAction: (() -> Unit)?,
    ): LinearLayout {
        val box = LinearLayout(act).apply { orientation = VERTICAL }
        val top = LinearLayout(act).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        top.addView(act.tv(title, 13.5f, C.text, bold = true))
        top.addView(
            badgeOf(badge, if (badge.contains("进阶") || badge.contains("最高")) "warn" else "optional"),
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { marginStart = act.dp(8f) },
        )
        if (actionLabel != null && onAction != null) {
            val b = act.chip(actionLabel, accent = false) { onAction() }
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
            top.addView(View(act), LinearLayout.LayoutParams(0, 1, 1f))
            top.addView(b, lp)
        }
        box.addView(top)
        box.addFull(paragraph(desc, C.sub, 11.5f), 6f)
        val stRow = LinearLayout(act).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val color = when (statusOk) {
            true -> C.ok
            false -> C.warn
            null -> C.dim
        }
        val dot = View(act).apply { background = roundRect(color, act.dpf(4f)) }
        stRow.addView(dot, LinearLayout.LayoutParams(act.dp(8f), act.dp(8f)))
        val st = act.tv("当前状态：$statusText", 11.5f, color, bold = statusOk != null)
        val lp = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        lp.marginStart = act.dp(7f)
        stRow.addView(st, lp)
        box.addFull(stRow, 6f)
        return box
    }

    // ---- 第 2 步：使用方法 ----

    private fun buildUsageStep() {
        val tuneFlow = card(
            "校色使用方法",
            "只调「总不透明度」，R/G/B 由计算自动反算。",
        )
        tuneFlow.addFull(
            paragraph(
                "1. 在「校色 → 测试底色」选底色，纯红 / 纯绿 / 纯蓝各记一次。\n" +
                    "2. 拖「总不透明度」到看不出接缝 → 点「记录当前档」。\n" +
                    "3. 点「套用并计算」写入颜色与 α；需要亮度曲线时再记灰阶（非必测）。",
                C.text, 12f,
            ),
            4f,
        )
        content.addView(tuneFlow)

        val geoFlow = card(
            "校准使用方法",
            "只管位置、大小和边缘柔和度。",
        )
        geoFlow.addFull(
            paragraph(
                "1. 套机位模板，或点「打开取景测量」用前置相机量出黑块。\n" +
                    "2. 用方向键 / 步长微调；需要柔和边缘就加 1~3px 羽化。\n" +
                    "3. 到「运行」页打开总开关，选 A / B / C 任一通道启用。",
                C.text, 12f,
            ),
            4f,
        )
        content.addView(geoFlow)

        val map = card("界面地图")
        map.addFull(
            paragraph(
                "校色：颜色 / 曲线 · 校准：位置 / 尺寸 · 运行：开关 / 权限 · 更多：备份 / 关于。",
                C.sub, 11.5f,
            ),
        )
        content.addView(map)

        val notes = card("自动行为")
        notes.addFull(
            paragraph(
                "本 App 在前台、锁屏、摄像头占用时自动让位；纯黑画面自动淡出；配置只存本机。",
                C.sub, 11.5f,
            ),
        )
        content.addView(notes)
    }

    // ---- 第 3 步：确认开始 ----

    private fun buildConfirmStep() {
        val routeReady = when (route) {
            MaskState.CHANNEL_SERVICE -> Priv.hasOverlay(act)
            MaskState.CHANNEL_ACCESSIBILITY -> Priv.accessibilityEnabled(act)
            MaskState.CHANNEL_LSP -> MaskState.xposedAlive() && !MaskState.xposedStale()
            else -> false
        }
        val sum = card(
            "① 遮罩权限",
            if (routeReady) "已就绪，点「完成并开始使用」立即启用。"
            else "尚未授权：可先完成，之后在「运行」页点「启用」授权。",
        )
        sum.addFull(
            confirmRow(
                "所选遮罩方式",
                routeTitle(route),
                readyText = when {
                    routeReady -> "已就绪"
                    route == MaskState.CHANNEL_SERVICE -> "未授权悬浮窗"
                    route == MaskState.CHANNEL_ACCESSIBILITY -> "未开启无障碍"
                    route == MaskState.CHANNEL_LSP && MaskState.xposedAlive() && MaskState.xposedStale() ->
                        "算法版本不一致 · 需重启 SystemUI"
                    route == MaskState.CHANNEL_LSP && !MaskState.xposedAlive() -> "LSPosed 模块未激活（未收到心跳）"
                    else -> "LSPosed 未激活"
                },
                ok = routeReady,
            ),
        )
        content.addView(sum)

        val keep = card(
            "② 运行与保活（可选）",
            "不影响正常遮罩，只让后台更稳。",
        )
        keep.addFull(
            confirmRow(
                "通知权限",
                "让前台服务通知可见，更稳",
                if (Priv.notificationGranted(act)) "已允许" else "未允许（可选）",
                Priv.notificationGranted(act),
            ),
        )
        keep.addFull(
            confirmRow(
                "自启动",
                "重启 / 被清理后自动恢复",
                when (Priv.autoStartStatus(act)) {
                    Priv.AUTO_START_ON -> "已开启"
                    Priv.AUTO_START_OFF -> "未开启"
                    else -> "系统不提供查询"
                },
                Priv.autoStartStatus(act) == Priv.AUTO_START_ON,
                neutral = Priv.autoStartStatus(act) == Priv.AUTO_START_UNKNOWN,
            ),
        )
        keep.addFull(
            confirmRow(
                "忽略电池优化",
                "防止省电策略杀掉后台",
                if (Priv.batteryWhitelisted(act)) "已忽略" else "未设置",
                Priv.batteryWhitelisted(act),
            ),
        )
        content.addView(keep)

        val extra = card(
            "③ 相机权限（仅测量页，可选）",
            "只在「相机实测位置」时使用，不拍照、不保存画面。",
        )
        extra.addFull(
            confirmRow(
                "相机",
                "相机实测位置时使用，不保存画面",
                if (act.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED)
                    "已允许" else "未允许",
                act.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED,
            ),
        )
        content.addView(extra)

        val tips = card("接下来")
        tips.addFull(
            paragraph(
                "点「完成并开始使用」：已就绪会直接开始运行，未就绪则进「运行」页继续授权。之后可在「更多」页重新打开本引导。",
                C.sub, 12f,
            ),
        )
        content.addView(tips)
    }

    // ---- 支持作者：优先跳对应 App，没装/跳不过去再走浏览器 ----

    private fun pkgInstalled(pkg: String): Boolean = try {
        @Suppress("DEPRECATION")
        act.packageManager.getPackageInfo(pkg, 0)
        true
    } catch (t: Throwable) {
        false
    }

    private fun startExternal(i: Intent): Boolean = try {
        act.startActivity(i)
        true
    } catch (_: Throwable) {
        false
    }

    private fun openWeb(url: String) {
        if (!startExternal(Intent(Intent.ACTION_VIEW, Uri.parse(url)))) {
            act.toast("打不开链接：$url")
        }
    }

    /** B 站：装了客户端就直接进作者空间；否则用浏览器打开空间网页 */
    private fun openBilibiliAuthor() {
        val mid = Links.BILI_MID
        val pkgs = listOf("tv.danmaku.bili", "tv.danmaku.bilibilihd", "com.bilibili.app.in")
        for (pkg in pkgs) {
            if (!pkgInstalled(pkg)) continue
            val deep = Intent(Intent.ACTION_VIEW, Uri.parse("bilibili://space/$mid")).setPackage(pkg)
            if (startExternal(deep)) return
            val inAppWeb = Intent(
                Intent.ACTION_VIEW,
                Uri.parse(Links.BILI_SPACE_URL),
            ).setPackage(pkg)
            if (startExternal(inAppWeb)) return
        }
        openWeb(Links.BILI_SPACE_URL)
    }

    /** GitHub：装了客户端就在 App 内打开项目主页；否则浏览器打开 */
    private fun openGithubRepo() {
        val url = Links.PROJECT_URL
        if (pkgInstalled("com.github.android")) {
            val inApp = Intent(Intent.ACTION_VIEW, Uri.parse(url)).setPackage("com.github.android")
            if (startExternal(inApp)) return
        }
        openWeb(url)
    }

    private fun confirmRow(
        title: String,
        sub: String,
        readyText: String,
        ok: Boolean,
        neutral: Boolean = false,
    ): LinearLayout {
        val row = LinearLayout(act).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, act.dp(8f), 0, act.dp(8f))
        }
        val color = if (neutral) C.dim else if (ok) C.ok else C.warn
        val dot = View(act).apply { background = roundRect(color, act.dpf(4f)) }
        row.addView(dot, LinearLayout.LayoutParams(act.dp(9f), act.dp(9f)))
        val col = LinearLayout(act).apply { orientation = VERTICAL }
        col.addView(act.tv(title, 13f, C.text, bold = true))
        col.addView(
            paragraph(sub, C.dim, 11f),
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = act.dp(2f) },
        )
        val cLp = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        cLp.marginStart = act.dp(9f)
        row.addView(col, cLp)
        row.addView(act.tv(readyText, 11.5f, color, bold = true))
        return row
    }

    private fun routeTitle(ch: Int): String = when (ch) {
        MaskState.CHANNEL_SERVICE -> "A · 悬浮窗 + 前台服务"
        MaskState.CHANNEL_ACCESSIBILITY -> "B · 无障碍服务"
        MaskState.CHANNEL_LSP -> "C · LSPosed（SystemUI）"
        else -> "未选择"
    }

    private fun routeShortName(ch: Int): String = when (ch) {
        MaskState.CHANNEL_SERVICE -> "A 悬浮窗"
        MaskState.CHANNEL_ACCESSIBILITY -> "B 无障碍"
        MaskState.CHANNEL_LSP -> "C LSPosed"
        else -> "无"
    }
}
