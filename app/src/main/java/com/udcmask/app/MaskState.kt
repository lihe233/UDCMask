package com.udcmask.app

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import com.udcmask.core.CalibSample
import com.udcmask.core.ChannelCalib
import com.udcmask.core.ColorCompare
import com.udcmask.core.DarkScene
import com.udcmask.core.DualCurve
import com.udcmask.core.CurvePoint
import com.udcmask.core.MaskConfig
import com.udcmask.core.TestBackdrop
import com.udcmask.app.service.MaskAccessibilityService
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.roundToInt

/**
 * 全局唯一的遮罩状态。
 *
 * App 界面 / 前台服务悬浮层 / 无障碍悬浮层 / LSPosed 模块 都读同一份配置，
 * 任意一处修改都会立刻广播给所有监听者（悬浮层因此能实时跟着手指变化）。
 */
object MaskState {

    const val CHANNEL_OFF = 0
    const val CHANNEL_SERVICE = 1
    const val CHANNEL_ACCESSIBILITY = 2
    const val CHANNEL_LSP = 3

    val CONFIG_URI: Uri = Uri.parse("content://com.udcmask.app.mask/config")

    /**
     * 当前配置。
     *
     * `@Volatile`：主线程（界面/服务）写，而 [MaskProvider] 的 query 跑在 Binder 线程池里，
     * LSPosed 模块每次 notifyChange 都会跨进程来读。没有 volatile 时那次读可能长期
     * 停在旧引用上，表现就是"改了颜色，SystemUI 那层不跟手"。
     */
    @Volatile
    var config: MaskConfig = MaskConfig()
        private set

    @Volatile
    var landscape: Boolean = false
        private set

    /**
     * [init] 是否已完成。
     *
     * ContentProvider 可能早于 Application.onCreate 被 SystemUI 查询（进程刚被拉起时），
     * 此时 config 还是默认值（enabled=true 的黑色遮罩），必须先按「关闭」返回；
     * init 结束后会 notifyLsp 让模块重读，避免闪一下默认黑块。
     */
    @Volatile
    var initialized: Boolean = false
        private set

    @Volatile
    var calibration: Boolean = false
        private set

    /**
     * 本 App 是否在前台。
     *
     * 我们在前台时不用再往自己脑袋上糊色块（页面顶部的大条幅已经把摄像头区域
     * 1:1 显示出来了），悬浮层让位；切到别的应用立刻就恢复。
     */
    @Volatile
    var appForeground: Boolean = false
        private set

    /**
     * 锁屏 / 熄屏：此时屏幕不显示内容，遮罩留着只会在锁屏界面上糊一块色斑。
     * 由 [com.udcmask.app.service.ScreenStateWatcher] 更新。
     */
    @Volatile
    var screenOff: Boolean = false
        private set

    /**
     * 摄像头正被占用（人脸识别 / 自拍 / 视频通话）。此时系统会把挖孔那块屏关黑让光透过，
     * 遮罩若继续盖着就会挡住取景 —— 一律临时隐藏，释放后自动恢复。
     * 由 [com.udcmask.app.service.ScreenStateWatcher] 更新。
     */
    @Volatile
    var cameraInUse: Boolean = false
        private set

    /** 是否处于临时让位状态：本 App 在前台、锁屏、或摄像头占用，任一命中就整层不画。 */
    fun temporarilySuppressed(): Boolean =
        (appForeground && !calibration) || screenOff || cameraInUse

    fun setScreenOff(value: Boolean) {
        if (screenOff == value) return
        screenOff = value
        dispatch()
        notifyLsp()
    }

    fun setCameraInUse(value: Boolean) {
        if (cameraInUse == value) return
        cameraInUse = value
        dispatch()
        notifyLsp()
    }

    /** 让 LSPosed 通道重读 allow/drawCfg：锁屏、摄像头这些运行时状态只有它主动 query 才看得到 */
    private fun notifyLsp() {
        try {
            App.instance.contentResolver.notifyChange(CONFIG_URI, null)
        } catch (_: Throwable) {
        }
    }

    private val listeners = CopyOnWriteArrayList<(MaskConfig) -> Unit>()
    private val handler = Handler(Looper.getMainLooper())
    private val saveTask = Runnable { persistNow() }

    /** 对比条是进校准时自动打开的，退出时要记得收掉 */
    /** 自动铺底色之前的值（-1 = 当前没铺/不是我们铺的），退出调试场景时原样还原 */
    private var backdropAutoPrev = -1
    /**
     * 上次在色卡上挑的颜色（工具态，不落盘），下次进校准页恢复成它。
     *
     * 默认用「灰 #666666」而不是白色：本 App 的界面是白底，白色对照底色铺在
     * 白底上等于没铺——看起来就是"顶部什么都没有"。灰色在任何底色上都能看出
     * 那条渐变的边界，和原版 `#test-background` 的观感也一致。
     */
    private var lastBackdrop = 0xFF666666.toInt()

    /**
     * 最近一次无障碍截屏取到的「框外真实底色 / 框内实测合成色」。
     *
     * 只服务运行期的 OLED 暗场抑制：常驻遮罩下没有测试底色，靠这份实测屏色
     * 才知道当前画面是不是纯黑、要不要把遮罩淡出。
     * **不参与标定**：标定一律用色卡上的测试底色（已删除"不铺"选项），
     * 绝不拿实测色或上次挑过的颜色冒充，避免拟合按错的底色算。
     */
    private var liveBackdrop: Int? = null

    /** 最近一次换底色的说明，给 UI 弹提示用（MaskState 自己不碰 UI） */
    var lastBackdropNote: String = ""
        private set

    /**
     * 手动校色标定点：用户在某底色/亮度下把 (颜色, 不透明度) 调到满意后点「记录」。
     * 判据是用户主观观感，所以存的是完整的一组参数，不假设 ΔE→0。
     */
    private val calibSamples = ArrayList<CalibSample>()
    /** 最近一次真实内容采样的说明，给 UI 显示 */
    var autoSampleNote: String = "未启用"
        private set

    /**
     * 亮度通道可用性缓存。
     *
     * set() 每次拖滑杆都会被调用，不能在里面反复查 Settings.System；
     * 由 init / onResume / 亮度变化回调显式刷新。读不到时亮度曲线整组降级。
     */
    @Volatile
    private var brightnessOk: Boolean = true

    /**
     * 亮度补偿是否该生效的唯一判据：
     *   跟随开关（默认开） && 系统亮度读得到 && 曲线足够（≥ 2 点）
     * 读不到系统亮度 → 关闭补偿、退回固定校色值；之后恢复可读会自动重新接管。
     */
    private fun followEffective(c: MaskConfig): Boolean =
        ConfigStore.brightnessFollow && brightnessOk && c.curve.size >= 2

    /** 给 UI / 报告用的一句话：当前亮度补偿为什么开或为什么关 */
    fun followStateText(): String = when {
        !ConfigStore.brightnessFollow -> "已手动关闭亮度补偿：固定使用当前校色值（S 自动值 = 0）"
        config.curve.size < 2 -> "还没有生成亮度曲线：补偿关闭，固定使用当前校色值"
        !brightnessOk -> "读不到系统亮度：补偿已自动暂停，固定使用校色值（读到后自动恢复）"
        else -> "亮度补偿已开启：按系统亮度实时跟随曲线（S = %+.2f）".format(currentSGauge())
    }

