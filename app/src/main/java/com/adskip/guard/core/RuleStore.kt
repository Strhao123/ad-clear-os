package com.adskip.guard.core

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject

/** 一次“会话”的时长与重试参数 */
data class SkipConfig(
    val enabled: Boolean = true,
    /** true：只有 overrides[pkg] == true 的 App 生效；false：除 overrides[pkg] == false 外全部生效 */
    val whiteListMode: Boolean = false,
    /** 识别到跳过控件后，等待多久再点击（给广告页留出稳定时间） */
    val skipDelayMs: Long = 80L,
    /** 两次点击尝试之间的最小间隔 */
    val clickCooldownMs: Long = 900L,
    /** 单次启动最多尝试点击次数 */
    val maxAttempts: Int = 3,
    /** 应用进入前台后，持续寻找开屏广告的时间窗口 */
    val adWindowMs: Long = 8000L,
    /** 误跳转回退开关 */
    val jumpGuardEnabled: Boolean = true,
    /** 看到广告后多久之内发生的跨应用跳转视为“疑似误跳转” */
    val jumpGuardWindowMs: Long = 3000L,
    /** 微信小程序封面广告（进入小程序时的启动广告）跳过开关 */
    val miniProgramAdEnabled: Boolean = true,
    /** 按包名的显式开关 */
    val overrides: Map<String, Boolean> = emptyMap(),
    /** 永不处理的包名（桌面、输入法、系统界面等） */
    val excludePackages: Set<String> = emptySet(),
    /** 用户自定义的额外跳过关键词 */
    val extraKeywords: List<String> = emptyList()
)

/**
 * 配置读写：整体序列化成一个 JSON 存在 SharedPreferences，避免字段零散。
 * 服务侧通过 [current] 读取内存缓存，写入时同步刷新。
 */
class RuleStore private constructor(context: Context) {

    private val appContext: Context = context.applicationContext
    private val prefs: SharedPreferences =
        appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    @Volatile
    private var config: SkipConfig = load()

