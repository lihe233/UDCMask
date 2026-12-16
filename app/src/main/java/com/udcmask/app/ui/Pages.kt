package com.udcmask.app.ui

import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color
import android.graphics.RectF
import android.view.Gravity
import android.util.Log
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.udcmask.app.BrightnessProbe
import com.udcmask.app.ConfigStore
import com.udcmask.app.DeviceEnv
import com.udcmask.app.MaskState
import com.udcmask.app.priv.Priv
import com.udcmask.app.priv.ShizukuBridge
import com.udcmask.app.service.MaskAccessibilityService
import com.udcmask.app.service.MaskService
import com.udcmask.app.service.Watchdog
import com.udcmask.core.BACKDROP_GRADIENT
import com.udcmask.core.BACKDROP_SOLID
import com.udcmask.core.BrightnessCurve
import com.udcmask.core.ColorCompare
import com.udcmask.core.CurvePoint
import com.udcmask.core.DualCurve
import com.udcmask.core.LumAxis
import com.udcmask.core.FEATHER_BOTH
import com.udcmask.core.FEATHER_INNER
import com.udcmask.core.FEATHER_OUTER
import com.udcmask.core.LumDiff
import com.udcmask.core.MaskConfig
import com.udcmask.core.Presets
import com.udcmask.core.SHAPE_ELLIPSE
import com.udcmask.core.SHAPE_RECT
import com.udcmask.core.SHAPE_ROUND_RECT
import com.udcmask.core.TestBackdrop
import kotlin.math.abs
import kotlin.math.roundToInt

object Pages {

    private const val MAXW = 8000f

    // ==================================================================
    // 1. 校准
    // ==================================================================

    fun calibrate(act: MainActivity): View {
        val size = DeviceEnv.screenSize(act)
        val dens = act.resources.displayMetrics.density
        val page = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL }
        // 摄像头位置那一条不在这里"模拟"：MainActivity 把遮罩直接钉在窗口最顶端
        // （= 屏幕 y=0，真机摄像头所在的位置，1:1），页面只负责下面的参数。
        val col = act.column()
        val step = ConfigStore.nudgeStep
        val st = trim(step)

        // ---- ⓪ 相机实测位置（最准、最省事，提到最前面）----
        // 实测直接把遮罩钉到真机黑块的中心，比下面机位模板套完再手工推方向盘准得多，
        // 所以放在校准页第一张卡：进页面第一眼就能点，不用翻到「位置」卡底部去找。
        val measureCard = Card(
            act,
            "相机实测位置（推荐）",
            "打开取景量出屏下黑块；或全屏校准手动对齐。",
        )
        measureCard.addFull(
            chipRow(
                act,
                listOf(
                    "打开取景测量" to {
                        // 启动失败（主题解析、类没打进去等）在极个别 ROM 上抛异常而不是返回，
                        // 直接 startActivity 会当场闪退，这里转成一句能看见的提示
                        try {
                            act.startActivity(
                                android.content.Intent(act, MeasureActivity::class.java),
                            )
                        } catch (t: Throwable) {
                            android.widget.Toast.makeText(
                                act,
                                "打开取景测量失败：" + (t.message ?: t.javaClass.simpleName),
                                android.widget.Toast.LENGTH_LONG,
                            ).show()
                        }
                    },
                    "全屏校准（1:1）" to { startCalibration(act) },
                ),
                8f,
            ),
            4f,
        )
        col.addFull(measureCard, 12f)

        // ---- 几何微调步长（常用操作偏好，紧跟在取景测量后面；按要求保留 0.01 / 0.1 / 1 / 10 四档）----
        val stepCard = Card(
            act,
            "几何微调步长",
            "方向键与 −/+ 每次推进的像素步长（默认 1px）；点数值可直接输入。",
        )
        val stepIdx = ConfigStore.nudgeSteps.indexOfFirst { abs(it - ConfigStore.nudgeStep) < 0.001f }.coerceAtLeast(0)
        stepCard.addFull(
            Segmented(act, ConfigStore.nudgeSteps.map { trim(it) }, stepIdx) { i ->
                ConfigStore.nudgeStep = ConfigStore.nudgeSteps[i]
                act.recreateCurrentPage()
            },
        )
        col.addFull(stepCard, 12f)