    /** 双曲线模型的缓存（同底色重复记录时 hash 会变，自动失效） */
    private var dualKey: Int = Int.MIN_VALUE
    private var dualCache: DualCurve.Model? = null

    // ------------------------------------------------------------------

    fun init() {
        val app = App.instance
        landscape = DeviceEnv.isLandscape(app)
        val size = DeviceEnv.screenSize(app)
        config = loadSane(landscape, size.x, size.y, DeviceEnv.density(app))
        calibSamples.addAll(ConfigStore.calibSamples)
        // 亮度补偿分级门控：系统亮度读得到 + 曲线 ≥ 2 点 + 跟随开关开着（默认开）才接管；
        // 读不到亮度就自动关闭补偿、用固定校色值，不拿 0.5 冒充。
        brightnessAvailable()
        config = config.copy(curveEnabled = followEffective(config))
        if (ConfigStore.isFirstRun()) {
            ConfigStore.markFirstRunDone()
            ConfigStore.saveConfig(landscape, config)
        }
        initialized = true
        // 冷启动 / 清除数据后主动通知一次 SystemUI 里的 LSPosed 模块重读配置：
        // 否则它会继续拿着上一轮缓存（可能带着旧的 enabled/testBackdrop）继续绘制。
        notifyLsp()
    }

    fun addListener(listener: (MaskConfig) -> Unit) {
        listeners.addIfAbsent(listener)
    }

    fun removeListener(listener: (MaskConfig) -> Unit) {
        listeners.remove(listener)
    }

    private fun dispatch() {
        val snapshot = config
        for (l in listeners) {
            try {
                l(snapshot)
            } catch (t: Throwable) {
                // 单个监听者异常不能影响其它通道
            }
        }
    }

    /** 覆盖式修改 */
    fun set(newConfig: MaskConfig, persist: Boolean = true) {
        val c = newConfig.sanitized()
        // 亮度补偿分级门控（不再无条件打开，也不再一刀切永久关闭）：
        //   · 跟随开关默认开 + 系统亮度读得到 + 曲线 ≥ 2 点 → 补偿接管运行时 C/α；
        //   · 读不到系统亮度 → 自动暂停补偿，用固定校色值，不拿 0.5 冒充；
        //   · 曲线不足 → 无可补偿，等同关闭；
        //   · 手动改总不透明度 / RGB → 跟随开关被置 false，立即按手动值渲染，不会被曲线盖回。
        c.curveEnabled = followEffective(c)
        // 总开关关闭（没启动遮罩）：全屏校准态和自动铺的测试底色必须一并收掉。
        // 以前只关 enabled，calibration/testBackdrop 仍留在内存里：悬浮层若正处在
        // 校准态（backdropEnabled=true + fullScreenBackdrop=true），即使“没启动遮罩”
        // 也会整屏铺最后一次选的测试底色。
        if (!c.enabled) {
            if (calibration) calibration = false
            if (backdropAutoPrev >= 0) {
                if (c.testBackdrop != 0) lastBackdrop = c.testBackdrop
                backdropAutoPrev = -1
            }
            c.testBackdrop = 0
        }
        // sceneBg 是随画面变化的运行时量：每次覆盖式修改都重新注入，
        // 保证悬浮层、App 预览、UI 读数拿到的是同一份「遮罩底下是什么颜色」。
        c.sceneBg = sceneColorFor(c)
        config = c
        dispatch()
        // LSPosed 那一层在 SystemUI 进程里，只认 provider 的 notifyChange 才会重读运行时 JSON。
        // 以前只有 persistNow（260ms 防抖后）才通知：全屏校准拖动/微调（persist=false）、
        // 自动铺/收测试底色这类不落盘的改动，F 通道要等到抬手或别的操作才跟上（发顿）。
        // 这里对 F 通道即时通知；A/B 通道走 Listener 本来就是实时的。
        if (channel == CHANNEL_LSP) notifyLsp()
        if (persist) schedulePersist()
    }

    /**
     * 暗场抑制用的底色来源：校色页铺着测试底色时认它（校准期看的就是这块）；
     * 常驻运行期测试底色已收掉，用截屏实测屏色。都没有就返回 UNKNOWN_BG（不抑制），
     * 绝不拿上次挑过的色卡颜色冒充。
     */
    private fun sceneColorFor(c: MaskConfig): Int =
        if (c.testBackdrop != 0) c.testBackdrop else (liveBackdrop ?: DarkScene.UNKNOWN_BG)

    /** 关掉暗场抑制后本该生效的 α（把亮度曲线 / 亮度增益都算进来） */
    private fun rawAlpha(): Float =
        config.copy(darkSuppress = false).effectiveAlpha(currentBrightness())

    /** 当前暗场系数与生效 α 的一句话说明，给 UI 显示 */
    fun darkSceneNote(): String = DarkScene.note(
        sceneColorFor(config),
        rawAlpha(),
        config.darkSuppress,
    )

    /** 增量修改：edit { it.centerX += 0.5f } */
    fun edit(persist: Boolean = true, block: (MaskConfig) -> Unit) {
        val c = config.copy()
        block(c)
        set(c, persist)
    }

    /**
     * 手动改「遮罩颜色 / 不透明度」专用：改完立刻退出亮度曲线接管。
     *
     * 曲线生效时运行时的 C 和 α 都来自 `BrightnessCurve.sample()`，此时写
     * `config.red/alpha` 只是改了被曲线盖住的下层参数，屏幕上什么都不会变。
     * 手动操作优先：颜色/α 入口（[setColor] / [setAlphaBase]）会先把跟随开关置 false，
     * 再走这里写值；曲线数据本身保留，想恢复自适应点颜色卡的亮度补偿开关或「套用」。
     */
    fun editManual(persist: Boolean = true, block: (MaskConfig) -> Unit) {
        // 手动编辑必须同时退出自动跟随：set() 会按跟随开关重新裁决 curveEnabled，
        // 只写 curveEnabled=false 而开关还开着会被立刻改回 true（清除标定等路径会踩到）
        markManualOverride()
        edit(persist) {
            block(it)
            it.curveEnabled = false
        }
    }

    /** 手动改颜色 / 总不透明度 = 手动优先：退出自动补偿跟随（记住这个选择，可在 UI 重新打开） */
    private fun markManualOverride() {
        if (ConfigStore.brightnessFollow) ConfigStore.brightnessFollow = false
    }

    /** 半像素（或自定义步长）移动 */
    fun nudge(dx: Float, dy: Float, persist: Boolean = true) {
        edit(persist) { it.nudge(dx, dy) }
    }

    /** 四边独立微调：side 0=左 1=上 2=右 3=下 */
    fun shiftEdge(side: Int, delta: Float, persist: Boolean = true) {
        edit(persist) { it.addEdge(side, delta) }
    }

    /** 整体等比放大/缩小（每边 +delta） */
    fun grow(delta: Float, persist: Boolean = true) {
        edit(persist) { it.growBy(delta) }
    }