    private val listener =
        SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == KEY_CONFIG || key == null) {
                synchronized(this@RuleStore) { config = load() }
            }
        }

    init {
        prefs.registerOnSharedPreferenceChangeListener(listener)
    }

    val current: SkipConfig get() = config

    /** 总开关 + 排除名单 + 按包名覆盖后的最终结果 */
    fun isEnabledFor(pkg: String): Boolean {
        val c = config
        if (!c.enabled) return false
        if (c.excludePackages.contains(pkg)) return false
        return c.overrides[pkg] ?: !c.whiteListMode
    }

    fun setGlobalEnabled(v: Boolean) = update { it.copy(enabled = v) }

    fun setWhiteListMode(v: Boolean) = update { it.copy(whiteListMode = v) }

    fun setOverride(pkg: String, enabled: Boolean) =
        update { it.copy(overrides = it.overrides + (pkg to enabled)) }

    /** 批量设置一组应用的开关（一次写盘） */
    fun setOverrides(pkgs: Collection<String>, enabled: Boolean) {
        if (pkgs.isEmpty()) return
        val patch = pkgs.associateWith { enabled }
        update { it.copy(overrides = it.overrides + patch) }
    }

    fun setJumpGuard(enabled: Boolean) = update { it.copy(jumpGuardEnabled = enabled) }

    fun setMiniProgramAd(enabled: Boolean) = update { it.copy(miniProgramAdEnabled = enabled) }

    fun setTiming(delayMs: Long, maxAttempts: Int) = update {
        it.copy(
            skipDelayMs = delayMs.coerceIn(0L, 3000L),
            maxAttempts = maxAttempts.coerceIn(1, 8),
            // 基准窗口固定 8s；只有把延迟调得很大时才相应加长，调回小延迟时窗口能收回（旧实现只增不减）
            adWindowMs = maxOf(BASE_AD_WINDOW_MS, delayMs + 4000L)
        )
    }

    @Synchronized
    private fun update(transform: (SkipConfig) -> SkipConfig) {
        val next = transform(config)
        config = next
        prefs.edit().putString(KEY_CONFIG, encode(next)).apply()
    }

    private fun load(): SkipConfig {
        val raw = prefs.getString(KEY_CONFIG, null) ?: return SkipConfig(excludePackages = defaultExcludes())
        return try {
            decode(JSONObject(raw))
        } catch (e: Exception) {
            Logs.w("配置解析失败，回退默认配置: ${e.message}")
            SkipConfig(excludePackages = defaultExcludes())
        }
    }

    private fun defaultExcludes(): Set<String> = buildSet {
        add(appContext.packageName)
        addAll(SYSTEM_EXCLUDES)
    }

    private fun encode(c: SkipConfig): String {
        val o = JSONObject()
        o.put("enabled", c.enabled)
        o.put("whiteListMode", c.whiteListMode)
        o.put("skipDelayMs", c.skipDelayMs)
        o.put("clickCooldownMs", c.clickCooldownMs)
        o.put("maxAttempts", c.maxAttempts)
        o.put("adWindowMs", c.adWindowMs)
        o.put("jumpGuardEnabled", c.jumpGuardEnabled)
        o.put("jumpGuardWindowMs", c.jumpGuardWindowMs)
        o.put("miniProgramAd", c.miniProgramAdEnabled)
        val ov = JSONObject()
        for ((k, v) in c.overrides) ov.put(k, v)
        o.put("overrides", ov)
        o.put("excludePackages", JSONArray(c.excludePackages.toList()))
        o.put("extraKeywords", JSONArray(c.extraKeywords))
        return o.toString()
    }

    private fun decode(o: JSONObject): SkipConfig {
        val ov = o.optJSONObject("overrides") ?: JSONObject()
        val overrides = HashMap<String, Boolean>()
        val ovKeys = ov.keys()
        while (ovKeys.hasNext()) {
            val k = ovKeys.next()
            overrides[k] = ov.optBoolean(k, true)
        }
        val excludes = HashSet<String>()
        val exArr = o.optJSONArray("excludePackages")
        if (exArr != null) {
            for (i in 0 until exArr.length()) excludes.add(exArr.optString(i))
        } else {
            excludes.addAll(defaultExcludes())
        }
        // 自身包名与内置系统排除名单永远生效（避免已保存的旧配置漏掉新版本新增的排除项）
        excludes.add(appContext.packageName)
        excludes.addAll(defaultExcludes())
        val keywords = ArrayList<String>()
        val kwArr = o.optJSONArray("extraKeywords")
        if (kwArr != null) {
            for (i in 0 until kwArr.length()) {
                val s = kwArr.optString(i).trim()
                if (s.isNotEmpty()) keywords.add(s)
            }
        }
        return SkipConfig(
            enabled = o.optBoolean("enabled", true),
            whiteListMode = o.optBoolean("whiteListMode", false),
            // 存档值同样做范围约束（与 setTiming 一致），避免被改过的 prefs 注入负延迟/超大窗口
            skipDelayMs = o.optLong("skipDelayMs", 80L).coerceIn(0L, 3000L),
            clickCooldownMs = o.optLong("clickCooldownMs", 900L).coerceIn(100L, 10_000L),
            maxAttempts = o.optInt("maxAttempts", 3).coerceIn(1, 8),
            adWindowMs = o.optLong("adWindowMs", 8000L).coerceIn(2000L, 20_000L),
            jumpGuardEnabled = o.optBoolean("jumpGuardEnabled", true),
            jumpGuardWindowMs = o.optLong("jumpGuardWindowMs", 3000L).coerceIn(500L, 10_000L),
            miniProgramAdEnabled = o.optBoolean("miniProgramAd", true),
            overrides = overrides,
            excludePackages = excludes,
            extraKeywords = keywords
        )
    }

    companion object {
        private const val PREFS = "adskip_rules"
        private const val BASE_AD_WINDOW_MS = 8000L
        private const val KEY_CONFIG = "config_json"

        /** 常见桌面 / 系统界面 / 输入法 / 设置，以及本应用自身 */
        private val SYSTEM_EXCLUDES = listOf(
            "com.android.systemui",
            "com.android.settings",
            "com.android.launcher",
            "com.android.launcher3",
            "com.android.launcher2",
            "com.miui.home",
            "com.miui.securitycenter",
            "com.huawei.android.launcher",
            "com.hihonor.android.launcher",
            "com.oppo.launcher",
            "com.coloros.launcher",
            "com.vivo.launcher",
            "com.bbk.launcher2",
            "com.sec.android.app.launcher",
            "com.android.inputmethod.latin",
            "com.sohu.inputmethod.sogou",
            "com.baidu.input",
            "com.iflytek.inputmethod",
            "com.tencent.wetype",
            "com.google.android.inputmethod.latin",
            "com.android.permissioncontroller",
            "com.android.providers.settings",
            "com.android.phone",
            "com.android.dialer",
            "com.android.contacts",
            "com.android.incallui",
            "com.android.keyguard",
            "com.miui.aod",
            "com.android.camera",
            // vivo / iQOO 系统插件
            "com.vivo.systemuiplugin",
            "com.vivo.hiboard",
            "com.vivo.livewallpaper.cover",
            "com.vivo.vhome",
            "com.vivo.vhomeguide",
            "com.vivo.findphone",
            "com.vivo.sosapp"
        )

        @Volatile
        private var instance: RuleStore? = null

        fun get(context: Context): RuleStore {
            return instance ?: synchronized(this) {
                instance ?: RuleStore(context).also { instance = it }
            }
        }
    }
}