        // ---- ① 机位模板（几何预设，原来在「更多」页）：先套一个接近的机位，再往下微调 ----
        val presetCard = Card(
            act,
            "机位模板",
            "先套接近的模板，再用下面位置 / 尺寸微调。",
        )
        for (p in Presets.list) {
            val item = LinearLayout(act).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, act.dp(9f), 0, act.dp(9f))
                isClickable = true
                isFocusable = true
            }
            item.addView(act.tv(p.name, 13f, C.text, bold = true))
            item.addView(act.note(p.note))
            item.setOnClickListener {
                MaskState.set(p.build(size.x, size.y, dens, MaskState.config))
                ConfigStore.lastPresetId = p.id
                act.toast("已套用：${p.name}")
                act.refreshAll()
            }
            presetCard.addFull(item)
            presetCard.addFull(act.divider())
        }
        col.addFull(presetCard, 12f)

        // ---- ① 位置 ----
        val posCard = Card(
            act,
            "位置",
            "点一下走一个步长（当前 ${st}px）；点数值可输入。",
        )
        // 菱形排布：上在上、下在下、左在左、右在右，比原来两行横排更符合手指直觉
        posCard.addFull(
            DiamondPad(act).apply {
                cellDp = 50f
                centerText = "步长\n$st"
                onDirection = { dir ->
                    when (dir) {
                        0 -> MaskState.nudge(0f, -step)
                        1 -> MaskState.nudge(step, 0f)
                        2 -> MaskState.nudge(0f, step)
                        else -> MaskState.nudge(-step, 0f)
                    }
                }
            },
            8f,
        )
        paramRow(act, posCard, "中心 X", "px", 1, 0f, MAXW, getter = { MaskState.config.centerX }) { v ->
            MaskState.edit { it.centerX = v }
        }
        paramRow(act, posCard, "中心 Y", "px", 1, 0f, MAXW, getter = { MaskState.config.centerY }) { v ->
            MaskState.edit { it.centerY = v }
        }
        posCard.addFull(
            chipRow(
                act,
                listOf(
                    "水平居中" to { MaskState.edit { it.centerX = size.x / 2f } },
                    "居中到顶部" to {
                        MaskState.edit {
                            it.centerX = size.x / 2f
                            // 原版默认：上沿距屏幕顶 3.5dp
                            it.centerY = Presets.ORIGINAL_TOP_DP * dens + it.effectiveHeight() / 2f
                        }
                    },
                ),
                8f,
            ),
            4f,
        )
        // 「相机实测位置 / 全屏校准」已提到本页顶部第一张卡（比手动调方便，放最前面）。
        col.addFull(posCard, 12f)

        // ---- ④ 尺寸：宽高 + 四边（菱形选边，和取景页同一套操作）----
        val sizeCard = Card(
            act,
            "尺寸 · 四边独立",
            "先调宽高；哪条边不齐，用菱形选中后 −/+ 推（长按 ×10）。",
        )
        paramRow(
            act, sizeCard, "宽度", "px", 1, 0.5f, MAXW,
            getter = { MaskState.config.width },
        ) { v -> MaskState.edit { it.width = v } }
        paramRow(
            act, sizeCard, "高度", "px", 1, 0.5f, MAXW,
            getter = { MaskState.config.height },
        ) { v -> MaskState.edit { it.height = v } }

        val edgePanel = EdgePanel(act)
        sizeCard.addFull(edgePanel, 8f)
        act.registerRefresh { edgePanel.refresh() }

        sizeCard.addFull(
            chipRow(
                act,
                listOf(
                    "等比 −$st" to { MaskState.grow(-step) },
                    "等比 +$st" to { MaskState.grow(step) },
                    "四边归零" to {
                        MaskState.edit {
                            it.edgeLeft = 0f
                            it.edgeRight = 0f
                            it.edgeTop = 0f
                            it.edgeBottom = 0f
                        }
                    },
                ),
                6f,
            ),
            6f,
        )
        val sizeReadout = act.tv("", 10.5f, C.dim)
        sizeReadout.typeface = android.graphics.Typeface.MONOSPACE
        sizeCard.addFull(sizeReadout, 6f)
        act.registerRefresh {
            val c = MaskState.config
            sizeReadout.text = "实际 %.1f × %.1f px　四边 左%+.1f 上%+.1f 右%+.1f 下%+.1f"
                .format(
                    c.effectiveWidth(), c.effectiveHeight(),
                    c.edgeLeft, c.edgeTop, c.edgeRight, c.edgeBottom,
                )
        }
        col.addFull(sizeCard, 12f)

        // ---- ⑤ 整体缩放（仍然属于尺寸，紧跟在尺寸卡后面）----
        val scaleCard = Card(act, "尺寸 · 整体缩放", "在四边扩展之外统一缩放，100% 为不缩放")
        val scaleRow = ParamRow(
            act, "整体缩放", "%", 1, 2f, 2000f,
            { MaskState.config.scale * 100f },
            { v -> MaskState.edit { it.scale = v / 100f } },
        )
        scaleRow.step = 1f
        scaleCard.addView(scaleRow, LinearLayout.LayoutParams(-1, -2))
        val scaleSlider = MiniSlider(act, 2f, 2000f, 0.5f, logScale = true).apply {
            value = MaskState.config.scale * 100f
            onChanged = { v -> MaskState.edit(persist = false) { it.scale = v / 100f } }
            onReleased = { MaskState.persist() }
        }
        scaleCard.addFull(scaleSlider, 2f)
        act.registerRefresh {
            scaleRow.refresh()
            scaleSlider.value = MaskState.config.scale * 100f
        }
        col.addFull(scaleCard, 12f)

        // ---- ⑥ 形状与旋转（几何，原来在「校色」页）----
        val shapeCard = Card(act, "形状与旋转")
        val shapeIdx = when (MaskState.config.shape) {
            SHAPE_ROUND_RECT -> 1
            SHAPE_RECT -> 2
            else -> 0
        }
        val shapeSeg = Segmented(act, listOf("椭圆 / 圆", "圆角矩形", "矩形"), shapeIdx) { i ->
            MaskState.edit {
                it.shape = when (i) {
                    1 -> SHAPE_ROUND_RECT
                    2 -> SHAPE_RECT
                    else -> SHAPE_ELLIPSE
                }
            }
        }
        shapeCard.addFull(shapeSeg)
        // 套用机位模板 / 恢复默认模板会改 shape，高亮必须跟着配置走，否则按钮显示的和实际画的不一致
        act.registerRefresh {
            shapeSeg.sync(
                when (MaskState.config.shape) {
                    SHAPE_ROUND_RECT -> 1
                    SHAPE_RECT -> 2
                    else -> 0
                },
            )
        }
        act.verticalSpacer(2f)
        paramRow(act, shapeCard, "圆角半径", "px", 1, 0f, 4000f, getter = { MaskState.config.cornerRadius }) { v -> MaskState.edit { it.cornerRadius = v } }
        val rotRow = paramRow(
            act, shapeCard, "旋转角度", "°", 1, -180f, 180f,
            getter = { MaskState.config.rotation },
        ) { v -> MaskState.edit { it.rotation = v } }
        rotRow.step = 0.5f
        col.addFull(shapeCard, 12f)

        // ---- ⑦ 边缘羽化（几何过渡，原来在「校色」页）----
        val featherCard = Card(act, "边缘羽化", "0 = 硬边；羽化用同心环带实现，不会叠黑")
        val featherRow = ParamRow(
            act, "羽化半径", "px", 1, 0f, 300f,
            { MaskState.config.feather },
            { v -> MaskState.edit { it.feather = v } },
        )
        featherRow.step = 0.5f
        featherCard.addView(featherRow, LinearLayout.LayoutParams(-1, -2))
        val featherSlider = MiniSlider(act, 0f, 300f, 0.5f).apply {
            value = MaskState.config.feather
            onChanged = { v -> MaskState.edit(persist = false) { it.feather = v } }
            onReleased = { MaskState.persist() }
        }
        featherCard.addFull(featherSlider, 2f)
        val featherIdx = when (MaskState.config.featherMode) {
            FEATHER_INNER -> 1
            FEATHER_BOTH -> 2
            else -> 0
        }
        val featherSeg = Segmented(act, listOf("向外羽化", "向内羽化", "两侧"), featherIdx) { i ->
            MaskState.edit {
                it.featherMode = when (i) {
                    1 -> FEATHER_INNER
                    2 -> FEATHER_BOTH
                    else -> FEATHER_OUTER
                }
            }
        }
        featherCard.addFull(featherSeg, 6f)
        act.registerRefresh {
            featherRow.refresh()
            featherSlider.value = MaskState.config.feather
            featherSeg.sync(
                when (MaskState.config.featherMode) {
                    FEATHER_INNER -> 1
                    FEATHER_BOTH -> 2
                    else -> 0
                },
            )
        }
        col.addFull(featherCard, 12f)

        val tip = Card(act, "对齐思路")
        tip.addFull(
            act.note("套模板或实测定位 → 调宽高 → 菱形推到接缝 → 加 1~3px 羽化。"),
        )
        col.addFull(tip, 12f)

        page.addView(
            col,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ),
        )
        return act.scrollWrap(page)
    }

    // ------------------------------------------------------------------
    // 色差对比（"还有没有色差"这件事要看得见、也要读得出数）
    // ------------------------------------------------------------------

    /**
     * 色差对照。
     *
     * 原版 App 的做法只有两样：孔位上一个小色块（就是我们的遮罩本身），
     * 外加一条从测试底色渐变到透明的背景。这里照做，不额外挂对比条——
     * 选个底色，它会以遮罩为中心向外渐隐，颜色直接显示在摄像头位置上，
     * 接缝有没有色差一眼就能看出来；要数字的话下面有 ΔE 读数。
     */
    private fun compareCard(act: MainActivity): LinearLayout {
        val card = Card(
            act,
            "测试底色",
            "红/绿/蓝记色差，灰阶生成亮度曲线；选底色 → 调颜色 → 「记录当前档」。",
        )
        card.addFull(backdropStyleRow(act), 2f)
        card.addFull(
            backdropGrid(act) { color ->
                MaskState.pickBackdrop(color)
                if (MaskState.lastBackdropNote.isNotEmpty()) {
                    act.toast(MaskState.lastBackdropNote)
                }
                act.refreshAll()
            },
            6f,
        )

        // 1.12.0：旧版「换底色自动补偿 / 一键补偿全部底色 / 等效 ΔE·拟合曲线三模式」
        // 全部收掉 —— 切换底色现在只换对照板、绝不动参数，这些开关点了也不会生效。
        // 1.12.0：主页这里原本还挂了第三套「ΔE → α 标定曲线」（三模式 + 图表 +
        // 记录点 + 从模型生成 + 闭环取色）。它与精调页的校色曲线重复，且切换底色
        // 不再自动补偿，已整体并入「颜色 + 亮度双曲线」，这里只保留 ΔE 读数。

        val readout = act.tv("", 11.5f, C.sub)
        readout.setLineSpacing(act.dpf(2.5f), 1f)
        card.addFull(readout, 10f)

        card.addFull(
            act.note("ΔE 越接近 0 越准（<1 看不出，>3.5 明显）"),
            6f,
        )
        act.registerRefresh {
            val bg = MaskState.config.testBackdrop
            if (bg == 0) {
                // 进校色页会自动铺上对照底色，这里是"页面之外"的防御态，不该出现
                readout.text = "当前未铺测试底色；进「校色」页会自动铺上对照底色"
                readout.setTextColor(C.sub)
            } else {
                val style = if (MaskState.config.backdropStyle == BACKDROP_GRADIENT) "渐变" else "纯色"
                readout.text = "${TestBackdrop.nameOf(bg)} ${ColorCompare.hex(bg)} · $style　" +
                    deltaText(act, MaskState.config)
                readout.setTextColor(C.text)
            }
        }
        return card
    }

    /** 「合成色 · ΔE · 通道偏移」一行读数 */
    private fun deltaText(act: MainActivity, c: MaskConfig): String {
        val bg = c.testBackdrop
        if (bg == 0) return "底色未铺，暂无 ΔE（先选一块测试底色）"
        val comp = c.compositeOver(bg, BrightnessProbe.screen(act))
        val dr = android.graphics.Color.red(comp) - android.graphics.Color.red(bg)
        val dg = android.graphics.Color.green(comp) - android.graphics.Color.green(bg)
        val db = android.graphics.Color.blue(comp) - android.graphics.Color.blue(bg)
        val de = ColorCompare.deltaE(comp, bg)
        return ("合成 %s　ΔE %.1f（%s）　ΔR %+d  ΔG %+d  ΔB %+d")
            .format(ColorCompare.hex(comp), de, ColorCompare.deltaLevel(de), dr, dg, db)
    }

    /** 18 档测试底色，5 个一行；选中态用主题色描边 */
    /**
     * 底色的画法开关：纯色 / 渐变。
     *
     * 只改「怎么铺」，不改「铺哪儿」——范围永远跟着遮罩（见 MaskRenderer.drawBackdrop）。
     */
    private fun backdropStyleRow(act: MainActivity): LinearLayout {
        val row = LinearLayout(act).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val solid = act.chip("纯色") { MaskState.edit { it.backdropStyle = BACKDROP_SOLID } }
        val grad = act.chip("渐变") { MaskState.edit { it.backdropStyle = BACKDROP_GRADIENT } }
        row.addView(
            solid,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = act.dp(6f)
            },
        )
        row.addView(grad, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

        act.registerRefresh {
            val s = MaskState.config.backdropStyle
            for ((v, on) in listOf(solid to (s == BACKDROP_SOLID), grad to (s == BACKDROP_GRADIENT))) {
                v.background = rippleOf(roundRect(if (on) C.accent else C.card2, act.dpf(10f)))
                v.setTextColor(if (on) 0xFFFFFFFF.toInt() else C.text)
            }
        }
        return row
    }

    private class SwatchCell(
        val view: TextView,
        val item: TestBackdrop.Item,
    )

    private fun backdropGrid(act: MainActivity, onPick: (Int) -> Unit): LinearLayout {
        val wrap = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL }
        val cells = ArrayList<SwatchCell>()
        val heads = ArrayList<Triple<TextView, String, List<TestBackdrop.Item>>>()

        fun addSection(title: String, items: List<TestBackdrop.Item>) {
            val head = act.tv(title, 11f, C.sub)
            head.setTypeface(null, android.graphics.Typeface.BOLD)
            wrap.addView(
                head,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = act.dp(12f); bottomMargin = act.dp(5f) },
            )
            heads += Triple(head, title, items)
            val perRow = 5
            var index = 0
            var rowIndex = 0
            while (index < items.size) {
                val row = LinearLayout(act).apply { orientation = LinearLayout.HORIZONTAL }
                for (k in 0 until perRow) {
                    val i = index + k
                    val lp = LinearLayout.LayoutParams(0, act.dp(36f), 1f)
                    if (k < perRow - 1) lp.marginEnd = act.dp(6f)
                    if (i >= items.size) {
                        row.addView(View(act), lp)
                        continue
                    }
                    val item = items[i]
                    val cell = act.tv(item.name, 10f, textOnSwatch(item.color)).apply {
                        gravity = Gravity.CENTER
                        isClickable = true
                        isFocusable = true
                        setOnClickListener { onPick(item.color) }
                    }
                    row.addView(cell, lp)
                    cells += SwatchCell(cell, item)
                }
                val rlp = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                )
                if (rowIndex > 0) rlp.topMargin = act.dp(6f)
                wrap.addView(row, rlp)
                index += perRow
                rowIndex++
            }
        }

        addSection("① 三原色 · 校色（必测）", TestBackdrop.PRIMARY)
        addSection("② 灰阶 · 亮度曲线", TestBackdrop.GRAY)
        addSection("③ 其他颜色 · 可选", TestBackdrop.REF)

        val render = {
            val cur = MaskState.config.testBackdrop
            for (cell in cells) {
                val item = cell.item
                val picked = cur == item.color
                val rec = MaskState.lastRecordFor(item.color) != null
                // 记录过就在名字后面打勾：这一档的 RGB + 颜色 + α 已经进模型了
                cell.view.text = if (rec) "${item.name} ✓" else item.name
                cell.view.background = roundRect(
                    item.color,
                    act.dpf(9f),
                    if (picked) C.accent else C.stroke,
                    act.dpf(if (picked) 2f else 1f),
                )
                cell.view.setTextColor(textOnSwatch(item.color))
                cell.view.setTypeface(
                    null,
                    if (picked) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL,
                )
            }

            for ((head, title, items) in heads) {
                val done = items.count { MaskState.lastRecordFor(it.color) != null }
                val need = items.count { it.required }
                val doneNeed = items.count { it.required && MaskState.lastRecordFor(it.color) != null }
                head.text = if (need > 0) "$title · $done/${items.size}（必测 $doneNeed/$need）"
                else "$title · $done/${items.size}"
                head.setTextColor(if (need > 0 && doneNeed < need) C.warn else C.sub)
            }
        }
        act.registerRefresh(render)
        render()
        return wrap
    }

    /** 从已安装包里读版本名，避免「关于」里写死一个版本号跟实际对不上 */
    private fun appVersion(act: MainActivity): String = try {
        act.packageManager.getPackageInfo(act.packageName, 0).versionName ?: "?"
    } catch (t: Throwable) {
        "?"
    }

    /** 色块上的字：亮底用深字、暗底用浅字，保证 18 档都读得清 */
    private fun textOnSwatch(color: Int): Int {
        if (color == 0) return C.sub
        val r = android.graphics.Color.red(color)
        val g = android.graphics.Color.green(color)
        val b = android.graphics.Color.blue(color)
        val lum = (0.299 * r + 0.587 * g + 0.114 * b) / 255.0
        return if (lum > 0.62) 0xFF101820.toInt() else 0xFFF2F6FC.toInt()
    }

    private fun startCalibration(act: MainActivity) {
        if (MaskState.channel == MaskState.CHANNEL_LSP) {
            act.toast("LSPosed 通道只负责常驻显示，全屏校准请先切到 A 悬浮窗或 B 无障碍；也可直接输入位置/尺寸微调")
            return
        }
        if (MaskState.channel == MaskState.CHANNEL_OFF) {
            val overlay = Priv.hasOverlay(act)
            val accessibility = Priv.accessibilityEnabled(act)
            when {
                overlay -> MaskState.setChannel(MaskState.CHANNEL_SERVICE)
                accessibility -> MaskState.setChannel(MaskState.CHANNEL_ACCESSIBILITY)
                else -> {
                    act.toast("先有一条可用路线：给悬浮窗权限，或开启无障碍")
                    Priv.openOverlaySettings(act)
                    return
                }
            }
        }
        if (MaskState.channel == MaskState.CHANNEL_SERVICE && !Priv.hasOverlay(act)) {
            act.toast("请先授予悬浮窗权限")
            Priv.openOverlaySettings(act)
            return
        }
        if (MaskState.channel == MaskState.CHANNEL_ACCESSIBILITY && !Priv.accessibilityEnabled(act)) {
            act.toast("无障碍服务未启用")
            Priv.openAccessibilitySettings(act)
            return
        }
        MaskService.start(act)
        MaskState.setCalibration(true)
        act.toast("拖动遮罩对齐摄像头，完成后点底部「完成」")
    }

    // ==================================================================
    // 2. 校色（颜色 / 亮度 / 标定）
    // ==================================================================

    /**
     * 颜色组：亮度 S / 颜色 / 不透明度 / 测试底色 / 记录当前档。
     *
     * 全部颜色相关入口都归到「校色」页（默认第一页）；几何（位置/尺寸/形状/羽化/步长/机位模板）
     * 统一在「校准」页，不再跨页找同一个参数。
     */
    private fun colorGroup(act: MainActivity): LinearLayout {
        val col = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL }

        // ---- ① 亮度 S（只读补偿读数）+ 颜色（手动调，固定基准）----
        // 说法：颜色 R/G/B 与不透明度 α 是标定好的**固定基准**，用户手动定、不随亮度变；
        // 以前"亮度生效挂在 α 上"，现在把它搬到 S 上 —— S 是给用户看的亮度补偿读数，
        // 由曲线按当前发光量 Y = f(B底色, 系统亮度) 算出该补偿多少，实时跟随、刻度细分到小数。
        // S 只让这一块发白/发黑，不改色差；色差仍由 R/G/B 单独管。
        val colorCard = Card(
            act,
            "亮度 · 颜色",
            "R/G/B 定色差，总不透明度定浓度；S 只做亮度补偿，拖动仅预览。",
        )
        // 亮度补偿跟随开关：能读到系统亮度 + 有曲线 → 默认开；读不到 → 自动暂停（开关保持开、条件恢复即恢复）。
        // 手动改颜色/总不透明度会把开关置 false（保证改动立刻生效），这里同步回显真实状态。
        val followRow = act.toggleRow(
            "亮度补偿跟随（默认开）",
            "系统亮度可读且已生成曲线时生效；读不到自动暂停。",
            ConfigStore.brightnessFollow,
        ) { on ->
            act.toast(MaskState.setBrightnessFollow(on))
            act.refreshAll()
        }
        colorCard.addFull(followRow, 6f)
        act.registerRefresh {
            (followRow.getChildAt(1) as? MiniSwitch)?.checked = ConfigStore.brightnessFollow
        }
        // S 刻度：−50..+50，0 在正中；只读，触摸不改。
        val sRow = LinearLayout(act).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; minimumHeight = act.dp(48f) }
        val sLabel = act.tv("亮度 S", 12.5f, C.sub).apply { isSingleLine = true }
        sRow.addView(sLabel, LinearLayout.LayoutParams(act.dp(56f), LinearLayout.LayoutParams.WRAP_CONTENT))
        // 可拖，但只做预览：拖到哪就用那个 S 算"这一刻长什么样"给用户看，不写配置、不改实际渲染。
        val sGauge = MiniSlider(act, -50f, 50f).apply { interactive = true }
        sRow.addView(sGauge, LinearLayout.LayoutParams(0, act.dp(42f), 1f).apply {
            marginStart = act.dp(2f); marginEnd = act.dp(6f)
        })
        val sValue = act.tv("", 11f, C.accent, bold = true).apply {
            typeface = android.graphics.Typeface.MONOSPACE
            gravity = Gravity.CENTER
        }
        sRow.addView(sValue, LinearLayout.LayoutParams(act.dp(64f), LinearLayout.LayoutParams.WRAP_CONTENT))
        colorCard.addFull(sRow, 0f)
        // previewGauge = 用户拖到的刻度（NaN = 没在预览、跟随自动值）。
        var previewGauge = Float.NaN
        // 细分到两位小数：亮度 / 底色一变读数就动，不再被整数刻度压成同一格。
        fun refreshS() {
            val auto = MaskState.currentSGauge()
            val g = if (previewGauge.isNaN()) auto else previewGauge
            sGauge.value = g
            sValue.text = if (previewGauge.isNaN()) "%+.2f".format(g) else "%+.2f*".format(g)
        }
        act.registerRefresh { refreshS() }
        act.registerLiveTicker { refreshS() }   // 自动亮度下 observer 不触发时，靠轮询兜底

        // ---- 校色精度：下面「总不透明度 / R/G/B」数值右侧 −/+ 每次推进量 ----
        // 旧版这个刻度放在「校准」页且只管几何，校色页的 −/+ 是写死的，所以改了没反应。
        // 现在独立成校色精度、放进颜色卡紧挨它控制的行：改完下次点 −/+ 立即按新精度走。
        val tuneRow = LinearLayout(act).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            minimumHeight = act.dp(42f)
        }
        tuneRow.addView(
            act.tv("校色精度", 12f, C.sub).apply { isSingleLine = true },
            LinearLayout.LayoutParams(act.dp(54f), LinearLayout.LayoutParams.WRAP_CONTENT),
        )
        val tuneIdx = when (ConfigStore.tuneStep) {
            0.01f -> 0
            0.1f -> 1
            else -> 2
        }
        tuneRow.addView(
            Segmented(act, listOf("0.01", "0.1", "1"), tuneIdx) { i ->
                ConfigStore.tuneStep = when (i) { 0 -> 0.01f; 1 -> 0.1f; else -> 1f }
            },
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
        )
        colorCard.addFull(tuneRow, 0f)

        // 总不透明度：可拖的浓度基准 α₀。三格已设时等比缩放它们 ⇒ e_c/α 比值不变，
        // 颜色不动、只变深浅；渲染时再让 S 在它上面做亮度补偿。三格全空时它就是纯浓度滑杆。
        val alphaRow = FineRow(
            act, "总不透明度", 0f, 100f, 2, "%", snap = 0.01f,
            fineStep = { ConfigStore.tuneStep },
            getter = { MaskState.config.alpha.coerceIn(0f, 1f) * 100f },
            onChange = { v -> MaskState.setAlphaBase(v / 100f) },
        )
        colorCard.addFull(alphaRow, 0f)
        alphaRow.onReleased = { MaskState.persist() }
        act.registerRefresh { alphaRow.refresh() }

        // 三个 0–255 的颜色滑杆：直接定色差，与该通道压暗量反解闭环。
        val colorNames = arrayOf("红色 R", "绿色 G", "蓝色 B")
        val colorGetters = arrayOf(
            { MaskState.config.red.toFloat() },
            { MaskState.config.green.toFloat() },
            { MaskState.config.blue.toFloat() },
        )
        for (i in 0..2) {
            val row = FineRow(
                act, colorNames[i], 0f, 255f, 0, "", snap = 1f,
                // 颜色是 0–255 整数，步长小于 1 无意义，bump 内部会兜底按 1 走。
                fineStep = { ConfigStore.tuneStep },
                getter = colorGetters[i],
                onChange = { v -> MaskState.setColor(i, v.roundToInt()) },
            )
            colorCard.addFull(row, 0f)
            row.onReleased = { MaskState.persist() }
            act.registerRefresh { row.refresh() }
        }

        // 预览色条：显示「这一刻遮罩后看到的最终颜色」P = (1−α)B + αC。
        // 拖动 S 时用拖到的 S 算、松手后回自动；底色未知就直接显示遮罩色。
        val previewBar = View(act)
        colorCard.addView(
            previewBar,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, act.dp(10f)).apply {
                topMargin = act.dp(6f)
            },
        )

        val hexLine = act.tv("", 10.5f, C.dim)
        hexLine.typeface = android.graphics.Typeface.MONOSPACE
        colorCard.addFull(hexLine, 4f)
        fun refreshHex() {
            val c = MaskState.config
            val curveOn = MaskState.brightnessCurveActive()
            val bright = MaskState.currentBrightness()
            val bg = c.sceneColor()
            val gauge = MaskState.currentSGauge()
            hexLine.text = buildString {
                append("R%d G%d B%d · α %.2f%% · S %+.2f".format(
                    c.red, c.green, c.blue, c.alpha * 100f, gauge))
                if (!previewGauge.isNaN()) {
                    val pc = c.colorForGauge(previewGauge, bg)
                    append(" · 预览 → #%06X".format(pc and 0xFFFFFF))
                } else if (!curveOn) {
                    append(" · 亮度补偿未跟随")
                }
            }
            hexLine.setTextColor(if (curveOn) C.warn else C.dim)
            // 色条：预览/自动都显示合成色 P=(1−α)B+αC；底色未知就显示遮罩色
            val barC = if (previewGauge.isNaN()) c.effectiveColor(bright) else c.colorForGauge(previewGauge, bg)
            val barA = if (previewGauge.isNaN()) c.effectiveAlpha(bright, bg) else c.alphaForGauge(previewGauge, bg)
            val barColor = if (bg == com.udcmask.core.DarkScene.UNKNOWN_BG) barC
                           else ColorCompare.composite(bg, barC, barA)
            previewBar.background = roundRect(0xFF000000.toInt() or (barColor and 0xFFFFFF), act.dpf(5f))
        }
        act.registerRefresh { refreshHex() }
        act.registerLiveTicker { refreshHex() }   // 同上：亮度/底色一变就重算，不等 observer

        // S 滑杆交互：拖动只预览（记下刻度、重算读数，不写配置、不改渲染）；
        // 松手立即回到原点——原点值走曲线算出的自动 S（currentSGauge），恢复实时跟随。
        val restorePreview = Runnable {
            previewGauge = Float.NaN
            act.clearStripPreview()   // 顶部投影恢复真实色 / α
            if (sGauge.isAttachedToWindow) {
                refreshS()
                refreshHex()
            }
        }
        sGauge.onChanged = { v ->
            // 无论有没有校准数值、不透明度多少：刻度正 → 向白混（提亮），负 → 向黑混（压暗）。
            // 只预览：记下刻度、重算读数、打顶部投影；不写配置、不改常驻遮罩。
            previewGauge = v
            sGauge.removeCallbacks(restorePreview)
            refreshS()
            refreshHex()
            val c = MaskState.config
            val bg = c.sceneColor()
            act.setStripPreview(
                c.colorForGauge(v, bg),
                c.alphaForGauge(v, bg),
            )
        }
        sGauge.onReleased = { sGauge.post(restorePreview) }   // 放手即回弹到曲线值

        // 记录 / 清除标定：紧挨着颜色/不透明度滑杆。
        // 「记录当前档」= 把当前底色 + 系统亮度 + 当前 RGB + 总不透明度 α 直接入库，无确认框；
        // 纯红/绿/蓝档入库后，三通道压暗量会自动从库里读出（不需要二次写入）。
        // 「清除当前档」= 删当前选中底色这一档（纯色档同时归零对应通道），先确认；全部清在下方。
        colorCard.addFull(
            chipRow(
                act,
                listOf(
                    "记录当前档" to {
                        val (_, msg) = MaskState.recordCalibSample()
                        act.toast(msg)
                        act.refreshAll()
                    },
                    "清除当前档" to {
                        AlertDialog.Builder(act)
                            .setTitle("清除当前档的标定数据？")
                            .setMessage(
                                "会删除 ${MaskState.backdropLabel()} 的标定点；\n" +
                                    "若是纯红/绿/蓝档，对应通道压暗量也会归零。\n" +
                                    "其余底色、当前遮罩颜色与总不透明度保留。",
                            )
                            .setNegativeButton("取消", null)
                            .setPositiveButton("清除") { _, _ ->
                                val (_, msg) = MaskState.clearCurrentCalib()
                                act.toast(msg)
                                act.refreshAll()
                            }
                            .show()
                    },
                ),
                10f,
                accentIndex = 0,
            ),
            0f,
        )

        col.addFull(colorCard, 12f)

        // ---- ② 测试底色（颜色组的延伸：有没有色差全靠它判断，紧跟颜色卡）----
        // 1.19.0「功能归类」时这一行调用被连着注释一起删了，只剩下面那个 return，
        // 于是整张卡（18 档底色 + ΔE 读数）从界面上彻底消失 —— 而校色的第一步
        // 恰恰是"铺一档底色看接缝"，没有它，「记录当前标定点」根本无从下手。
        col.addFull(compareCard(act), 12f)
        return col
    }

    fun tune(act: MainActivity): View {
        val page = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL }
        val col = act.column()

        // 这一页按校色步骤排：颜色/亮度 + 测试底色 → 校色操作（套用并计算 / 清除）→ 三通道读数/曲线。
        // 调完颜色、铺好底色立刻就能点「套用并计算」，不用翻过整张曲线/图表卡；
        // 读数与曲线留在下面做核对与回看。
        col.addFull(colorGroup(act), 12f)
        col.addFull(calibActionCard(act), 12f)
        col.addFull(dualCurveCard(act), 12f)

        // 形状 / 羽化 / 微调步长属于几何与操作偏好，已统一挪到「校准」页。
        // 1.12.0：旧四张补偿卡已合并进 dualCurveCard，重复入口全部收掉。

        // ---- 显示（全部显示类开关集中在这里；「启用遮罩」总开关在「运行」页）----
        val dispCard = Card(act, "显示与取色", "显示辅助开关与实时取色（默认关）。")
        dispCard.addFull(
            act.toggleRow("显示网格 / 坐标", "绘制辅助线与坐标，只在看位置时打开", MaskState.config.showGuides) { on ->
                MaskState.edit { it.showGuides = on }
            },
        )
        dispCard.addFull(
            act.toggleRow(
                "遮罩描边（1px 蓝边）",
                "只用于看清遮罩边界，不影响补偿",
                MaskState.config.showOutline,
            ) { on -> MaskState.edit { it.showOutline = on } },
        )
        dispCard.addFull(
            act.toggleRow(
                "遮罩不可见时画提示框",
                "不透明度很低时关掉它，避免提示框挡住色块；默认开",
                MaskState.config.showHiddenHint,
            ) { on -> MaskState.edit { it.showHiddenHint = on } },
        )
        dispCard.addFull(
            act.toggleRow(
                "实时取色精算亮度（可选，默认关）",
                "用框外真实屏色精算亮度；耗电、需无障碍。默认走系统亮度估算。",
                ConfigStore.autoSampleScreen,
            ) { on ->
                MaskState.setAutoSample(on)
                act.toast(
                    if (on) "已开启实时取色：离开本 App 后立即按真实屏色取色"
                    else "已关闭：亮度改走系统亮度估算（不截图）"
                )
                act.refreshAll()
            },
        )
        val autoSampleLine = act.tv("", 10.5f, C.sub)
        autoSampleLine.setLineSpacing(act.dpf(2f), 1f)
        dispCard.addFull(autoSampleLine, 4f)

        // ---- 采样间隔（可选）：默认按内置节奏（1.8s + 静止自动放慢）走，
        //      只有打开上面的「实时取色精算」才展开；关掉时整块收起，保持界面简洁 ----
        val freqBox = LinearLayout(act).apply {
            orientation = LinearLayout.VERTICAL
            visibility = if (ConfigStore.autoSampleScreen) View.VISIBLE else View.GONE
        }
        val freqTitle = act.tv("采样间隔（默认 1800ms）", 12.5f, C.text, bold = true)
        freqBox.addFull(freqTitle, 12f)
        // 采样间隔（ms），1ms 起不设人工上限（输入框可填任意正整数）；对数刻度让低端也有分辨率；
        // 松手/输入后立即按新间隔重排（内部会等上一帧生效，顺延时长不展示）
        val timeRow = FineRow(
            act, "采样间隔", 1f, Int.MAX_VALUE.toFloat(), 0, "ms", snap = 1f,
            fineStep = { 100f },
            getter = { ConfigStore.sampleIntervalMs.toFloat() },
            onChange = { v -> ConfigStore.sampleIntervalMs = v.roundToInt() },
            logScale = true,
        )
        timeRow.onReleased = { MaskState.onSampleSettingsChanged() }
        freqBox.addFull(timeRow, 0f)

        val adaptiveRow = act.toggleRow(
            "画面静止时自动放慢（省电）",
            "画面不变时 ×2 → ×4 逐步放慢，有变化立即恢复；默认开。",
            ConfigStore.sampleAdaptive,
        ) { on ->
            ConfigStore.sampleAdaptive = on
            MaskState.onSampleSettingsChanged()
        }
        freqBox.addFull(adaptiveRow, 4f)
        dispCard.addFull(freqBox, 0f)

        act.registerRefresh {
            val acc = Priv.accessibilityEnabled(act)
            val serving = MaskAccessibilityService.isRunning()
            val samplingOn = ConfigStore.autoSampleScreen
            freqBox.visibility = if (samplingOn) View.VISIBLE else View.GONE
            timeRow.refresh()
            (adaptiveRow.getChildAt(1) as? MiniSwitch)?.checked = ConfigStore.sampleAdaptive
            val cfgLine = if (samplingOn) "采样：${ConfigStore.sampleSummary()}\n" else ""
            autoSampleLine.text = cfgLine + "取色状态：" + MaskState.autoSampleNote +
                if (samplingOn && (!acc || !serving)) "（无障碍未启用）" else ""
        }
        col.addFull(dispCard, 12f)

        page.addView(
            col,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ),
        )
        return act.scrollWrap(page)
    }

    // ==================================================================
    // 2.1 校色（一键）
    // ==================================================================

    /**
     * 校色主操作卡：紧跟在「亮度 · 颜色 + 测试底色」之后、三通道读数/曲线之前。
     *
     * 调完颜色、铺好底色就能随手「套用并计算」，不再压到整张曲线/图表卡之后；
     * 主按钮 52dp + 15sp 加粗，清除用浅红描边危险按钮。
     */
    private fun calibActionCard(act: MainActivity): LinearLayout {
        val card = Card(
            act,
            "校色操作（套用 / 清除）",
            "把三通道压暗量算成公共 α 与遮罩颜色，不动位置与尺寸。",
        )
        val summary = act.tv("", 11.5f, C.sub)
        summary.setLineSpacing(act.dpf(2f), 1f)
        card.addFull(summary, 4f)

        val applyBtn = act.button("套用并计算", primary = true, heightDp = 48f) {
            act.toast(MaskState.applyUniversal())
            act.refreshAll()
        }
        applyBtn.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 15f)
        card.addFull(applyBtn, 10f)

        card.addFull(
            act.dangerButton("清除全部校色数据", heightDp = 48f) {
                AlertDialog.Builder(act)
                    .setTitle("清除全部校色数据？")
                    .setMessage("会清空所有标定点、三通道压暗量和已生成的曲线。\n当前遮罩颜色 R/G/B 与总不透明度会保留。")
                    .setNegativeButton("取消", null)
                    .setPositiveButton("清除") { _, _ ->
                        val (_, msg) = MaskState.clearAllCalib()
                        act.toast(msg)
                        act.refreshAll()
                    }
                    .show()
            },
            8f,
        )
        card.addFull(
            act.note("清除只删校色数据；套用只写颜色与 α，不改当前颜色与总不透明度。", C.dim),
            4f,
        )
        act.registerRefresh {
            val n = MaskState.calibSampleCount()
            val m = MaskState.dualCurveModel()
            val u = m.universal
            summary.text = when {
                n == 0 -> "还没有标定点：先调颜色，再点「记录当前档」"
                u == null -> "已记录 $n 点 · 三原色不齐，套用仅写 α"
                else -> "已记录 $n 点 → 公共 α %.2f%% · #%06X".format(
                    u.alpha * 100f, u.color and 0xFFFFFF,
                )
            }
        }
        return card
    }

    /**
     * 校色：**三通道 α → 公共 α → 三个颜色值**，一条链走完。
     *
     * 界面上没有「口径」可选项，因为口径由式子唯一确定：α = max(e_c)、C_c = 255(1−e_c/α)。
     * 唯一需要人给的是三条通道各自的不透明度 e_c —— 在纯红/纯绿/纯蓝三档底色下
     * 各调一次「看不见接缝」，记录会自动把它们填进来。
     */
    private fun dualCurveCard(act: MainActivity): LinearLayout {
        val card = Card(
            act,
            "三通道校色（色差）",
            "纯红/绿/蓝各记一档 → 算公共 α 与颜色；灰阶记录生成亮度曲线。",
        )

        val level = act.tv("", 11.5f, C.text, bold = true)
        level.setLineSpacing(act.dpf(2f), 1f)
        card.addFull(level, 2f)

        // ---- 三通道压暗量 e（只读显示）：套用时 α=max(e)、C=255(1−e/α) ----
        // 用户不直接调这三格：纯红/纯绿/纯蓝档点「记录当前档」直接入库，这里自动读出该档 α。
        // 三格一样 ⇒ C 全 0（纯黑）：那是「三色无差别」的正确结果，不是算失败。
        card.addFull(act.tv("通道压暗量 e（只读）", 11.5f, C.text, bold = true), 10f)
        card.addFull(
            act.note("三格相同 = 纯黑无色差；只想遮黑、不调色差可不管。", C.dim),
        )
        val needNames = arrayOf("R 压暗", "G 压暗", "B 压暗")
        val needRaw: List<() -> Float> = (0..2).map { idx ->
            { MaskState.effectiveNeedAlphas()[idx] }
        }
        for (i in 0..2) {
            val row = LinearLayout(act).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = act.dp(44f)
            }
            val lbl = act.tv(needNames[i], 12.5f, C.sub).apply { isSingleLine = true }
            row.addView(lbl, LinearLayout.LayoutParams(act.dp(64f), LinearLayout.LayoutParams.WRAP_CONTENT))
            val bar = MiniSlider(act, 0f, 120f).apply { interactive = false }
            row.addView(bar, LinearLayout.LayoutParams(0, act.dp(40f), 1f).apply {
                marginStart = act.dp(2f); marginEnd = act.dp(6f)
            })
            val valView = act.tv("", 12f, C.accent, bold = true).apply {
                typeface = android.graphics.Typeface.MONOSPACE
                gravity = Gravity.CENTER
            }
            row.addView(valView, LinearLayout.LayoutParams(act.dp(64f), LinearLayout.LayoutParams.WRAP_CONTENT))
            card.addFull(row, 0f)
            act.registerRefresh {
                val v = needRaw[i]()
                if (v > 0f) {
                    bar.value = (v * 100f).coerceIn(0f, 120f)
                    valView.text = "%.2f%%".format(v * 100f)
                    valView.setTextColor(C.accent)
                } else {
                    bar.value = 0f
                    valView.text = "未设"
                    valView.setTextColor(C.dim)
                }
            }
        }

        // 套用 / 清除独立成「校色操作」卡，放在本页最后一步（本卡之后）。

        // 唯一保留的开关：它决定纯黑画面要不要淡出，是真实可见的取舍，不是算法口径。
        val darkToggle = act.toggleRow(
            "OLED 暗场抑制",
            "纯黑画面淡到 0，避免点亮黑屏；LCD 可关。",
            MaskState.config.darkSuppress,
        ) { on ->
            MaskState.edit { it.darkSuppress = on }
            act.toast(if (on) "暗场抑制已开" else "暗场抑制已关")
            act.refreshAll()
        }
        card.addFull(darkToggle, 8f)

        val liveLine = act.tv("", 10.5f, C.sub)
        card.addFull(liveLine, 6f)

        val chart = DualCurveChartView(act)
        card.addFull(chart, 6f)

        // 详细报告（多段数据文本）不再直接铺在页面上：图表看趋势，要看原始数据时再点开
        var reportKey = Int.MIN_VALUE
        var reportText = ""
        card.addFull(
            act.button("查看详细数据报告", primary = false, heightDp = 44f) {
                act.showTextDialog("校色详细报告", reportText.ifBlank { "暂无详细报告" })
            },
            8f,
        )

        // 报告要扫一遍候选 α，拖滑杆时不能每帧重算
        act.registerRefresh {
            val cfg = MaskState.config
            val m = MaskState.dualCurveModel()
            val b = MaskState.currentBrightness()
            val bOk = MaskState.brightnessKnown()

            level.text = if (m.hasColorInfo) {
                "公共 α %.2f%% · 遮罩色 #%06X".format(
                    m.universal?.alpha?.times(100f) ?: 0f,
                    DualCurve.colorNow(m) and 0xFFFFFF,
                )
            } else {
                "纯黑无色差：三通道压暗量未设或相同"
            }
            level.setTextColor(if (m.hasColorInfo) C.accent else C.sub)

            chart.brightLine = m.brightLine
            chart.colorLine = m.colorLine
            chart.lumLine = m.lumLine
            chart.band = m.band.map { Triple(it.bright, it.lo, it.hi) }
            chart.currentX = cfg.curveX(b)
            chart.axisIsY = true
            chart.axisXLabel = LumAxis.describe(cfg.curveX(b), b)
            chart.compColorNow = DualCurve.colorNow(m)

            val curA = cfg.alpha
            val nowA = if (m.hasBrightnessCurve && cfg.curveEnabled) {
                cfg.effectiveAlpha(b, cfg.sceneColor())
            } else curA
            liveLine.text = "生效 α %.2f%% · 标定点 %d 个".format(nowA * 100f, MaskState.calibSampleCount())

            // 缓存键覆盖 report() 的全部入参：样本、α/RGB/曲线/暗场/底色(决定 Y)/亮度/有效三通道 e/亮度可用性。
            val need = MaskState.effectiveNeedAlphas()
            val samples = MaskState.calibSamples()
            val k = samples.hashCode() * 31 +
                (if (cfg.darkSuppress) 19 else 0) +
                java.lang.Float.floatToIntBits(cfg.alpha) * 3 +
                (b * 10000f).toInt() * 7 +
                cfg.sceneColor() * 13 +
                ((cfg.red shl 16) or (cfg.green shl 8) or cfg.blue) * 17 +
                (if (cfg.curveEnabled) 23 else 0) +
                cfg.curve.hashCode() * 29 +
                (if (bOk) 5 else 0) +
                (if (ConfigStore.brightnessFollow) 37 else 0) +
                java.lang.Float.floatToIntBits(need[0]) +
                java.lang.Float.floatToIntBits(need[1]) * 3 +
                java.lang.Float.floatToIntBits(need[2]) * 5
            if (k != reportKey) {
                reportKey = k
                reportText = MaskState.dualCurveReport()
            }
        }
        return card
    }

    // ==================================================================
    // 3. 运行 / 授权路线（并列可选，不要求全部授权）
    // ==================================================================

    fun run(act: MainActivity): View {
        val col = act.column()

        val overlayOk = Priv.hasOverlay(act)
        val accEnabled = Priv.accessibilityEnabled(act)
        val accRunning = MaskAccessibilityService.isRunning()
        val shizukuAlive = ShizukuBridge.binderAlive()
        val shizukuOk = shizukuAlive && ShizukuBridge.granted()
        val rootOk = Priv.rootAvailable()
        val secureOk = Priv.hasSecureWrite(act)
        val lspOk = Priv.isPackageInstalled(act, "org.lsposed.manager")
        val xposedAlive = MaskState.xposedAlive()
        val enabled = MaskState.config.enabled
        val channel = MaskState.channel

        // root 缓存可能是首次 su 弹窗超时留下的 false：进页时重探一次，探到就重建页面
        if (!rootOk) {
            Priv.reprobeRootAsync { ok -> if (ok) act.recreateCurrentPage() }
        }
        // LSP 已装但还没收到心跳：轮询等待，一旦 SystemUI 模块挂上就重建显示「已生效」
        if (lspOk && !xposedAlive) {
            var jumped = false
            act.registerLiveTicker {
                if (!jumped && MaskState.xposedAlive()) {
                    jumped = true
                    act.recreateCurrentPage()
                }
            }
        }

        // ---- 遮罩总开关（唯一的「停/开」入口；不再另放重复的停止按钮）----
        val masterCard = Card(
            act,
            "遮罩总开关",
            "关闭后停止全部绘制，配置保留；重新打开即恢复。",
        )
        masterCard.addFull(
            act.toggleRow(
                "启用遮罩",
                "关闭 = A/B/LSPosed 都不画，配置保留",
                enabled,
            ) { on ->
                MaskState.edit { it.enabled = on }
                val ch = MaskState.channel
                val canShell = rootOk || (shizukuAlive && shizukuOk)
                if (!on) {
                    if (ch == MaskState.CHANNEL_SERVICE || ch == MaskState.CHANNEL_ACCESSIBILITY) {
                        MaskService.stop(act)
                    }
                    // 守护脚本也暂停（记住曾启用，重新打开总开关时自动装回），
                    // 否则它会每 28 秒把刚停掉的服务又拉起来。
                    if (canShell && ConfigStore.watchdogWanted) {
                        act.runAsync({ Priv.removeWatchdog(markWanted = false) }) { log -> showLog(log) }
                    }
                } else {
                    if (ch == MaskState.CHANNEL_SERVICE || ch == MaskState.CHANNEL_ACCESSIBILITY) {
                        MaskService.start(act)
                        if (ch == MaskState.CHANNEL_ACCESSIBILITY && !MaskAccessibilityService.isRunning()) {
                            com.udcmask.app.service.PrivilegeBridge.reviveAccessibilityAsync(act)
                        }
                    }
                    if (canShell && ConfigStore.watchdogWanted) {
                        act.runAsync({ Priv.installWatchdog(markWanted = false) }) { log -> showLog(log) }
                    }
                }
                act.toast(if (on) "遮罩已打开" else "遮罩已关闭（所有路线停止绘制，配置保留）")
                act.refreshAll()
                act.recreateLater(300)
            },
        )
        col.addFull(masterCard, 12f)

        // ---- 运行与保活权限（普通权限，无需 Root / ADB / LSPosed）----
        // 系统不提供一键授权的项，点右侧直接跳到对应系统页面手动开关。
        // 从系统设置返回时 MainActivity.onResume 会重建运行页（pageIndex==2），状态自动刷新。
        // 遮罩权限（悬浮窗/无障碍/LSPosed）单独放在下面的「遮罩权限」卡，不在这里重复。
        val guideCard = Card(
            act,
            "运行与保活权限 · 普通权限（可选）",
            "不影响遮罩能否画出，只影响稳定性；点右侧去系统页面开启即可。",
        )
        guideCard.addFull(
            statusRow(act, "通知权限（前台服务）", {
                val ok = Priv.notificationGranted(act)
                Status(
                    if (ok) "已允许"
                    else "未允许 · 常驻通知 / 看门狗提示会被系统静音（Android 13+ 需手动允许）",
                    ok,
                    if (ok) null else "去开启",
                )
            }) { Priv.openNotificationSettings(act) },
        )
        guideCard.addFull(
            statusRow(act, "自启动 / 后台自启动", {
                val st = Priv.autoStartStatus(act) {
                    if (!act.isFinishing && !act.isDestroyed) act.refreshAll()
                }
                when (st) {
                    Priv.AUTO_START_ON -> Status(
                        "已开启 · 系统已允许本应用自启动 / 后台运行",
                        true,
                        null,
                    )
                    Priv.AUTO_START_OFF -> Status(
                        "未开启 · 点右侧直达厂商自启动管理，把「自启动」「后台运行」打开",
                        false,
                        "去开启",
                    )
                    else -> Status(
                        "系统不提供查询接口（各厂商 ROM 限制）· 点右侧去厂商自启动管理打开「自启动 / 后台运行」，返回后以系统页为准",
                        false,
                        "去检查",
                        neutral = true,
                    )
                }
            }) {
                Priv.clearAutoStartCache()
                if (!Priv.openAutoStartSettings(act)) {
                    act.toast("没找到本机自启动页，已打开应用信息，请手动找「自启动/后台运行」")
                }
            },
        )
        guideCard.addFull(
            statusRow(act, "省电策略 / 电池优化", {
                val ok = Priv.batteryWhitelisted(act)
                val restricted = Priv.backgroundRestricted(act)
                Status(
                    when {
                        ok && !restricted -> "已忽略电池优化，系统未限制后台运行"
                        ok && restricted ->
                            "已忽略电池优化；若系统仍限制后台，可到应用信息把省电策略设为「无限制」"
                        else ->
                            "仍受省电策略限制 · 点右侧弹「忽略电池优化」；部分系统（MIUI/ColorOS 等）还要进应用信息设「无限制」"
                    },
                    ok && !restricted,
                    // 只要检测到已忽略电池优化，就不再显示右侧「去设置」入口；
                    // 之前 ok && restricted 还会给按钮，用户点进去发现早就开了。
                    if (ok) null else "去设置",
                )
            }) { Priv.openBatterySettings(act) },
        )
        guideCard.addFull(
            statusRow(act, "应用信息（后台弹出界面等）", {
                Status(
                    "部分 ROM 单独限制「后台弹出界面」；省电策略也在应用信息里，点右侧进入手动放开",
                    true,
                    "打开",
                )
            }) { Priv.openAppInfo(act, Priv.PKG) },
        )
        guideCard.addFull(
            statusRow(act, "精确闹钟（可选）", {
                val exact = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
                    try {
                        act.getSystemService(android.app.AlarmManager::class.java)
                            ?.canScheduleExactAlarms() ?: false
                    } catch (t: Throwable) {
                        false
                    }
                } else {
                    true
                }
                Status(
                    if (exact) "已允许 · 看门狗在后台也能把服务拉起来"
                    else "未允许 · Android 12+ 后台启动会被系统拦（打开 App 即可恢复）",
                    exact,
                    if (exact || android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.S) null else "去开启",
                )
            }) {
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
                    try {
                        act.startActivity(
                            android.content.Intent(
                                android.provider.Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM,
                                android.net.Uri.parse("package:${act.packageName}"),
                            ),
                        )
                    } catch (t: Throwable) {
                        act.toast("这个系统没有精确闹钟设置页")
                    }
                }
            },
        )
        val routeCard = Card(
            act,
            "遮罩权限 · 选一种运行方式",
            "A / B / F 三选一即可；普通用户选 A 或 B，有 LSPosed 环境再选 F。",
        )

        // ---- A 悬浮窗 ----
        routeCard.addFull(
            routeRow(
                act,
                tag = "A",
                title = "悬浮窗 + 前台服务",
                desc = "只要「悬浮窗」这一项权限",
                status = when {
                    channel == MaskState.CHANNEL_SERVICE && MaskService.running ->
                        if (enabled) "正在运行" else "已启用（总开关关着，暂不显示）"
                    channel == MaskState.CHANNEL_SERVICE -> "已选择，但服务没起来（看下方说明）"
                    overlayOk -> "已授权，可直接启用"
                    else -> "还没有悬浮窗权限"
                },
                ok = overlayOk,
                active = channel == MaskState.CHANNEL_SERVICE && MaskService.running && enabled,
                action = when {
                    channel == MaskState.CHANNEL_SERVICE && MaskService.running -> "已启用"
                    // 选了通道但服务没起来（被杀 / 启动被拦）：必须给回「重新启用」，否则点了只会报已在跑
                    channel == MaskState.CHANNEL_SERVICE -> "重新启用"
                    else -> "启用"
                },
            ) {
                when {
                    channel == MaskState.CHANNEL_SERVICE && MaskService.running ->
                        act.toast("已经在跑了")
                    overlayOk -> startRoute(act, MaskState.CHANNEL_SERVICE)
                    else -> askGrantOverlay(act) { startRoute(act, MaskState.CHANNEL_SERVICE) }
                }
            },
            8f,
        )

        // ---- B 无障碍 ----
        routeCard.addFull(
            routeRow(
                act,
                tag = "B",
                title = "无障碍服务",
                desc = "不需要悬浮窗权限，能盖住全屏应用",
                status = when {
                    channel == MaskState.CHANNEL_ACCESSIBILITY && accRunning ->
                        if (enabled) "正在运行" else "已启用（总开关关着，暂不显示）"
                    channel == MaskState.CHANNEL_ACCESSIBILITY -> "已启用，但服务被断开了（等自动恢复）"
                    accEnabled -> if (accRunning) "无障碍服务已连接，点右侧「启用」选择此通道"
                        else "无障碍已启用，等待系统连接…（点右侧「启用」选择此通道）"
                    else -> "无障碍服务未开启"
                },
                ok = accEnabled,
                active = channel == MaskState.CHANNEL_ACCESSIBILITY && accRunning && enabled,
                action = if (channel == MaskState.CHANNEL_ACCESSIBILITY && accRunning) "已启用" else "启用",
            ) {
                if (accEnabled) {
                    startRoute(act, MaskState.CHANNEL_ACCESSIBILITY)
                } else {
                    askEnableAccessibility(act) { startRoute(act, MaskState.CHANNEL_ACCESSIBILITY) }
                }
            },
            8f,
        )

        // ---- F LSPosed ----
        routeCard.addFull(
            routeRow(
                act,
                tag = "F",
                title = "LSPosed 模块",
                desc = "进阶 · 需 Root/LSPosed：画进 SystemUI，清理后台也不影响",
                status = when {
                    !lspOk -> "未检测到 LSPosed 管理器"
                    !xposedAlive -> "LSPosed 已装，但模块未生效（未收到 SystemUI 心跳）"
                    MaskState.xposedStale() -> "模块在线，但 SystemUI 里还是旧版模块（v${MaskState.xposedModuleVersion().ifBlank { "?" }}，当前 App v${com.udcmask.app.BuildConfig.VERSION_NAME}）—— 需重启手机 / 重启 SystemUI 才会加载新算法"
                    channel == MaskState.CHANNEL_LSP ->
                        if (enabled) "模块已生效 · 正随 SystemUI 绘制"
                        else "模块已生效（总开关关着，暂不显示）"
                    else -> "模块已生效，但当前是 A/B 通道 —— 点右侧切换，避免两层叠加"
                },
                ok = xposedAlive && !MaskState.xposedStale(),
                active = channel == MaskState.CHANNEL_LSP && xposedAlive && !MaskState.xposedStale() && enabled,
                muted = !xposedAlive || MaskState.xposedStale(),
                action = when {
                    xposedAlive && !MaskState.xposedStale() && channel != MaskState.CHANNEL_LSP -> "切到 LSPosed"
                    xposedAlive && !MaskState.xposedStale() && channel == MaskState.CHANNEL_LSP -> "已启用"
                    MaskState.xposedStale() -> "重启说明"
                    else -> "看步骤"
                },
            ) {
                when {
                    MaskState.xposedStale() -> showLspDialog(act, lspOk)
                    xposedAlive && channel != MaskState.CHANNEL_LSP -> {
                        act.releasePreviewOwnership()
                        if (!MaskState.config.enabled) MaskState.edit { it.enabled = true }
                        MaskState.setChannel(MaskState.CHANNEL_LSP)
                        MaskService.stop(act)
                        act.toast("已切到 LSPosed 通道（A/B 已停，避免两层叠加）")
                        act.recreateLater(300)
                    }
                    channel == MaskState.CHANNEL_LSP && xposedAlive -> {
                        act.toast("LSPosed 模块已生效，正由 SystemUI 绘制")
                    }
                    else -> showLspDialog(act, lspOk)
                }
            },
            8f,
        )

        // ---- 遮罩权限卡到此结束：状态行 + 收卡 ----
        val advCard = Card(
            act,
            "进阶权限 · 可选（不产生遮罩）",
            "普通用户可忽略；Shizuku / Root / ADB 只负责免手点授权与加强保活。",
        )
        // ---- C Shizuku ----
        advCard.addFull(
            routeRow(
                act,
                tag = "C",
                title = "Shizuku（免手动授权）",
                desc = "借 Shizuku 的 shell 身份，自动给 A / B 开权限",
                status = when {
                    !shizukuAlive -> "Shizuku 没在运行"
                    !shizukuOk -> "已连接 · 还没授权给本 App"
                    else -> "已授权 · ${ShizukuBridge.version()}"
                },
                ok = shizukuOk,
                active = false,
                muted = true,
                action = when {
                    !shizukuAlive -> "打开 Shizuku"
                    !shizukuOk -> "申请授权"
                    else -> "一键配置"
                },
            ) {
                when {
                    !shizukuAlive -> openShizuku(act)
                    !shizukuOk -> ShizukuBridge.request { ok ->
                        act.runOnUiThread {
                            if (!act.isFinishing && !act.isDestroyed) {
                                act.toast(if (ok) "已授权" else "授权被拒绝")
                                act.recreateCurrentPage()
                            }
                        }
                    }

                    else -> act.runAsync({ Priv.applySetup() }) { log ->
                        // 授权完必须**自动切到真能画的通道**，否则只有 App 内的预览条在画
                        val ch = MaskState.autoPickChannel(act)
                        if (!MaskState.config.enabled) MaskState.edit { it.enabled = true }
                        if (MaskState.channel == MaskState.CHANNEL_SERVICE ||
                            MaskState.channel == MaskState.CHANNEL_ACCESSIBILITY
                        ) {
                            MaskService.start(act)
                        }
                        if (MaskState.channel == MaskState.CHANNEL_OFF) {
                            act.toast("Shizuku 配置完成，但没拿到绘制权限：已跳到系统页面，请手动打开悬浮窗/无障碍")
                            if (!Priv.hasOverlay(act)) Priv.openOverlaySettings(act)
                            else Priv.openAccessibilitySettings(act)
                        } else {
                            act.toast("Shizuku 配置完成 · $ch")
                        }
                        showLog(log + "\n" + ch)
                        act.recreateLater(400)
                    }
                }
            },
            8f,
        )

        // ---- D Root ----
        advCard.addFull(
            routeRow(
                act,
                tag = "D",
                title = "Root",
                desc = "一次配置：权限 + 白名单 + 看门狗脚本",
                status = if (rootOk) "su 可用" else "没有检测到 root",
                ok = rootOk,
                active = false,
                muted = true,
                action = if (rootOk) "一键配置" else "说明",
            ) {
                if (rootOk) {
                    act.runAsync({ Priv.applySetup() }) { log ->
                        val ch = MaskState.autoPickChannel(act)
                        if (!MaskState.config.enabled) MaskState.edit { it.enabled = true }
                        if (MaskState.channel == MaskState.CHANNEL_SERVICE ||
                            MaskState.channel == MaskState.CHANNEL_ACCESSIBILITY
                        ) {
                            MaskService.start(act)
                        }
                        if (MaskState.channel == MaskState.CHANNEL_OFF) {
                            act.toast("Root 配置完成，但没拿到绘制权限：已跳到系统页面，请手动打开悬浮窗/无障碍")
                            if (!Priv.hasOverlay(act)) Priv.openOverlaySettings(act)
                            else Priv.openAccessibilitySettings(act)
                        } else {
                            act.toast("Root 配置完成 · $ch")
                        }
                        showLog(log + "\n" + ch)
                        act.recreateLater(400)
                    }
                } else {
                    AlertDialog.Builder(act, android.R.style.Theme_Material_Light_Dialog_Alert)
                        .setTitle("没有 Root 也能用")
                        .setMessage(
                            "A（悬浮窗）和 B（无障碍）都不需要 Root。\n\n" +
                                "如果有 Root，可以额外做三件 A/B 做不到的事：\n" +
                                "· 后台静默给权限，不用手点系统页面\n" +
                                "· 加省电白名单，减少被杀\n" +
                                "· 在 /data/local/tmp 装看门狗脚本，被杀后 30 秒自动拉起",
                        )
                        .setPositiveButton("知道了", null)
                        .show()
                }
            },
            8f,
        )

        // ---- E ADB ----
        advCard.addFull(
            routeRow(
                act,
                tag = "E",
                title = "ADB 一次性命令",
                desc = "电脑上粘一次，效果接近 Root（重启不丢）",
                status = if (secureOk) "已具备 WRITE_SECURE_SETTINGS" else "还没执行过",
                ok = secureOk,
                active = false,
                muted = true,
                action = "查看 / 复制",
            ) {
                showAdbDialog(act)
            },
            8f,
        )

        val stateLine = act.note("")
        act.registerRefresh {
            stateLine.text = when {
                !MaskState.config.enabled -> "当前：遮罩总开关已关（所有路线都不绘制）"
                MaskState.channel == MaskState.CHANNEL_OFF -> "当前：没有遮罩在运行"
                MaskState.channel == MaskState.CHANNEL_SERVICE && MaskService.running ->
                    "当前：A 路线在跑（悬浮窗层）"
                MaskState.channel == MaskState.CHANNEL_LSP && MaskState.xposedAlive() && MaskState.xposedStale() ->
                    "当前：F 路线在跑，但 SystemUI 里还是旧版模块（需重启手机 / SystemUI 加载新算法）"
                MaskState.channel == MaskState.CHANNEL_LSP && MaskState.xposedAlive() ->
                    "当前：F 路线在跑（LSPosed 模块 · SystemUI 已挂载）"
                MaskState.channel == MaskState.CHANNEL_LSP ->
                    "当前：已选 LSPosed 通道，但还没收到模块心跳（模块未启用 / 未勾选系统界面 / 未重启 SystemUI）"

                MaskState.channel == MaskState.CHANNEL_ACCESSIBILITY && MaskAccessibilityService.isRunning() ->
                    "当前：B 路线在跑（无障碍悬浮层）"

                // 下面两种是「选了通道但实际没画」，必须说清楚，别让用户以为在跑
                MaskState.channel == MaskState.CHANNEL_ACCESSIBILITY ->
                    "当前：B 路线已选，但无障碍服务没连上（被系统清理或还没启用）。" +
                        "有 Root / Shizuku 时每 12 秒自动重绑，否则请重新启用无障碍。"

                MaskService.lastStartError.isNotEmpty() ->
                    "当前：A 路线启动被系统拦了 —— ${MaskService.lastStartError}"

                else -> "当前：已选择，正在启动…（若一直卡在这里，多半是权限没给上）"
            }
        }
        routeCard.addFull(stateLine, 10f)
        col.addFull(routeCard, 12f)
        col.addFull(guideCard, 12f)
        col.addFull(advCard, 12f)

        // ---- 通知 ----
        val notifCard = Card(
            act,
            "通知栏",
            "前台服务默认挂一条常驻通知。",
        )
        notifCard.addFull(
            act.toggleRow(
                "隐藏常驻通知（完全静默）",
                "开着就不再显示通知。前台服务会降级成普通服务，更容易被系统回收；" +
                    "建议配合 Root / LSPosed 保活。",
                ConfigStore.hideNotification,
            ) { on ->
                ConfigStore.hideNotification = on
                // 只有 A/B 通道前台服务在跑；LSPosed 通道不拉起前台服务（否则会多出通知和闹钟）
                if (MaskState.channel == MaskState.CHANNEL_SERVICE ||
                    MaskState.channel == MaskState.CHANNEL_ACCESSIBILITY
                ) {
                    MaskService.start(act)
                }
                act.toast(if (on) "已静默：通知已撤掉（服务仍在跑）" else "已恢复常驻通知")
                act.refreshAll()
            },
            6f,
        )
        col.addFull(notifCard, 12f)

        // ---- 进阶保活：看门狗需要 Root / Shizuku ----
        val boostCard = Card(
            act,
            "进阶保活 · 看门狗（需要 Root 或 Shizuku）",
            "被清理后每 28 秒自检并拉起服务、恢复无障碍；普通用户可跳过。",
        )
        boostCard.addFull(
            statusRow(act, "保活守护（看门狗脚本）", {
                val ok = Priv.watchdogRunning()
                val can = rootOk || shizukuOk
                Status(
                    when {
                        ok -> "运行中 · 每 28 秒自检：App 进程被杀就拉起服务，并检查无障碍开关是否还在"
                        can -> "未安装（有 ${if (rootOk) "Root" else "Shizuku"}，可装）：被杀/无障碍被系统断开后自动拉回"
                        else -> "需要 Root 或 Shizuku 才能装；没有时靠系统闹钟约 15 分钟自检一次"
                    },
                    ok,
                    if (ok) "停止" else if (can) "安装" else null,
                )
            }) { st ->
                act.runAsync({
                    if (st.ok) Priv.removeWatchdog() else Priv.installWatchdog()
                }) { log ->
                    val head = log.lineSequence().firstOrNull { it.isNotBlank() } ?: log
                    act.toast(head.take(90))
                    showLog(log)
                    Priv.watchdogRunning { act.recreateCurrentPage() }
                }
            },
        )
        boostCard.addFull(
            act.button("彻底卸载看门狗（清理脚本、进程和开机自启）", primary = false, heightDp = 46f) {
                act.runAsync({ Priv.removeWatchdog() }) { log ->
                    val head = log.lineSequence().firstOrNull { it.isNotBlank() } ?: log
                    act.toast(head.take(90))
                    showLog(log)
                    Priv.watchdogRunning { act.recreateCurrentPage() }
                }
            },
            8f,
        )
        col.addFull(boostCard, 12f)

        // ---- 日志 ----
        val logCard = Card(act, "诊断输出")
        val logView = act.tv("（这里显示最近一次操作的结果）", 10.5f, C.sub).apply {
            typeface = android.graphics.Typeface.MONOSPACE
            setLineSpacing(act.dpf(2f), 1f)
            setTextIsSelectable(true)
        }
        logCard.addFull(logView)
        col.addFull(logCard, 12f)

        LogStore.view = logView
        if (LogStore.text.isNotBlank()) logView.text = LogStore.text
        return act.scrollWrap(col)
    }

    // ------------------------------------------------------------------
    // 路线相关的交互
    // ------------------------------------------------------------------

    /** 一条路线：编号 + 名称 + 说明 + 状态 + 右侧动作 */
    private fun routeRow(
        act: MainActivity,
        tag: String,
        title: String,
        desc: String,
        status: String,
        ok: Boolean,
        active: Boolean,
        action: String?,
        muted: Boolean = false,
        onAction: () -> Unit,
    ): LinearLayout {
        val box = LinearLayout(act).apply {
            orientation = LinearLayout.VERTICAL
            background = if (active) {
                roundRect(C.accentDeep, act.dpf(12f), C.accent, act.dpf(1f))
            } else {
                roundRect(C.card2, act.dpf(12f))
            }
            setPadding(act.dp(12f), act.dp(11f), act.dp(11f), act.dp(12f))
        }

        val head = LinearLayout(act).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val badge = act.tv(tag, 12f, if (active) C.accent else C.sub, bold = true).apply {
            gravity = Gravity.CENTER
            background = roundRect(if (active) 0x1F2F6FED else C.card, act.dpf(8f))
        }
        head.addView(badge, LinearLayout.LayoutParams(act.dp(28f), act.dp(28f)))

        val name = act.tv(title, 13.5f, if (active) C.accent else C.text, bold = true)
        val nameLp = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        nameLp.marginStart = act.dp(10f)
        nameLp.marginEnd = act.dp(6f)
        head.addView(name, nameLp)

        if (!action.isNullOrBlank()) {
            head.addView(act.chip(action, accent = !active) { onAction() })
        }
        box.addView(head)

        val line = LinearLayout(act).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val dot = View(act)
        line.addView(dot, LinearLayout.LayoutParams(act.dp(7f), act.dp(7f)))
        val text = act.tv("$desc · $status", 11f, if (ok) C.sub else if (muted) C.dim else C.warn)
        text.setLineSpacing(act.dpf(2f), 1f)
        val textLp = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        textLp.marginStart = act.dp(8f)
        line.addView(text, textLp)

        val lineLp = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        )
        lineLp.topMargin = act.dp(8f)
        lineLp.marginStart = act.dp(1f)
        box.addView(line, lineLp)

        dot.background = roundRect(if (ok) C.ok else if (muted) C.dim else C.warn, act.dpf(3.5f))
        return box
    }

    private fun startRoute(act: MainActivity, channel: Int) {
        act.releasePreviewOwnership()
        // 用户主动启用某条路线：总开关若关着，顺手打开，否则「启用了却什么都不画」
        if (!MaskState.config.enabled) MaskState.edit { it.enabled = true }
        MaskState.setChannel(channel)
        MaskService.start(act)
        act.toast(if (channel == MaskState.CHANNEL_SERVICE) "已启用 A 路线（悬浮窗）" else "已启用 B 路线（无障碍）")
        // 路线行的状态/按钮是高亮在构建时算的，refreshAll 改不到，必须重建一次
        act.recreateLater(700)
    }

    /** 没有悬浮窗权限时：给出几条并列的授权方式，用户挑一条 */
    private fun askGrantOverlay(act: MainActivity, onReady: () -> Unit) {
        val labels = ArrayList<String>()
        val actions = ArrayList<() -> Unit>()

        labels.add("① 手动授权：打开系统的「显示在其他应用上层」")
        actions.add { Priv.openOverlaySettings(act) }

        if (ShizukuBridge.granted()) {
            labels.add("② 用 Shizuku 一键授权（不用点系统页面）")
            actions.add { grantOverlayByShell(act, onReady) }
        }
        if (Priv.rootAvailable()) {
            labels.add("③ 用 Root 一键授权")
            actions.add { grantOverlayByShell(act, onReady) }
        }

        labels.add("④ 复制 ADB 命令，电脑上执行一次")
        actions.add { showAdbDialog(act) }

        labels.add("⑤ 不想给悬浮窗 → 改走「无障碍」路线")
        actions.add { askEnableAccessibility(act) { startRoute(act, MaskState.CHANNEL_ACCESSIBILITY) } }

        AlertDialog.Builder(act, android.R.style.Theme_Material_Light_Dialog_Alert)
            .setTitle("选一种授权方式")
            .setItems(labels.toTypedArray()) { _, i -> actions.getOrNull(i)?.invoke() }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun grantOverlayByShell(act: MainActivity, onReady: () -> Unit) {
        act.runAsync({ Priv.run("appops set ${Priv.PKG} SYSTEM_ALERT_WINDOW allow").out }) { out ->
            showLog(out.ifBlank { "已执行 appops" })
            if (Priv.hasOverlay(act)) {
                act.toast("悬浮窗权限已就绪")
                onReady()
            } else {
                // 命令被系统拦了：别只报一句，直接跳到系统授权页让用户手动打开
                act.toast("命令没生效，已跳到系统页面手动打开「显示在其他应用上层」")
                Priv.openOverlaySettings(act)
            }
        }
    }

    /** 无障碍没开时：手动 or 借 shell 写进去，二选一 */
    private fun askEnableAccessibility(act: MainActivity, onReady: () -> Unit) {
        val labels = ArrayList<String>()
        val actions = ArrayList<() -> Unit>()

        labels.add("① 手动开启：跳到系统「无障碍」页面")
        actions.add {
            Priv.openAccessibilitySettings(act)
            act.toast("打开并启用后回来，点本页 B 行的「启用」即可")
        }

        if (secureOkNow(act) || Priv.rootAvailable() || ShizukuBridge.granted()) {
            labels.add("② 自动写入（用已有权限，不用手点）")
            actions.add {
                act.runAsync({ if (Priv.reviveAccessibility(act)) "✓ 已写入无障碍服务列表" else "写入失败，需要手动开启" }) { msg ->
                    showLog(msg)
                    if (Priv.accessibilityEnabled(act)) {
                        onReady()
                    } else {
                        Priv.openAccessibilitySettings(act)
                    }
                }
            }
        }

        AlertDialog.Builder(act, android.R.style.Theme_Material_Light_Dialog_Alert)
            .setTitle("怎么开启无障碍")
            .setItems(labels.toTypedArray()) { _, i -> actions.getOrNull(i)?.invoke() }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun secureOkNow(act: MainActivity): Boolean = Priv.hasSecureWrite(act)

    private fun showAdbDialog(act: MainActivity) {
        val text = Priv.adbCommandText()
        val body = act.tv(text, 9.5f, C.text).apply {
            typeface = android.graphics.Typeface.MONOSPACE
            setLineSpacing(act.dpf(2f), 1f)
            setTextIsSelectable(true)
            setPadding(act.dp(14f), act.dp(6f), act.dp(14f), act.dp(6f))
        }
        val scroll = ScrollView(act).apply { addView(body) }
        AlertDialog.Builder(act, android.R.style.Theme_Material_Light_Dialog_Alert)
            .setTitle("ADB 命令（电脑上执行一次，重启不丢）")
            .setView(scroll)
            .setPositiveButton("复制全部") { _, _ ->
                copy(act, text)
                act.toast("已复制")
            }
            .setNegativeButton("关闭", null)
            .show()
    }

    /** LSPosed 路线说明：强调「怎么确认真的生效」与避免和 A/B 叠加 */
    private fun showLspDialog(act: MainActivity, lspInstalled: Boolean) {
        val msg = buildString {
            appendLine("1. 先装 LSPosed（需要已解锁 + Magisk/KernelSU）")
            appendLine("2. 本 App 本身就是模块：在 LSPosed 里启用「屏下遮罩」")
            appendLine("3. 作用域勾选「系统界面(System UI)」")
            appendLine("4. 重启系统界面（或重启手机）")
            appendLine()
            appendLine("重要：更新安装本 App 后，SystemUI 进程里仍在跑旧版模块，必须重启手机或重启 SystemUI")
            appendLine("（Root：killall com.android.systemui / 或用 Shizuku「重启 SystemUI」）才会加载新算法。")
            appendLine()
            appendLine("怎么确认生效：本页 F 行显示「模块已生效 · 正随 SystemUI 绘制」且版本与本 App 一致才算真的挂上 ——")
            append("这是模块从 SystemUI 发回的心跳，不是只看 LSPosed 管理器装没装。")
            if (!lspInstalled) {
                appendLine()
                append("（当前没检测到 LSPosed 管理器，先完成第 1 步）")
            } else {
                appendLine()
                append("若一直显示「模块未生效」：到 LSPosed → 日志里看有没有 [UDCMask] 的输出，")
                append("确认模块已启用、作用域勾了系统界面、并真正重启过 SystemUI。")
            }
        }
        val b = AlertDialog.Builder(act, android.R.style.Theme_Material_Light_Dialog_Alert)
            .setTitle("LSPosed 路线怎么走")
            .setMessage(msg)
            .setNegativeButton("关闭", null)
        if (lspInstalled) {
            b.setPositiveButton("打开 LSPosed") { _, _ -> Priv.openLsposed(act) }
        } else {
            b.setPositiveButton("知道了", null)
        }
        b.show()
    }

    private fun openShizuku(act: MainActivity) {
        val pkg = "moe.shizuku.privileged.api"
        if (!Priv.isPackageInstalled(act, pkg)) {
            act.toast("先安装 Shizuku 并启动服务")
            return
        }
        try {
            val i = act.packageManager.getLaunchIntentForPackage(pkg)
            if (i != null) {
                i.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                act.startActivity(i)
            }
        } catch (t: Throwable) {
        }
    }

    private fun showLog(text: String) {
        LogStore.text = text
        LogStore.view?.text = text
    }

    // ==================================================================
    // 4. 预设
    // ==================================================================

    fun profiles(act: MainActivity): View {
        val col = act.column()
        val size = DeviceEnv.screenSize(act)

        // ---- 关于（置顶）----
        val aboutCard = Card(act, "关于")
        aboutCard.addFull(
            act.note(
                "作者：lihe233\n" +
                    "项目地址：${Links.PROJECT_URL}\n" +
                    "B 站：${Links.BILI_SHORT_URL}\n\n" +
                    "屏下遮罩 " + appVersion(act) + " · 通用屏下摄像头显示均匀性校正\n" +
                    "原理：在摄像头区域叠一层可精确到 0.5px 的半透明遮罩，抵消该区域与周边屏幕的色差。\n" +
                    "配置只保存在本机应用私有目录，不上传任何数据。",
            ),
        )
        aboutCard.addFull(
            chipRow(
                act,
                listOf(
                    "打开项目主页" to { openUrl(act, Links.PROJECT_URL) },
                    "打开 B 站主页" to { openUrl(act, Links.BILI_SHORT_URL) },
                ),
                6f,
            ),
            6f,
        )
        col.addFull(aboutCard, 2f)

        // ---- 使用帮助 ----
        // 首次引导只在首次启动自动出现；这里留一个随时可重开的入口（权限说明 + 使用步骤）
        val helpCard = Card(
            act,
            "使用帮助",
            "重看首次引导 / 权限说明。",
        )
        helpCard.addFull(
            act.button("重新打开首次引导 / 权限说明", primary = false) { act.showOnboarding() },
            6f,
        )
        col.addFull(helpCard, 12f)

        // ---- 当前配置 ----
        // 机位模板已挪到「校准」页顶部（属于几何预设）。
        val infoCard = Card(act, "当前配置")
        val info = act.tv("", 11.5f, C.sub).apply {
            typeface = android.graphics.Typeface.MONOSPACE
            setLineSpacing(act.dpf(3f), 1f)
        }
        infoCard.addFull(info)
        act.registerRefresh {
            val c = MaskState.config
            info.text = buildString {
                appendLine("方向      ${if (MaskState.landscape) "横屏" else "竖屏"}  ${size.x}×${size.y}")
                appendLine("中心      ${fmt(c.centerX)} , ${fmt(c.centerY)}")
                appendLine("基础尺寸  ${fmt(c.width)} × ${fmt(c.height)}")
                appendLine("四边      L${fmt(c.edgeLeft)}  T${fmt(c.edgeTop)}  R${fmt(c.edgeRight)}  B${fmt(c.edgeBottom)}")
                appendLine("缩放      ${fmt(c.scale * 100f)}%     旋转 ${fmt(c.rotation)}°")
                appendLine("颜色      R${c.red} G${c.green} B${c.blue}  α${String.format("%.2f", c.alpha * 100f)}%")
                append("羽化      ${fmt(c.feather)}px")
            }
        }
        infoCard.addFull(
            act.button("导出配置备份到文件…") { act.exportBackup() },
            10f,
        )
        infoCard.addFull(
            act.button("从备份文件导入配置…", primary = false) { act.importBackup() },
            8f,
        )
        infoCard.addFull(
            act.button("复制当前配置 JSON", primary = false) {
                copy(act, MaskState.config.toJson())
                act.toast("已复制")
            },
            8f,
        )
        infoCard.addFull(
            act.button("恢复本方向默认模板", primary = false) {
                // 只把几何拉回默认，颜色 / 不透明度 / 羽化这些调了半天的不动：
                // 上面「机位模板」列表本来就是这么做的（base = 当前配置），
                // 这里以前直接 defaultFor() 会顺手把标定好的颜色和 α 清成默认值。
                MaskState.set(
                    Presets.list.first().build(
                        size.x,
                        size.y,
                        act.resources.displayMetrics.density,
                        MaskState.config,
                    ),
                )
                act.toast("已恢复默认机位（颜色与不透明度保留）")
            },
            8f,
        )
        infoCard.addFull(
            act.dangerButton("清除本机全部配置（含校色数据）") { act.confirmWipeAllLocal() },
            12f,
        )
        infoCard.addFull(
            act.note("配置仅存本机；导出/导入通过系统文件管理器选择位置。"),
            10f,
        )
        col.addFull(infoCard, 12f)

        return act.scrollWrap(col)
    }

    // ==================================================================
    // 工具
    // ==================================================================

    /** 打开外部链接：没有浏览器就 toast，不让它抛异常 */
    private fun openUrl(act: MainActivity, url: String) {
        try {
            act.startActivity(
                android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(url)),
            )
        } catch (t: Throwable) {
            act.toast("打不开浏览器：$url")
        }
    }

    private fun paramRow(
        act: MainActivity,
        card: LinearLayout,
        label: String,
        unit: String,
        decimals: Int,
        min: Float,
        max: Float,
        getter: () -> Float,
        setter: (Float) -> Unit,
    ): ParamRow {
        val row = ParamRow(act, label, unit, decimals, min, max, getter, setter)
        // 整数通道（R/G/B）的步长不能小于 1，否则 +0.5 会被取整吃掉
        row.step = if (decimals == 0) ConfigStore.nudgeStep.coerceAtLeast(1f) else ConfigStore.nudgeStep
        card.addView(row, LinearLayout.LayoutParams(-1, -2))
        act.registerRefresh { row.refresh() }
        return row
    }

    private fun chipRow(
        act: MainActivity,
        items: List<Pair<String, () -> Unit>>,
        topMargin: Float = 0f,
        accentIndex: Int = -1,
    ): LinearLayout {
        val row = LinearLayout(act).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        for ((i, item) in items.withIndex()) {
            val chip = act.chip(item.first, accent = i == accentIndex) { item.second() }
            val lp = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            if (i < items.size - 1) lp.marginEnd = act.dp(8f)
            row.addView(chip, lp)
        }
        val holder = LinearLayout(act).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, act.dp(topMargin), 0, 0)
            addView(row, LinearLayout.LayoutParams(-1, -2))
        }
        return holder
    }

    /** 状态行：状态文本由 provider 实时求值，刷新时自动更新颜色与按钮文字 */
    data class Status(
        val text: String,
        val ok: Boolean,
        val actionLabel: String?,
        /** 系统不提供查询时的中性态：既不标绿「已开启」，也不误报黄色「未开启」 */
        val neutral: Boolean = false,
    )

    private fun statusRow(
        act: MainActivity,
        title: String,
        provider: () -> Status,
        onAction: ((Status) -> Unit)? = null,
    ): LinearLayout {
        val row = LinearLayout(act).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, act.dp(10f), 0, act.dp(10f))
        }
        val dot = View(act)
        row.addView(dot, LinearLayout.LayoutParams(act.dp(10f), act.dp(10f)))

        val texts = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL }
        val titleView = act.tv(title, 13.5f, C.text, bold = true)
        val statusView = act.tv("", 11.5f, C.sub)
        statusView.setLineSpacing(act.dpf(2f), 1f)
        val statusLp = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = act.dp(2f) }
        texts.addView(titleView)
        texts.addView(statusView, statusLp)
        val lp = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        lp.marginStart = act.dp(10f)
        lp.marginEnd = act.dp(8f)
        row.addView(texts, lp)

        var actionView: TextView? = null
        if (onAction != null) {
            val b = act.chip("···") { onAction(provider()) }
            b.visibility = View.GONE
            row.addView(b)
            actionView = b
        }

        val render = {
            val st = provider()
            dot.background = roundRect(
                if (st.ok) C.ok else if (st.neutral) C.dim else C.warn,
                act.dpf(5f),
            )
            statusView.text = st.text
            statusView.setTextColor(if (st.ok) C.ok else if (st.neutral) C.sub else C.warn)
            val av = actionView
            if (av != null) {
                val label = st.actionLabel
                if (label.isNullOrBlank()) {
                    av.visibility = View.GONE
                } else {
                    av.visibility = View.VISIBLE
                    av.text = label
                }
            }
        }
        act.registerRefresh(render)
        render()
        return row
    }

    private fun copy(ctx: Context, text: String) {
        try {
            val cm = ctx.getSystemService(ClipboardManager::class.java)
            cm.setPrimaryClip(ClipData.newPlainText("UDCMask", text))
        } catch (t: Throwable) {
        }
    }

    private fun trim(v: Float): String {
        val i = v.toInt()
        return when {
            abs(v - i) < 0.0001f -> i.toString()
            abs(v * 10f - (v * 10f).roundToInt()) < 0.0001f -> fmt(v, 1)
            else -> fmt(v, 2)
        }
    }

    /** 让「诊断」卡片里的文本可以在异步回调后更新；页面销毁后不让旧 View 被强引用泄漏 */
    object LogStore {
        private var ref: java.lang.ref.WeakReference<TextView>? = null
        var view: TextView?
            get() = ref?.get()
            set(value) {
                ref = if (value == null) null else java.lang.ref.WeakReference(value)
            }
        var text: String = ""
    }
}