    fun setAppForeground(value: Boolean) {
        if (appForeground == value) return
        appForeground = value
        // 离开 App 就退出全屏校准：校准是临时工具态，残留的 calibration=true 会让
        // 悬浮层永久不让位（temporarilySuppressed 含 !calibration）并整屏铺测试底色。
        if (!value && calibration) {
            calibration = false
            autoBackdropOff()
        }
        // 回到桌面/别的 App：如果开着实时取色，立刻采集一帧，别等 8 秒轮询
        if (!value && ConfigStore.autoSampleScreen) {
            try {
                MaskAccessibilityService.kickSampling(reset = false)
            } catch (_: Throwable) {
            }
        }
        // LSPosed 模块靠 provider 拿配置：前台时也要让它知道该让位（否则遮罩会盖在 App 自己界面上）
        try {
            App.instance.contentResolver.notifyChange(CONFIG_URI, null)
        } catch (t: Throwable) {
        }
        dispatch()
    }

    fun setCalibration(on: Boolean) {
        // 校准必须在遮罩可用（enabled=true）的前提下才有窗口可点；否则校准态只是
        // 一个看不见的残留在内存里的标志，后面任何一次铺色判断都会被它带偏。
        if (on && !config.enabled) {
            edit { it.enabled = true }
        }
        if (calibration == on) return
        calibration = on
        // 校准的目的就是看色差：进校准自动在遮罩位置铺一块对照底色。
        // 这里只补不撤——退出全屏校准后还在校准页里，底色要留着，等离开页面再一起收。
        if (on) autoBackdropOn()
        dispatch()
        // LSPosed（F）在 SystemUI 进程里按 provider 的 enabled/temporarilySuppressed 决定
        // 是否让位，校准开关变化必须同步通知它重读；否则校准结束后 F 层仍按旧状态绘制。
        notifyLsp()
    }

    /** 进调试场景时自动铺一块对照底色（记住原值，退出时还原；不落盘） */
    fun autoBackdropOn() {
        if (backdropAutoPrev >= 0) return
        backdropAutoPrev = config.testBackdrop
        if (config.testBackdrop != lastBackdrop) {
            edit(persist = false) { it.testBackdrop = lastBackdrop }
        }
    }

    /**
     * 还原"我们自动铺的"底色。
     *
     * 对照底色是**工具态**：它只在"正在调"的那段时间存在，绝不能留在常驻遮罩上，
     * 否则一离开 App，状态栏那一条就永远糊着一层颜色。所以这里一律清掉，
     * 只把用户这次挑的颜色记在内存里，下次进校准页再恢复。
     */
    fun autoBackdropOff() {
        if (backdropAutoPrev < 0) return
        if (config.testBackdrop != 0) lastBackdrop = config.testBackdrop
        val prev = backdropAutoPrev
        backdropAutoPrev = -1
        if (config.testBackdrop != prev) edit(persist = false) { it.testBackdrop = prev }
    }

    /**
     * 在色卡上挑了一个对照底色 —— **只切底色，绝不动任何参数**。
     *
     * 1.12.0 之前这里会自动恢复上一档记忆的 α、按等效 ΔE 补偿、按拟合插值，
     * 结果就是「应用完校准再切回颜色调一下，参数立刻被自动改回去」。
     * 现在：
     *  · 当前这组 (颜色, α) 只有通过主页「记录当前标定点」才会被手动存下来；
     *  · 切回某档底色时，底部面板自动显示那一档上次记录的值（显示会切，参数不会）；
     *  · 想用旧值再显式点「套用上次记录」，套用是用户主动行为，不是自动改。
     */
    fun pickBackdrop(color: Int) {
        if (color == 0) return   // 「不铺」已删除；0 只作为内部"未铺"态，不由色卡进入
        lastBackdrop = color
        val s = lastRecordFor(color)
        lastBackdropNote = "底色换成 ${TestBackdrop.nameOf(color)}，参数保持不变" +
            if (s != null) "；这一档上次记录 ${lastRecordText(s)}" else "；这一档还没有记录"
        // testBackdrop 是工具态不落盘；set() 会同步 sceneBg 与亮度曲线裁决
        set(config.copy(testBackdrop = color))
    }

    // ------------------------------------------------------------------
    // 手动标定点校色引擎（颜色 × 不透明度 × 亮度）
    // ------------------------------------------------------------------

    fun calibSamples(): List<CalibSample> = calibSamples.toList()

    fun calibSampleCount(): Int = calibSamples.size

    // ------------------------------------------------------------------
    // 1.12.0 双曲线：颜色曲线 → 通用叠加值；亮度曲线 → 读屏幕亮度驱动
    // ------------------------------------------------------------------

    /** 某档底色最后一次「手动记录」的值；切底色只用来显示，绝不自动套用 */
    fun lastRecordFor(bg: Int): CalibSample? =
        if (bg == 0) null
        else calibSamples.lastOrNull { (it.bg and 0xFFFFFF) == (bg and 0xFFFFFF) }

    fun lastRecordText(s: CalibSample): String =
        "#${String.format("%06X", s.color and 0xFFFFFF)} / α ${DualCurve.pct(s.alpha)}"

    /**
     * 生效的三通道压暗量 e（只读）：**直接从库里的标定点读**。
     *
     * 纯红/纯绿/纯蓝档各自最新一条记录的 α₀ 就是该通道的 e —— 记录即入库，
     * 不需要额外「写入」或确认。旧版存进 `config.needX` 的值只在该通道
     * 没有任何纯色记录时兜底（兼容老配置）。
     */
    fun effectiveNeedAlphas(): FloatArray {
        val out = config.needAlphas().copyOf()
        for (c in 0..2) {
            val s = calibSamples.lastOrNull {
                ChannelCalib.pureChannel(it.bg) == c && !DarkScene.isOff(it.bg)
            }
            if (s != null) out[c] = s.alpha.coerceIn(0f, 1f)
        }
        return out
    }

    /** 双曲线模型（带缓存：拖滑杆时不重复跑反推） */
    fun dualCurveModel(): DualCurve.Model {
        // 缓存 key 必须覆盖 DualCurve.build() 的**全部入参**，否则改了参数却拿到旧模型。
        //
        // 这里以前只算标定点 hash + 几个开关：α 和遮罩色是 build 的入参却没进 key，
        // 于是「改完不透明度 / 颜色再点计算并全局应用」时，模型还是按上一次的 α 和颜色
        // 建好的那一份 —— 只有灰阶记录（没有三原色档）时 α 就是兜底基准、颜色就是曲线色，
        // 表现就是「改了没反应，非得再记一个标定点才生效」。
        val rgb = (config.red shl 16) or (config.green shl 8) or config.blue
        // 三通道 α 也要进 key：它是颜色与公共 α 的唯一入参。
        // 用 float 原始位而不是 *1000 截断：滑杆最小步长能把 α 调到 0.0001，
        // 截断会让 0.1% 以内的改动继续命中旧模型。
        val needR = java.lang.Float.floatToIntBits(config.needRed)
        val needG = java.lang.Float.floatToIntBits(config.needGreen)
        val needB = java.lang.Float.floatToIntBits(config.needBlue)
        val key = calibSamples.hashCode() * 31 +
            (if (config.darkSuppress) 211 else 0) +
            java.lang.Float.floatToIntBits(config.alpha) * 13 +
            rgb * 17 + needR * 3 + needG * 5 + needB * 7
        dualCache?.let { if (key == dualKey) return it }
        val m = DualCurve.build(
            calibSamples,
            config.alpha,                    // 基准 α 就是主页那个不透明度
            config.darkSuppress,
            android.graphics.Color.rgb(config.red, config.green, config.blue),
            refBrightness = currentBrightness(),   // 仅无记录亮度时兜底，模型优先用记录里的中位
            luxReadings = ConfigStore.luxReadings,
            need = effectiveNeedAlphas(),
        )
        dualKey = key
        dualCache = m
        return m
    }

