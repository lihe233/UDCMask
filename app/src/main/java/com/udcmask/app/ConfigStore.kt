package com.udcmask.app

import android.content.Context
import android.content.SharedPreferences
import com.udcmask.core.CalibSample
import com.udcmask.core.MaskConfig
import com.udcmask.core.Presets

/**
 * 配置持久化。按"屏幕方向"分别保存，因为横竖屏下摄像头所在的物理像素位置完全不同。
 */
object ConfigStore {

    private const val PREF = "udcmask_prefs"
    private const val K_PORTRAIT = "cfg_portrait"
    private const val K_LANDSCAPE = "cfg_landscape"
    private const val K_CHANNEL = "channel"
    private const val K_STEP = "nudge_step"
    private const val K_TUNE_STEP = "tune_step"
    private const val K_PRESET = "last_preset"
    private const val K_FIRST_RUN = "first_run_done"
    private const val K_ONBOARDING = "onboarding_done"
    private const val K_HIDE_NOTIF = "hide_notification"
    private const val K_CALIB_SAMPLES = "calib_samples"
    private const val K_AUTO_SAMPLE = "auto_sample_screen"
    private const val K_SAMPLE_INTERVAL = "sample_interval_ms"
    private const val K_SAMPLE_ADAPTIVE = "sample_adaptive"
    private const val K_FOLLOW = "brightness_follow"
    private const val K_LUX = "lux_readings"
    private const val K_WATCHDOG = "watchdog_wanted"

    private lateinit var sp: SharedPreferences