    /** 当前亮度曲线是否真的在驱动 α（亮度可读 + 用户没关 + 有灰阶数据） */
    fun brightnessCurveActive(): Boolean = brightnessOk && config.curveEnabled

    /** 亮度通道缓存值：UI 的 60ms 刷新用这个，不要每次重读 Settings */
    fun brightnessKnown(): Boolean = brightnessOk

    /**
     * 把「三通道各自的 α」一次算成「公共 α + 三个颜色值」，并**全局应用**。
     *
     *     e_c = need_c　　α = max(e_c)　　C_c = 255(1 − e_c/α)
     *
     * 三个通道的 α 来自纯红/纯绿/纯蓝三档的记录（记录即入库，见 [effectiveNeedAlphas]），公共 α 与颜色
     * 是同一次算出的两半，不存在"只算出一个不透明度"的地方。
     * 三色相同时 C 全 0 —— 那是「没有色差」的正确结果，不是算失败。
     */
    fun applyUniversal(): String {
        val m = dualCurveModel()
        val u = m.universal
        if (u == null) {
            // 只有灰阶、没有三原色色差：按「灰阶 + 三原色都要齐」的规则，
            // 亮度曲线先不接管，颜色保持纯黑，先把三原色补齐。
            ConfigStore.brightnessFollow = false
            edit {
                it.curve = m.curve
                it.curveBaseAlpha = it.alpha
                it.curveEnabled = false
            }
            return if (m.hasBrightnessCurve)
                "灰阶有了、但三原色还没记录 → 亮度曲线先不接管，当前遮罩颜色保持不变。先铺纯红/绿/蓝各记录一次。"
            else
                "还没有标定点。先铺「黑→白」灰阶（亮度曲线）+「纯红/纯绿/纯蓝」（色差）各记录一次。"
        }
        val fg = u.color
        val targetA = u.alpha
        val oldA = config.alpha
        // 套用并生成曲线后：默认重新打开亮度补偿跟随（系统亮度读得到才真正生效）
        ConfigStore.brightnessFollow = true
        edit {
            it.red = android.graphics.Color.red(fg)
            it.green = android.graphics.Color.green(fg)
            it.blue = android.graphics.Color.blue(fg)
            it.alpha = targetA
            it.curve = m.curve
            it.curveBaseAlpha = if (targetA > 0.002f) targetA else 0.86f
            // 写 true 只是意图；set() 会按「开关 && 亮度可读 && 曲线≥2点」重新裁决
            it.curveEnabled = true
        }
        val hex = String.format("%06X", fg and 0xFFFFFF)
        val alphaTxt = when {
            targetA < oldA - 0.005f -> "α 降到 ${pct(targetA)}（原 ${pct(oldA)}）"
            targetA > oldA + 0.005f -> "α 升到 ${pct(targetA)}（原 ${pct(oldA)}）"
            else -> "α 保持 ${pct(targetA)}"
        }
        val curveTxt = if (m.hasBrightnessCurve) {
            when {
                !brightnessOk -> "曲线已生成；当前读不到系统亮度 → 亮度补偿暂停，固定用校色得到的 α 与颜色（读到后自动恢复）"
                else -> "已开启亮度补偿跟随：按系统亮度实时跟随曲线；手动改总不透明度 / RGB 会自动退出跟随、改用固定校色值"
            }
        } else {
            "只校了色彩、没有灰阶记录：固定用校色得到的 α 与颜色"
        }
        val modeTxt = if (fg and 0xFFFFFF != 0) {
            "三通道 e → α=max(e) → C=255(1−e/α)：最难那色落纯黑，其余往白退"
        } else {
            "三色一样 ⇒ C 全 0：不往画面加光，α 就是你要的那个浓度"
        }
        return "已应用 遮罩色 #$hex · $alphaTxt · $curveTxt\n" +
            (if (u.meanDE.isNaN()) "残余 ΔE：无实测点，算不出" else
                "残余 ΔE 平均 ${String.format("%.2f", u.meanDE)} / 最差 ${String.format("%.2f", u.maxDE)}") +
            "（$modeTxt）" +
            if (fg and 0xFFFFFF == 0 && effectiveNeedAlphas().none { it > 1e-4f }) {
                "\n要颜色：铺纯红 → 调到你看着接缝没了 → 记录；纯绿、纯蓝各来一次。" +
                    "三格 α 有了差，公共 α 和遮罩色就一起算出来了。"
            } else ""
    }

    /**
     * 手动调「遮罩颜色 R/G/B 某一个 0–255」的入口。
     *
     * 颜色和三格压暗量是同一个量的两种写法，由 `C_c = 255(1−e_c/α)` 绑定，
     * 所以这里必须反解回压暗量、让两边始终闭环，否则界面会出现"颜色变了三格没动"。
     *
     *     e_c = α · (1 − C_c / 255)
     *
     * α 用当前公共 α（三格已设就是 max(e)，没设就是 config.alpha），保持浓度不动 ——
     * 于是改颜色只动色差、不动整体深浅，符合"颜色管色差、α 管浓度"的分工。
     * C_c=255 ⇒ e_c=0（这条通道完全不压，纯白）；C_c=0 ⇒ e_c=α（压到最狠）。
     */
    fun setColor(ch: Int, value: Int) {
        val c255 = value.coerceIn(0, 255)
        editManual {
            val cur = it.alpha.coerceIn(0f, 1f).let { a ->
                ((a * 255f).roundToInt().coerceIn(1, 255)) / 255f
            }
            val needC = cur * (1f - c255 / 255f)
            when (ch) {
                0 -> { it.red = c255; it.needRed = needC }
                1 -> { it.green = c255; it.needGreen = needC }
                else -> { it.blue = c255; it.needBlue = needC }
            }
        }
    }

    /**
     * 总「不透明度」滑杆的入口：它就是公共 α。
     *
     * 三格已设时**同比例缩放**它们：`need_c' = need_c × (新α / 旧α)`。
     * 这样 `max(e)` 跟着新 α 走，而 `C_c = 255(1−e_c/α)` 里比值不变 ——
     * 颜色原样保留，只有深浅变。于是「总不透明度」和「三格」两个入口
     * 各自管一件事、永不相撞：总滑杆管浓度，三格管色差。
     *
     * 三格全空时直接写 α：此时三色同浓度、C 全 0，它就是一个纯浓度滑杆。
     */
    fun setAlphaBase(a: Float) {
        val v = a.coerceIn(0f, 1f)
        val al = config.needAlphas()
        val mx = al.maxOrNull() ?: 0f
        editManual {
            it.alpha = v
            if (mx > 1e-4f && v > 1e-4f) {
                val k = v / mx
                it.needRed = al[0] * k
                it.needGreen = al[1] * k
                it.needBlue = al[2] * k
            }
        }
    }

    /**
     * 当前生效的亮度补偿 S 刻度（−50.00..+50.00，0 = 与校色基准一致、不补偿）。
     *
     * 每次调用现算（读当前系统亮度 + 当前底色 → 查曲线），不缓存采样值，
     * 所以亮度一变、底色一变，UI 读数立刻跟着走。
     * 走 [MaskConfig.autoGauge] 这一个口子，保证 UI 读数、渲染、报告同源。
     */
    fun currentSGauge(): Float = config.autoGauge(currentBrightness())

    /**
     * 当前这块区域的实际发光量 Y = f(底色 B, 系统亮度)，亮度曲线就查在它上面。
     * 与 [MaskConfig.curveX] 同源，供 UI 显示"这个 Y 补偿出了多少 S"。
     */
    fun currentLumY(): Float = config.curveX(currentBrightness())

    /** 两段式报告：① 基础补偿 ② 亮度曲线 ③ 建议与诊断 */
    fun dualCurveReport(): String = DualCurve.report(
        dualCurveModel(),
        currentBrightness(),
        brightnessAvailable(),
        config.curveEnabled,
        config.alpha,
        config.curveX(currentBrightness()),
    ) + buildString {
        if (config.curveEnabled) {
            append("\n\n【④ 自动亮度补偿（当前）】\n")
            append("这一档算法算出的差异 S %+.2f（相对校色基准，正常贴近 0）。".format(currentSGauge()))
            append("\n应用方式：把曲线目标输出相对基准层的差值反解成一层白/黑薄层的权重，")
            append("不透明度变化与颜色掺白/掺黑合并成一笔、合计等于差值；算到多少就用多少，不设上限。")
            append("手动拖 S 到 ±50 仍可看满量程效果（仅预览）。")
        } else {
            append("\n\n【④ 自动亮度补偿（当前）】\n")
            append(followStateText())
        }
    }

    /**
     * 亮度通道是否真的读到了值；读不到时曲线没有横轴，必须整组让位。
     * 顺带刷新缓存，让 set() 的降级裁决跟上当前设备状态。
     */
    fun brightnessAvailable(): Boolean {
        val ok = try {
            BrightnessProbe.available(App.instance)
        } catch (t: Throwable) {
            false
        }
        val changed = ok != brightnessOk
        brightnessOk = ok
        // 亮度可用性影响模型兜底基准（无记录亮度时 refB 取它），变了要让缓存失效
        if (changed) dualKey = Int.MIN_VALUE
        // 双向自动裁决：从可读变不可读 → 补偿暂停、退回固定校色值；
        // 从不可读变可读 → 若跟随开关开着且曲线齐全，自动恢复补偿（无需用户再点）。
        val want = followEffective(config)
        if (config.curveEnabled != want) {
            config = config.copy(curveEnabled = want)
            dispatch()
            if (channel == CHANNEL_LSP) notifyLsp()
        } else if (changed) {
            dispatch()
        }
        return ok
    }

    /** 是否有一个已知底色可以拿来做标定（校色页铺着测试底色） */
    fun backdropKnown(): Boolean = calibBackdrop() != null

    /**
     * 标定用的底色：只认色卡上的测试底色。
     *
     * 已删除"不铺"选项；实测屏色（[liveBackdrop]）只服务运行期暗场抑制，
     * 不参与标定。没有测试底色就返回 null，记录/反推明确待命，不伪造底色。
     */
    fun calibBackdrop(): Int? = if (config.testBackdrop != 0) config.testBackdrop else null

    /** 给 UI 用的底色来源说明 */
    fun backdropLabel(): String = when {
        config.testBackdrop != 0 -> "测试底色 ${TestBackdrop.nameOf(config.testBackdrop)}"
        else -> "未铺测试底色"
    }

    /** 无障碍截屏回调：记下框外真实屏色（供运行期暗场抑制与按真实内容算亮度） */
    fun setScreenSample(bg: Int, comp: Int) {
        if (bg == 0) return
        // 实时取色已关闭时，丢掉了在途的迟到回调：否则关了还会被上一帧屏色顶回来
        if (!ConfigStore.autoSampleScreen) return
        liveBackdrop = bg
        // 真实画面变暗/变亮时，暗场系数必须立刻跟着变，悬浮层才会实时淡入淡出。
        // 校色页铺着测试底色时 sceneColorFor 优先认测试底色；常驻运行期才用实测值。
        // 换新对象而不是原地改字段：各通道监听者都拿着旧引用，原地改会漏刷新。
        config = config.copy(sceneBg = sceneColorFor(config))
        dispatch()
        // LSPosed 那层在 SystemUI 进程里，只认 provider 的 notifyChange 才会重读运行时 JSON；
        // 不通知的话 sceneBg 永远停在旧值，OLED 暗场抑制在 F 通道上不会随实时屏色淡出。
        if (channel == CHANNEL_LSP) notifyLsp()
    }

    /**
     * 「记录当前数据」：把这一刻的 (底色, 亮度, 遮罩色, 不透明度) 存成一个标定点。
     * 同一底色 + 同一亮度重复记录会覆盖旧点，所以可以边调边记，不会越记越乱。
     *
     * [comp] 是可选的闭环实测合成色；有它就能反推该通道的真实有效 α。
     */
    fun recordCalibSample(comp: Int = 0): Pair<Int, String> {
        val bg = calibBackdrop()
            ?: return calibSamples.size to "当前未铺测试底色：先到「校色」页选一档底色（进入时会自动铺）"
        // 只用本次传入的实测合成色，不复用旧的实测值，避免张冠李戴
        val measured = if (comp != 0) comp else 0
        val l = try { BrightnessProbe.read(App.instance) ?: Float.NaN } catch (t: Throwable) { Float.NaN }
        // 记「屏幕上真正生效的 α 和颜色」，不是 config 里那两个下层值。
        // 亮度曲线接管时 config.alpha 只是被覆盖的底层值，拿它当标定数据会让
        // 曲线从源头就错位：看到的是 80%，记下来却是 60%，后面怎么反推都偏。
        // 曲线开着时颜色由曲线那一点决定，这一条同样要以「屏幕上现在是什么色」为准。
        // 记「固定的校色色差 C₀ + 固定 α₀」，**不记渲染时的压暗色** —— 否则标定点会
        // 随底色/压暗/曲线来回变，形成「记录 → 拟合 → 渲染 → 再记录」的循环。B 取框外
        // 底色（不随遮罩变）、颜色取 C₀（不变）、α 取 α₀（不变），标定数据才稳定。
        val usedA = config.alpha.coerceIn(0f, 1f)
        val usedC = android.graphics.Color.rgb(config.red, config.green, config.blue)
        val smp = CalibSample(
            bg, l,
            android.graphics.Color.red(usedC),
            android.graphics.Color.green(usedC),
            android.graphics.Color.blue(usedC),
            usedA, measured,
        )
        val sameL = { a: Float, b: Float ->
            (!a.isFinite() && !b.isFinite()) || (a.isFinite() && b.isFinite() && kotlin.math.abs(a - b) < 0.02f)
        }
        calibSamples.removeAll { it.bg == bg && sameL(it.brightness, l) }
        calibSamples += smp
        if (calibSamples.size > 64) calibSamples.removeAt(0)
        ConfigStore.calibSamples = calibSamples.toList()
        dualKey = Int.MIN_VALUE      // 标定点变了，双曲线要重算
        // 注意：这里**不自动写三通道压暗量**。三通道 e 由 [effectiveNeedAlphas] 直接从
        // 库里的纯红/纯绿/纯蓝记录读取 —— 点「记录当前档」= 把当前 (底色/亮度/RGB/α)
        // 入库，计算时自然生效，不需要任何确认框或二次写入。
        val lText = if (l.isFinite()) "亮度 ${BrightnessProbe.percentText(l)}" else "亮度不可用"
        val tag = if (smp.hasMeasurement()) " · 含实测合成色" else ""
        // OLED 纯黑无色差：这类点只能当 (L=0, e=0) 锚点，不能当「黑底也要补偿」的样本
        val darkTag = if (DarkScene.isOff(bg)) {
            "\n注意：纯黑子像素全灭、理论上 Δ=0，此点仅作零补偿锚点，不参与分通道评分"
        } else ""
        return calibSamples.size to "已记录 ${backdropLabel()} / $lText，共 ${calibSamples.size} 点$tag$darkTag"
    }