    fun init(ctx: Context) {
        sp = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)
    }

    fun isFirstRun(): Boolean = !sp.getBoolean(K_FIRST_RUN, false)

    fun markFirstRunDone() {
        sp.edit().putBoolean(K_FIRST_RUN, true).apply()
    }

    /** 首次启动引导（权限方案 + 使用说明）是否已完成；完成后再启动不再弹出，可在「更多」页重开 */
    fun onboardingDone(): Boolean = sp.getBoolean(K_ONBOARDING, false)

    fun setOnboardingDone(done: Boolean = true) {
        sp.edit().putBoolean(K_ONBOARDING, done).apply()
    }

    /** 当前运行通道：0=关闭 1=前台服务悬浮窗 2=无障碍悬浮层 */
    var channel: Int
        get() = sp.getInt(K_CHANNEL, 0)
        set(value) = sp.edit().putInt(K_CHANNEL, value).apply()

    /** 几何微调可选步长：0.01 / 0.1 / 1 / 10（旧配置里的其它值自动落到最近一档） */
    val nudgeSteps: List<Float> = listOf(0.01f, 0.1f, 1f, 10f)

    /** 几何微调步长（位置/尺寸/形状/羽化的 −/+，可选 0.01 / 0.1 / 1 / 10，默认 1px） */
    var nudgeStep: Float
        get() {
            val raw = sp.getFloat(K_STEP, 1f)
            return nudgeSteps.minByOrNull { kotlin.math.abs(it - raw) } ?: 1f
        }
        set(value) = sp.edit().putFloat(K_STEP, value).apply()

    /**
     * 校色精度：校色页「总不透明度 / R/G/B」数值 −/+ 每次推进量，三档 0.01 / 0.1 / 1。
     * 与几何 nudgeStep 分开——几何按像素走，这里按颜色浓度走，互不影响。
     *
     * 读取时和 [nudgeStep] 一样吸附到最近一档：导入的备份 / 旧版本残留的其它值
     * 不会变成「一点跳 50」这种离谱步长，而分段按钮的高亮也和实际步长保持一致。
     */
    private val tuneSteps: List<Float> = listOf(0.01f, 0.1f, 1f)

    var tuneStep: Float
        get() {
            val raw = sp.getFloat(K_TUNE_STEP, 0.01f)
            return tuneSteps.minByOrNull { kotlin.math.abs(it - raw) } ?: 0.01f
        }
        set(value) = sp.edit().putFloat(K_TUNE_STEP, value).apply()

    var lastPresetId: String
        get() = sp.getString(K_PRESET, "") ?: ""
        set(value) {
            sp.edit().putString(K_PRESET, value).apply()
        }

    /** 关掉常驻通知：服务仍然跑，但不再挂一条通知（前台服务会降级成普通服务） */
    var hideNotification: Boolean
        get() = sp.getBoolean(K_HIDE_NOTIF, false)
        set(value) = sp.edit().putBoolean(K_HIDE_NOTIF, value).apply()

    /** 真实内容自动跟随：无障碍低频截屏取框外底色，默认关（耗电 + FLAG_SECURE 会失败） */
    var autoSampleScreen: Boolean
        get() = sp.getBoolean(K_AUTO_SAMPLE, false)
        set(value) = sp.edit().putBoolean(K_AUTO_SAMPLE, value).apply()

    // ---- 实时取色精算的采样频率（按时间间隔）----

    /** 采样间隔毫秒（≥1，默认 1800，不设人工上限）；实际下一帧会等上一帧计算生效后再排 */
    var sampleIntervalMs: Int
        get() = sp.getInt(K_SAMPLE_INTERVAL, 1800).coerceAtLeast(1)
        set(value) = sp.edit().putInt(K_SAMPLE_INTERVAL, value.coerceAtLeast(1)).apply()

    /** 画面静止时是否自动把采样间隔放慢（×1 → ×2 → ×4）省电，默认开 */
    var sampleAdaptive: Boolean
        get() = sp.getBoolean(K_SAMPLE_ADAPTIVE, true)
        set(value) = sp.edit().putBoolean(K_SAMPLE_ADAPTIVE, value).apply()

    /** 用户设置的基础采样间隔（ms，按时间；静止自动放慢在服务层另乘倍率） */
    fun sampleBaseIntervalMs(): Long = sampleIntervalMs.toLong().coerceAtLeast(1L)

    /** 采样频率的一句话说明，给 UI 与状态文案共用 */
    fun sampleSummary(): String {
        val adaptive = if (sampleAdaptive) "，静止自动放慢（最高 ×4）" else ""
        return "每 ${sampleIntervalMs}ms$adaptive"
    }

    /**
     * 亮度补偿跟随的「用户意图」，默认开。
     *
     * 真正是否生效由三层共同决定（见 MaskState）：
     *   意图开 && 系统亮度读得到 && 曲线点 ≥ 2
     * 任一条不满足就自动关闭补偿、退回固定校色值；读不到系统亮度时不拿 0.5 冒充。
     * 手动改总不透明度 / R/G/B 会被置为 false（手动优先），可在颜色卡重新打开。
     */
    var brightnessFollow: Boolean
        get() = sp.getBoolean(K_FOLLOW, true)
        set(value) = sp.edit().putBoolean(K_FOLLOW, value).apply()

    /** 用户是否启用过保活守护脚本（总开关关掉时暂停脚本，再打开时按这个标记自动装回） */
    var watchdogWanted: Boolean
        get() = sp.getBoolean(K_WATCHDOG, false)
        set(value) = sp.edit().putBoolean(K_WATCHDOG, value).apply()

    /**
     * 摄像头测光记录：(系统亮度, 相对照度)。
     *
     * 和标定点分开存，因为它跟"调到什么颜色"无关 —— 它量的是屏幕本体发了多少光，
     * 横竖屏、换遮罩、换颜色都不影响。全局一份，不分方向。
     *
     * 用 "亮度:照度" 拼成的字符串存（最多 32 档），比 JSON 省事，也不会因为
     * 浮点格式差异导致整个列表解析失败 —— 单条读坏了跳过就行。
     */
    var luxReadings: List<Pair<Float, Float>>
        get() {
            val raw = sp.getString(K_LUX, "") ?: ""
            if (raw.isBlank()) return emptyList()
            return raw.split(',').mapNotNull { seg ->
                val i = seg.indexOf(':')
                if (i <= 0) null else {
                    val b = seg.substring(0, i).toFloatOrNull()
                    val l = seg.substring(i + 1).toFloatOrNull()
                    if (b == null || l == null || !b.isFinite() || !l.isFinite() || l <= 0f) null
                    else b.coerceIn(0f, 1f) to l
                }
            }
        }
        set(value) {
            // 超过 32 档时淘汰最旧的、保留最新测的；take(32) 会在第 33 档起
            // 把刚测的数据直接丢掉，用户越测越看不到新读数
            val txt = value.takeLast(32).joinToString(",") { (b, l) ->
                String.format(java.util.Locale.US, "%.4f:%.5f", b, l)
            }
            sp.edit().putString(K_LUX, txt).apply()
        }

    /**
     * 手动校色标定点（用户在不同底色/亮度下调到满意时点「记录」存下来的）。
     * 每项 = (底色, 屏幕亮度, 遮罩 RGB, 不透明度)。跟主配置、旧的 ΔE 曲线分开存。
     */
    var calibSamples: List<CalibSample>
        get() = CalibSample.fromJsonArray(
            try {
                org.json.JSONArray(sp.getString(K_CALIB_SAMPLES, "[]") ?: "[]")
            } catch (t: Throwable) {
                org.json.JSONArray()
            },
        )
        set(value) = sp.edit()
            .putString(K_CALIB_SAMPLES, CalibSample.toJsonArray(value.takeLast(64)).toString())
            .apply()

    // ------------------------------------------------------------------
    // 备份 / 导入（只包含用户配置与设置，不含引导完成态等本机状态）
    // ------------------------------------------------------------------

    /** 会被导出 / 导入的键（白名单）：不把任意 SharedPreferences 键写进备份文件 */
    private val BACKUP_KEYS = listOf(
        K_PORTRAIT, K_LANDSCAPE, K_CHANNEL, K_STEP, K_TUNE_STEP, K_PRESET,
        K_HIDE_NOTIF, K_CALIB_SAMPLES, K_AUTO_SAMPLE, K_SAMPLE_INTERVAL,
        K_SAMPLE_ADAPTIVE, K_FOLLOW, K_LUX, K_WATCHDOG,
    )

    /**
     * 生成完整备份 JSON：两个方向的遮罩配置 + 全部设置项/标定点/测光记录。
     * 导出后由用户通过系统文件管理器选择保存位置。
     */
    fun exportBackupJson(): String {
        val prefs = org.json.JSONObject()
        val all = sp.all
        for (k in BACKUP_KEYS) {
            val v = all[k] ?: continue
            val o = org.json.JSONObject()
            when (v) {
                is String -> {
                    o.put("type", "string")
                    o.put("value", v)
                }
                is Int -> {
                    o.put("type", "int")
                    o.put("value", v)
                }
                is Long -> {
                    o.put("type", "long")
                    o.put("value", v)
                }
                is Float -> {
                    // 以十进制字符串保存，读回再转 Float，避免 Double 往返精度变化
                    o.put("type", "float")
                    o.put("value", v.toString())
                }
                is Boolean -> {
                    o.put("type", "bool")
                    o.put("value", v)
                }
                else -> continue
            }
            prefs.put(k, o)
        }
        val root = org.json.JSONObject()
        root.put("app", "UDCMask")
        root.put("format", 1)
        root.put("versionName", com.udcmask.app.BuildConfig.VERSION_NAME)
        root.put("exportedAt", System.currentTimeMillis())
        root.put("prefs", prefs)
        return root.toString(2)
    }

    /**
     * 导入备份。成功返回 null（数据已同步写入磁盘），失败返回给用户看的原因。
     * 先完整校验再一次性写入，坏文件不会改掉当前配置。
     */
    fun importBackupJson(text: String): String? {
        if (text.length > 4 * 1024 * 1024) return "备份文件过大"
        val root = try {
            org.json.JSONObject(text)
        } catch (t: Throwable) {
            return "不是有效的 JSON 备份文件"
        }
        if (root.optString("app") != "UDCMask") return "不是屏下遮罩的备份文件"
        val fmt = root.optInt("format", -1)
        if (fmt != 1) return "不支持的备份格式：$fmt"
        val prefs = root.optJSONObject("prefs") ?: return "备份里缺少配置内容"
        val values = HashMap<String, Any>()
        for (k in BACKUP_KEYS) {
            val o = prefs.optJSONObject(k) ?: continue
            val raw = o.opt("value")
            val v: Any = when (o.optString("type")) {
                "string" -> raw as? String ?: return "备份配置项 $k 数据损坏"
                "int" -> (raw as? Number)?.toInt() ?: return "备份配置项 $k 数据损坏"
                "long" -> (raw as? Number)?.toLong() ?: return "备份配置项 $k 数据损坏"
                "float" -> (raw as? String)?.toFloatOrNull() ?: return "备份配置项 $k 数据损坏"
                "bool" -> raw as? Boolean ?: return "备份配置项 $k 数据损坏"
                else -> continue
            }
            when (k) {
                K_CHANNEL -> {
                    val iv = v as? Int ?: return "备份中的通道设置类型错误"
                    values[k] = iv.coerceIn(0, 3)
                }
                K_SAMPLE_INTERVAL -> {
                    val iv = v as? Int ?: return "备份中的采样间隔类型错误"
                    values[k] = iv.coerceAtLeast(1)
                }
                K_STEP, K_TUNE_STEP -> {
                    val fv = v as? Float ?: return "备份中的 $k 类型错误"
                    if (!fv.isFinite()) return "备份中的 $k 数值无效"
                    values[k] = fv
                }
                K_HIDE_NOTIF, K_AUTO_SAMPLE, K_SAMPLE_ADAPTIVE, K_FOLLOW, K_WATCHDOG -> {
                    val bv = v as? Boolean ?: return "备份中的 $k 类型错误"
                    values[k] = bv
                }
                K_PRESET, K_LUX -> {
                    val sv = v as? String ?: return "备份中的 $k 类型错误"
                    values[k] = sv
                }
                K_CALIB_SAMPLES -> {
                    val sv = v as? String ?: return "备份中的标定记录类型错误"
                    try {
                        org.json.JSONArray(sv)
                        values[k] = sv
                    } catch (t: Throwable) {
                        return "备份中的标定记录损坏"
                    }
                }
                K_PORTRAIT, K_LANDSCAPE -> {
                    val sv = v as? String ?: return "备份中的遮罩配置类型错误（$k）"
                    try {
                        // 先真正解析一次 JSON，避免坏字符串被 fromJson 静默吞成默认配置
                        org.json.JSONObject(sv)
                        MaskConfig.fromJson(sv)
                        values[k] = sv
                    } catch (t: Throwable) {
                        return "备份中的遮罩配置损坏（$k）"
                    }
                }
                else -> values[k] = v
            }
        }
        if (K_PORTRAIT !in values && K_LANDSCAPE !in values) return "备份里没有任何遮罩配置"
        val e = sp.edit()
        // 覆盖式恢复：先清掉所有备份范围键，备份里没有的项回到默认值，
        // 不会把导入前残留的设置混进来（引导完成态等本机状态不在范围内，保留）
        for (k in BACKUP_KEYS) e.remove(k)
        for ((k, v) in values) {
            when (v) {
                is String -> e.putString(k, v)
                is Int -> e.putInt(k, v)
                is Long -> e.putLong(k, v)
                is Float -> e.putFloat(k, v)
                is Boolean -> e.putBoolean(k, v)
            }
        }
        return if (e.commit()) null else "写入本机配置失败"
    }

    /**
     * 彻底清空本机配置与校色数据：
     *  - SharedPreferences 全部键（横/竖屏配置、标定点、测光、通道、引导完成态等）；
     *  - filesDir 下的崩溃日志、测量标记等私有文件。
     *
     * 用户通过系统文件管理器导出到外部的备份文件属于用户自己的文件，不在此范围。
     */
    fun wipeAllLocal(): Boolean {
        val ok = try {
            sp.edit().clear().commit()
        } catch (_: Throwable) {
            false
        }
        try {
            val dir = com.udcmask.app.App.instance.filesDir
            dir.listFiles()?.forEach { f ->
                try {
                    if (f.isDirectory) f.deleteRecursively() else f.delete()
                } catch (_: Throwable) {
                }
            }
        } catch (_: Throwable) {
        }
        return ok
    }

    fun loadConfig(landscape: Boolean, currentW: Int, currentH: Int, density: Float): MaskConfig {
        val key = if (landscape) K_LANDSCAPE else K_PORTRAIT
        val raw = sp.getString(key, null)
        if (!raw.isNullOrBlank()) return MaskConfig.fromJson(raw)

        // 该方向还没有配置：从另一方向旋转推导，保证第一次转屏不会跑到屏幕外
        val otherKey = if (landscape) K_PORTRAIT else K_LANDSCAPE
        val otherRaw = sp.getString(otherKey, null)
        if (!otherRaw.isNullOrBlank()) {
            val other = MaskConfig.fromJson(otherRaw)
            // 两个方向互为转置：另一方向的 (宽,高) 恰好是当前的 (高,宽)
            val sourceW = currentH
            val sourceH = currentW
            return other.rotatedTo(!landscape, sourceW, sourceH).sanitized()
        }
        return Presets.defaultFor(currentW, currentH, density)
    }

    fun saveConfig(landscape: Boolean, cfg: MaskConfig) {
        val key = if (landscape) K_LANDSCAPE else K_PORTRAIT
        sp.edit().putString(key, cfg.toJson()).apply()
    }

    /**
     * 把指定方向存的那份配置里的 `enabled` 强制打开（返回是否真的改过）。
     *
     * 给「测量页残留」兜底用：测量页会真把 `enabled=false` 写进磁盘，
     * 如果进程被杀，下次启动要把它修回来。但配置是**分方向**存的，
     * 上次在竖屏测量、这次横屏启动时，只修当前方向会漏掉另一方向那份，
     * 用户转到那个方向才发现"遮罩没了"。
     */
    fun reenable(landscape: Boolean): Boolean {
        val key = if (landscape) K_LANDSCAPE else K_PORTRAIT
        val raw = sp.getString(key, null) ?: return false
        return try {
            val c = MaskConfig.fromJson(raw)
            if (c.enabled) return false
            sp.edit().putString(key, c.copy(enabled = true).toJson()).apply()
            true
        } catch (t: Throwable) {
            false
        }
    }
}