    /**
     * 清除「当前选中底色」这一档的标定数据（只清这一档，其余底色保留）。
     *
     *  - 删掉所有与该底色相同的标定点；
     *  - 若是纯红/纯绿/纯蓝档，同时把对应通道的压暗量 e 归零（回到「未设」）；
     *  - 不动当前遮罩颜色 R/G/B 与总不透明度 α₀（要点「套用」才会按新数据重算）。
     */
    fun clearCurrentCalib(): Pair<Int, String> {
        val bg = calibBackdrop()
            ?: return calibSamples.size to "当前未铺测试底色，无法定位要清除哪一档；先到「校色」页选一档底色"
        val rgb = bg and 0xFFFFFF
        val pure = ChannelCalib.pureChannel(bg)
        val hadNeed = pure >= 0 && effectiveNeedAlphas()[pure] > 1e-4f
        val removed = calibSamples.count { (it.bg and 0xFFFFFF) == rgb }
        if (removed > 0) {
            calibSamples.removeAll { (it.bg and 0xFFFFFF) == rgb }
            ConfigStore.calibSamples = calibSamples.toList()
        }
        dualKey = Int.MIN_VALUE
        // 纯色档：把旧版可能残留的 needX 也归零，避免删了库里的记录后又被兜底值顶回来
        if (pure >= 0 && (removed > 0 || config.needAlphas()[pure] > 0f)) {
            editManual {
                when (pure) {
                    0 -> it.needRed = 0f
                    1 -> it.needGreen = 0f
                    else -> it.needBlue = 0f
                }
            }
        }
        val msg = if (removed == 0 && !hadNeed) {
            "当前底色（${backdropLabel()}）还没有标定数据，无需清除"
        } else {
            val ch = if (pure >= 0 && hadNeed) " · " + "RGB"[pure] + " 通道压暗量已归零" else ""
            "已清除 ${backdropLabel()} 的 $removed 个标定点$ch（其余底色保留）"
        }
        return calibSamples.size to msg
    }

    /**
     * 清除全部校色数据：所有标定点 + 三通道压暗量 + 已生成的曲线。
     *
     * 当前遮罩颜色 R/G/B 与总不透明度 α₀ 保留 —— 它们是正在显示的遮罩参数，
     * 不属于「标定数据」，不连带清掉（界面上会明确提示）。
     */
    fun clearAllCalib(): Pair<Int, String> {
        val n = calibSamples.size
        calibSamples.clear()
        ConfigStore.calibSamples = emptyList()
        dualKey = Int.MIN_VALUE
        editManual {
            it.needRed = 0f
            it.needGreen = 0f
            it.needBlue = 0f
            it.curve = emptyList()
            it.curveEnabled = false
            it.curveBaseAlpha = 0.86f
        }
        return 0 to "已清除全部校色数据（标定点 $n 个 · 三通道压暗量 · 曲线）；当前遮罩颜色与不透明度保留"
    }

    /** 当前亮度；读不到时给 0.5 顶一个显示值（这种情况下亮度轴不参与校准，见 [dualCurveModel]） */
    fun currentBrightness(): Float = try {
        BrightnessProbe.screen(App.instance)
    } catch (t: Throwable) {
        0.5f
    }

    /** 当前亮度原值，读不到就是 NaN（测光要如实记"没有"，不能拿 0.5 冒充） */
    fun brightnessNow(): Float = try {
        // 测光记录必须区分「读不到」(NaN) 与「就是 50%」：三态读取，读不到返回 NaN
        BrightnessProbe.read(App.instance) ?: Float.NaN
    } catch (t: Throwable) {
        Float.NaN
    }

    /** 摄像头测光记录：(系统亮度, 相对照度) */
    fun luxReadings(): List<Pair<Float, Float>> = ConfigStore.luxReadings

    /**
     * 存一档测光。同一亮度档只留最后一次 —— 同一档测两遍必然有一次读数偏了
     * （对焦没稳、采样框压到黑块），留最后一次符合"我刚重测过"的直觉。
     */
    fun addLuxReading(bright: Float, lux: Float): List<Pair<Float, Float>> {
        if (!bright.isFinite() || !lux.isFinite() || lux <= 0f) return ConfigStore.luxReadings
        val b = bright.coerceIn(0f, 1f)
        val list = ConfigStore.luxReadings.toMutableList()
        list.removeAll { kotlin.math.abs(it.first - b) < 0.005f }
        list += b to lux
        ConfigStore.luxReadings = list
        dualKey = Int.MIN_VALUE      // 实测数据变了，曲线要重算
        return ConfigStore.luxReadings
    }

    fun noteAutoSample(text: String) {
        if (autoSampleNote == text) return
        autoSampleNote = text
        // 状态文案变了要让界面刷新（取色在后台循环里，不会有人主动 refreshAll）
        dispatch()
    }

    /**
     * 打开/关闭「亮度补偿跟随」（用户意图，默认开）。
     *
     * 打开时重新读一次亮度可用性并裁决：缺曲线 / 读不到亮度时不假装生效，返回明确原因；
     * 读不到亮度只是暂停，等亮度可读时 [brightnessAvailable] 会自动恢复补偿。
     */
    fun setBrightnessFollow(on: Boolean): String {
        ConfigStore.brightnessFollow = on
        brightnessOk = try {
            BrightnessProbe.available(App.instance)
        } catch (t: Throwable) {
            false
        }
        // 开关/亮度可用性变了，模型也必须按最新条件重建
        dualKey = Int.MIN_VALUE
        config = config.copy(curveEnabled = followEffective(config))
        dispatch()
        if (channel == CHANNEL_LSP) notifyLsp()
        schedulePersist()
        return when {
            !on -> "已关闭亮度补偿：固定使用当前校色值（S 自动值 = 0）"
            config.curve.size < 2 -> "已开启亮度补偿，但还没有曲线：先去校色页记录标定点并「套用并计算」"
            !brightnessOk -> "已开启，但当前读不到系统亮度：补偿暂停，读到后自动恢复"
            else -> "已开启亮度补偿：按系统亮度实时跟随曲线"
        }
    }

    fun setAutoSample(on: Boolean) {
        ConfigStore.autoSampleScreen = on
        if (!on) {
            // 关闭后必须丢掉上一帧实测屏色并立刻重算 sceneBg：以前只改了开关，
            // 渲染仍沿用 liveBackdrop 里的旧屏色（表现为「关了上面还是老样子」），
            // 直到下一次 set()（比如重新「套用并计算」）才顺手刷新。
            liveBackdrop = null
        }
        autoSampleNote = if (on) "精算已启用 · ${ConfigStore.sampleSummary()} · 按真实屏色算亮度；取不到则退回系统亮度估算" else "未启用 · 亮度走系统亮度估算（不截图）"
        config = config.copy(sceneBg = sceneColorFor(config))
        dispatch()
        if (channel == CHANNEL_LSP) notifyLsp()
        // 立刻触发一次取色/停表：以前要等关机周期里那 8 秒轮询醒来，
        // 首次打开要等半天才生效，看起来像「第一次打开失效」
        try {
            MaskAccessibilityService.kickSampling(reset = true)
        } catch (_: Throwable) {
        }
    }

    /** 用户在界面改了采样间隔/自适应开关：立即生效并写入状态文案 */
    fun onSampleSettingsChanged() {
        if (ConfigStore.autoSampleScreen) {
            autoSampleNote = "精算已启用 · ${ConfigStore.sampleSummary()} · 按真实屏色算亮度；取不到则退回系统亮度估算"
            try {
                MaskAccessibilityService.kickSampling(reset = true)
            } catch (_: Throwable) {
            }
        }
        dispatch()
    }

    fun onBrightnessChanged() {
        // 1.12.0：亮度只驱动「亮度曲线」的 α，不再按底色自动改颜色/α。
        // 全局叠加值是用户一次性应用的，亮度变化不该把它覆盖掉。
        //
        // 模型里的 refBrightness 是「记录里没有任何亮度值」时的兜底基准，
        // 屏幕亮度一变它就可能变，所以在这里显式作废缓存。放在这里而不是塞进
        // 缓存 key：key 里算亮度要读一次 Settings.System，而 UI 每 60ms 就查一次模型，
        // 等于每秒几十次跨进程读，拖滑杆会卡。
        dualKey = Int.MIN_VALUE
        brightnessAvailable()
        dispatch()
    }

    private fun pct(a: Float): String = String.format("%.2f%%", a * 100f)

    /** 屏幕旋转 / 分辨率变化时调用 */
    fun reloadForCurrentRotation() {
        val app = App.instance
        val isLandscape = DeviceEnv.isLandscape(app)
        val size = DeviceEnv.screenSize(app)
        // 对照底色是运行时工具态、不落盘：转屏加载另一边配置时要把当前铺的底色带过去。
        // 否则 Activity 与 Service 都会收到 onConfigurationChanged，后一次 reload 会把
        // 页面重建后刚补上的底色再次清掉。
        val keepTestBackdrop = config.testBackdrop
        // 先把还没落盘的改动写进"当前方向"，否则刚调完就转屏会丢
        flush()
        landscape = isLandscape
        val loaded = loadSane(isLandscape, size.x, size.y, DeviceEnv.density(app))
        // 先刷新亮度可用性（不要在这里对旧方向的 config 做 dispatch / 改 curveEnabled：
        // 那会在转屏瞬间把旧方向配置又广播给各层；只更新状态，再一次性切到新方向配置）
        brightnessOk = try {
            BrightnessProbe.available(app)
        } catch (t: Throwable) {
            false
        }
        dualKey = Int.MIN_VALUE
        // 与 set() 同口径：按「跟随开关 && 亮度可读 && 曲线≥2点」重新裁决
        val base = loaded.copy(
            curveEnabled = followEffective(loaded),
            testBackdrop = keepTestBackdrop,
        )
        // 保留当前实测屏色供暗场抑制（liveBackdrop 不落盘）
        config = base.copy(sceneBg = sceneColorFor(base))
        dispatch()
        // 新方向配置要显式通知 LSP：flush() 的 notifyChange 发生在加载新配置之前，
        // SystemUI 若在那一刻读到的是旧方向，之后就不会再自动跟过来
        notifyLsp()
    }

    /**
     * 「清除本机全部配置」后的内存重置：恢复到首次安装的全新状态。
     * 必须同时清内存里的标定点/曲线缓存/实测底色，否则旧进程里仍可能看到旧校色数据。
     */
    fun resetAllLocal() {
        val app = App.instance
        handler.removeCallbacks(saveTask)
        calibration = false
        backdropAutoPrev = -1
        liveBackdrop = null
        lastBackdrop = 0xFF666666.toInt()
        calibSamples.clear()
        dualKey = Int.MIN_VALUE
        dualCache = null
        autoSampleNote = "未启用"
        landscape = DeviceEnv.isLandscape(app)
        val size = DeviceEnv.screenSize(app)
        brightnessOk = try {
            BrightnessProbe.available(app)
        } catch (t: Throwable) {
            false
        }
        val loaded = loadSane(landscape, size.x, size.y, DeviceEnv.density(app))
        val fresh = loaded.copy(curveEnabled = followEffective(loaded))
        config = fresh.copy(sceneBg = sceneColorFor(fresh))
        ConfigStore.markFirstRunDone()
        ConfigStore.saveConfig(landscape, fresh)
        dispatch()
        notifyLsp()
        try {
            MaskAccessibilityService.kickSampling(reset = true)
        } catch (_: Throwable) {
        }
    }

    /**
     * 从备份文件导入后，把磁盘上的新配置完整载入内存并广播给所有通道。
     *
     * 和 [reloadForCurrentRotation] 的区别：导入会替换方向配置之外的标定点、
     * 实测光强、自动采样等全局数据，而且必须先取消旧的延迟落盘任务，
     * 否则 260ms 后旧内存配置会把刚导入的文件覆盖回去。
     */
    fun reloadAfterImport() {
        val app = App.instance
        handler.removeCallbacks(saveTask)
        val isLandscape = DeviceEnv.isLandscape(app)
        val size = DeviceEnv.screenSize(app)
        val keepTestBackdrop = config.testBackdrop
        landscape = isLandscape
        calibSamples.clear()
        calibSamples.addAll(ConfigStore.calibSamples)
        brightnessOk = try {
            BrightnessProbe.available(app)
        } catch (t: Throwable) {
            false
        }
        dualKey = Int.MIN_VALUE
        backdropAutoPrev = -1
        liveBackdrop = null
        lastBackdrop = 0xFF666666.toInt()
        val loaded = loadSane(isLandscape, size.x, size.y, DeviceEnv.density(app))
        val base = loaded.copy(
            curveEnabled = followEffective(loaded),
            testBackdrop = if (loaded.enabled) keepTestBackdrop else 0,
        )
        config = base.copy(sceneBg = sceneColorFor(base))
        autoSampleNote = if (ConfigStore.autoSampleScreen) {
            "精算已启用 · ${ConfigStore.sampleSummary()} · 按真实屏色算亮度；取不到则退回系统亮度估算"
        } else {
            "未启用 · 亮度走系统亮度估算（不截图）"
        }
        dispatch()
        notifyLsp()
        try {
            MaskAccessibilityService.kickSampling(reset = true)
        } catch (_: Throwable) {
        }
    }

    fun persist() {
        schedulePersist()
    }

    /** 读取 + 体检；坏配置修好后立刻写回磁盘，免得每次启动都重复修 */
    private fun loadSane(isLandscape: Boolean, w: Int, h: Int, density: Float): MaskConfig {
        val loaded = ConfigStore.loadConfig(isLandscape, w, h, density).sanitized()
        val fixed = sane(loaded)
        if (fixed !== loaded) ConfigStore.saveConfig(isLandscape, fixed)
        return fixed
    }

    /**
     * 配置体检：几何已经"看不见"就拉回默认机位。
     *
     * 典型坏法：把四边一路往里收成负宽度，或用旧版本直接把中心拖到屏幕外。
     * 这种配置画出来连底色带都没有——用户只会看到顶部一片空白。
     * 颜色 / 不透明度 / 形状等其它参数全部保留，只重置"在哪、多大"。
     */
    private fun sane(c: MaskConfig): MaskConfig {
        return try {
            val app = App.instance
            val size = DeviceEnv.screenSize(app)
            if (size.x <= 0 || size.y <= 0) {
                c
            } else if (c.isInvisible(size.x, size.y)) {
                c.repairedFor(size.x, size.y, DeviceEnv.density(app))
            } else {
                c
            }
        } catch (t: Throwable) {
            c
        }
    }

    /** 立即落盘（取消待执行的防抖任务） */
    fun flush() {
        handler.removeCallbacks(saveTask)
        persistNow()
    }

    private fun schedulePersist() {
        handler.removeCallbacks(saveTask)
        handler.postDelayed(saveTask, 260)
    }

    private fun persistNow() {
        val app = App.instance
        // 坏配置（几何看不见 / 跑到屏幕外）绝不落盘，否则下次进来顶部就是全空
        ConfigStore.saveConfig(landscape, sane(config))
        try {
            app.contentResolver.notifyChange(CONFIG_URI, null)
        } catch (t: Throwable) {
        }
    }

    val channel: Int
        get() = ConfigStore.channel

    /**
     * 当前选中的通道**此刻是不是真的在画**。
     *
     * [channel] 只代表用户的意愿（存在磁盘上）：无障碍服务可能已经被 ROM 清掉，
     * 悬浮窗进程也可能被杀。界面必须用它而不是 channel 来判断「已常驻」，
     * 否则会出现"界面显示常驻、屏幕上其实什么都没有"。
     */
    /** 最近一次收到 LSPosed 模块心跳的时间（模块在 SystemUI 里挂上遮罩后写入） */
    @Volatile
    private var xposedPingAt: Long = 0L

    /** 发心跳的 SystemUI 模块版本号（旧版模块不带版本，给"未上报"） */
    @Volatile
    private var xposedModuleVer: String = ""

    /** 模块在 SystemUI 进程里调 MaskProvider.call("xposed_ping") 时调用 */
    fun noteXposedPing(moduleVer: String? = null) {
        xposedPingAt = System.currentTimeMillis()
        if (!moduleVer.isNullOrBlank()) xposedModuleVer = moduleVer
    }

    /** LSPosed 模块是否真的挂在 SystemUI 里（2.5 分钟内收到过心跳） */
    fun xposedAlive(): Boolean =
        xposedPingAt > 0L && System.currentTimeMillis() - xposedPingAt < 150_000L

    /** SystemUI 里实际加载的模块版本（供界面判断是不是还在跑旧算法） */
    fun xposedModuleVersion(): String = xposedModuleVer

    /**
     * 模块在线但版本比当前安装的 App 旧：模块跑在 SystemUI 进程里，覆盖安装不会
     * 自动换掉已在运行的代码，必须重启手机或重启 SystemUI 才会加载新算法。
     * 旧模块不带版本号（空串）也按旧版处理。
     */
    fun xposedStale(): Boolean {
        if (!xposedAlive()) return false
        val v = xposedModuleVer
        return v != com.udcmask.app.BuildConfig.VERSION_NAME
    }

    fun channelLive(): Boolean = when (channel) {
        CHANNEL_SERVICE -> com.udcmask.app.service.MaskService.running
        CHANNEL_ACCESSIBILITY -> com.udcmask.app.service.MaskAccessibilityService.isRunning()
        CHANNEL_LSP -> xposedAlive()
        else -> false
    }

    /** 通道的存活状态变了（服务连上/断开）时，让界面重画一次 */
    fun notifyChannelStateChanged() {
        dispatch()
    }

    /**
     * 切换运行通道。会触发一次 dispatch，让各通道的服务立刻
     * "该显示的显示、该让位的让位"，避免两条通道同时画导致颜色叠深。
     */
    fun setChannel(value: Int) {
        // 换通道或停到 OFF 时退出全屏校准并收掉测试底色：校准窗口属于旧通道的
        // 临时投影，不跟着撤掉的话会留下一个整屏铺色的无主悬浮窗。
        if (calibration && (value != channel || value == CHANNEL_OFF)) {
            calibration = false
            autoBackdropOff()
        }
        // 即使值没变也要 dispatch 一次：服务刚连上 / 权限刚授予时，
        // 各通道需要一次「该显示就显示」的指令，否则会停在半死状态。
        ConfigStore.channel = value
        // 通知 LSPosed 模块（SystemUI 里的 ContentObserver）重读 allow：
        // 只有 channel == CHANNEL_LSP 时模块才画，避免 A/B 和 LSP 两层叠深。
        try {
            App.instance.contentResolver.notifyChange(CONFIG_URI, null)
        } catch (t: Throwable) {
        }
        dispatch()
    }

    /**
     * 一键授权之后自动挑一条**真的能画**的通道。
     *
     * 以前一键配置只改权限、不切通道：通道还是「关」，于是只有 App 内的预览条幅
     * 在画，退出 App 什么都没有 —— 看起来就是「无障碍不生效」。
     */
    fun autoPickChannel(ctx: Context): String {
        val overlay = try { com.udcmask.app.priv.Priv.hasOverlay(ctx) } catch (t: Throwable) { false }
        val accEnabled = try { com.udcmask.app.priv.Priv.accessibilityEnabled(ctx) } catch (t: Throwable) { false }
        val accAlive = com.udcmask.app.service.MaskAccessibilityService.isRunning()
        val pick = when {
            overlay -> CHANNEL_SERVICE
            accEnabled && accAlive -> CHANNEL_ACCESSIBILITY
            accEnabled -> CHANNEL_ACCESSIBILITY
            else -> CHANNEL_OFF
        }
        setChannel(pick)
        return when (pick) {
            CHANNEL_SERVICE -> "已切到「悬浮窗」通道（root 已授予悬浮窗权限），退出 App 也会画"
            CHANNEL_ACCESSIBILITY ->
                if (accAlive) "已切到「无障碍」通道，退出 App 也会画"
                else "无障碍已在系统里启用，但服务还没连上：稍等两秒或重启一次 App"
            else -> "没有可用的绘制通道：悬浮窗权限和无障碍都没生效"
        }
    }
}
