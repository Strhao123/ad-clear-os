package com.adskip.guard.ui

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.app.Activity
import android.content.ComponentName
import android.content.Intent
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.os.Bundle
import android.provider.Settings
import android.text.Editable
import android.text.SpannableString
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextUtils
import android.text.TextWatcher
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.view.View
import android.view.animation.AccelerateDecelerateInterpolator
import android.view.animation.LinearInterpolator
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import com.adskip.guard.R
import com.adskip.guard.core.InstalledApp
import com.adskip.guard.core.InstalledApps
import com.adskip.guard.core.Logs
import com.adskip.guard.core.RuleStore
import com.adskip.guard.core.StatsStore
import com.adskip.guard.service.AdSkipService
import com.adskip.guard.service.KeeperService
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : Activity() {

    private lateinit var rules: RuleStore

    // 首页
    private lateinit var tvDot: View
    private lateinit var tvStatus: TextView
    private lateinit var tvStatusSub: TextView
    private lateinit var ivBrand: ImageView
    private lateinit var btnOpenSettings: Button
    private lateinit var btnGoEnable: Button
    private lateinit var tvStatTotal: TextView
    private lateinit var tvStatToday: TextView
    private lateinit var tvStatApps: TextView
    private lateinit var tvLastSkip: TextView
    private lateinit var swMaster: Switch
    private lateinit var swWhiteList: Switch
    private lateinit var swJumpGuard: Switch
    private lateinit var swMiniAd: Switch
    private lateinit var etDelay: EditText
    private lateinit var etAttempts: EditText
    private lateinit var btnPresetFast: View
    private lateinit var btnPresetNormal: View
    private lateinit var btnPresetSafe: View
    private lateinit var btnSave: Button

    // 应用
    private lateinit var tvAppSummary: TextView
    private lateinit var btnBatch: Button
    private lateinit var etSearch: EditText
    private lateinit var btnFilterAll: View
    private lateinit var btnFilterEnabled: View
    private lateinit var btnFilterDisabled: View
    private lateinit var tvCountAll: TextView
    private lateinit var tvCountEnabled: TextView
    private lateinit var tvCountDisabled: TextView
    private lateinit var lvApps: ListView
    private lateinit var batchBar: LinearLayout
    private lateinit var cbSelectAll: CheckBox
    private lateinit var tvSelected: TextView
    private lateinit var btnBatchEnable: Button
    private lateinit var btnBatchDisable: Button

    // 日志
    private lateinit var btnLogRefresh: Button
    private lateinit var btnLogDump: Button
    private lateinit var btnLogShare: Button
    private lateinit var btnLogClear: Button
    private lateinit var tvLog: TextView

    // 页面与底部导航
    private lateinit var pageHome: View
    private lateinit var pageApps: View
    private lateinit var pageLogs: View
    private lateinit var tabHome: View
    private lateinit var tabApps: View
    private lateinit var tabLogs: View
    private lateinit var ivTabHome: ImageView
    private lateinit var ivTabApps: ImageView
    private lateinit var ivTabLogs: ImageView
    private lateinit var tvTabHome: TextView
    private lateinit var tvTabApps: TextView
    private lateinit var tvTabLogs: TextView

    private lateinit var adapter: AppListAdapter
    private var appsCache: List<InstalledApp> = emptyList()
    private var visibleApps: List<InstalledApp> = emptyList()
    private var searchQuery: String = ""
    private var filterMode: Int = FILTER_ALL
    private var batchMode: Boolean = false
    private var currentTab: Int = TAB_HOME
    private val selected = HashSet<String>()

    /** 程序化刷新开关状态时临时屏蔽监听，避免回写配置 */
    private var binding = false
    /** 通知权限：每个 Activity 实例最多主动请求一次，避免“拒绝 → 回调 → 再请求”的自循环 */
    private var notifPermissionRequested = false
    private var updatingBatchUi = false
    private var appsLoading = false

    /** 品牌标状态动效：当前已呈现的开关状态；null 表示尚未初始化 */
    private var brandActive: Boolean? = null
    private var brandStateAnim: ValueAnimator? = null
    private var brandPulseAnim: ValueAnimator? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        rules = RuleStore.get(this)

        tvDot = findViewById(R.id.tvDot)
        tvStatus = findViewById(R.id.tvStatus)
        tvStatusSub = findViewById(R.id.tvStatusSub)
        ivBrand = findViewById(R.id.ivBrand)
        btnOpenSettings = findViewById(R.id.btnOpenSettings)
        btnGoEnable = findViewById(R.id.btnGoEnable)
        tvStatTotal = findViewById(R.id.tvStatTotal)
        tvStatToday = findViewById(R.id.tvStatToday)
        tvStatApps = findViewById(R.id.tvStatApps)
        tvLastSkip = findViewById(R.id.tvLastSkip)
        swMaster = findViewById(R.id.swMaster)
        swWhiteList = findViewById(R.id.swWhiteList)
        swJumpGuard = findViewById(R.id.swJumpGuard)
        swMiniAd = findViewById(R.id.swMiniAd)
        etDelay = findViewById(R.id.etDelay)
        etAttempts = findViewById(R.id.etAttempts)
        btnPresetFast = findViewById(R.id.btnPresetFast)
        btnPresetNormal = findViewById(R.id.btnPresetNormal)
        btnPresetSafe = findViewById(R.id.btnPresetSafe)
        btnSave = findViewById(R.id.btnSave)

        tvAppSummary = findViewById(R.id.tvAppSummary)
        btnBatch = findViewById(R.id.btnBatch)
        etSearch = findViewById(R.id.etSearch)
        btnFilterAll = findViewById(R.id.btnFilterAll)
        btnFilterEnabled = findViewById(R.id.btnFilterEnabled)
        btnFilterDisabled = findViewById(R.id.btnFilterDisabled)
        tvCountAll = findViewById(R.id.tvCountAll)
        tvCountEnabled = findViewById(R.id.tvCountEnabled)
        tvCountDisabled = findViewById(R.id.tvCountDisabled)
        lvApps = findViewById(R.id.lvApps)
        batchBar = findViewById(R.id.batchBar)
        cbSelectAll = findViewById(R.id.cbSelectAll)
        tvSelected = findViewById(R.id.tvSelected)
        btnBatchEnable = findViewById(R.id.btnBatchEnable)
        btnBatchDisable = findViewById(R.id.btnBatchDisable)

        btnLogRefresh = findViewById(R.id.btnLogRefresh)
        btnLogDump = findViewById(R.id.btnLogDump)
        btnLogShare = findViewById(R.id.btnLogShare)
        btnLogClear = findViewById(R.id.btnLogClear)
        tvLog = findViewById(R.id.tvLog)

        pageHome = findViewById(R.id.pageHome)
        pageApps = findViewById(R.id.pageApps)
        pageLogs = findViewById(R.id.pageLogs)
        tabHome = findViewById(R.id.tabHome)
        tabApps = findViewById(R.id.tabApps)
        tabLogs = findViewById(R.id.tabLogs)
        ivTabHome = findViewById(R.id.ivTabHome)
        ivTabApps = findViewById(R.id.ivTabApps)
        ivTabLogs = findViewById(R.id.ivTabLogs)
        tvTabHome = findViewById(R.id.tvTabHome)
        tvTabApps = findViewById(R.id.tvTabApps)
        tvTabLogs = findViewById(R.id.tvTabLogs)

        // ---------------- 首页 ----------------
        btnOpenSettings.setOnClickListener { openAccessibilitySettings() }
        btnGoEnable.setOnClickListener { openAccessibilitySettings() }
        swMaster.setOnCheckedChangeListener { _, checked ->
            if (!binding) {
                rules.setGlobalEnabled(checked)
                // 总开关是“程序运行与否”的唯一手动入口：立即反映到状态区、常驻通知与作用范围
                refreshStatus()
                syncKeeper()
                if (checked) ensureNotifPermission()
                applyMasterGate()
                refreshVisibleApps()
            }
        }
        swWhiteList.setOnCheckedChangeListener { _, checked ->
            if (!binding && rules.current.enabled) {
                rules.setWhiteListMode(checked)
                refreshApps(false)
                refreshStatus()
            }
        }
        swJumpGuard.setOnCheckedChangeListener { _, checked ->
            if (!binding && rules.current.enabled) rules.setJumpGuard(checked)
        }
        swMiniAd.setOnCheckedChangeListener { _, checked ->
            if (!binding && rules.current.enabled) rules.setMiniProgramAd(checked)
        }
        btnSave.setOnClickListener { saveTiming() }
        btnPresetFast.setOnClickListener { applyPreset(0L) }
        btnPresetNormal.setOnClickListener { applyPreset(40L) }
        btnPresetSafe.setOnClickListener { applyPreset(200L) }

        // ---------------- 应用 ----------------
        adapter = AppListAdapter(
            context = this,
            excluded = rules.current.excludePackages,
            isEnabled = { pkg -> rules.isEnabledFor(pkg) },
            batchMode = { batchMode },
            isSelected = { pkg -> selected.contains(pkg) }
        )
        lvApps.adapter = adapter
        lvApps.setOnItemClickListener { _, _, position, _ ->
            val app = visibleApps.getOrNull(position) ?: return@setOnItemClickListener
            val excluded = rules.current.excludePackages.contains(app.packageName)
            if (excluded) {
                Toast.makeText(this, "${app.label} 是系统应用，已固定排除", Toast.LENGTH_SHORT).show()
                return@setOnItemClickListener
            }
            if (batchMode) {
                if (!selected.remove(app.packageName)) selected.add(app.packageName)
                adapter.notifyDataSetChanged()
                updateBatchBar()
            } else {
                val next = !rules.isEnabledFor(app.packageName)
                rules.setOverride(app.packageName, next)
                adapter.notifyDataSetChanged()
                updateAppSummary()
            }
        }

        btnBatch.setOnClickListener { setBatchMode(!batchMode) }

        etSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                searchQuery = s?.toString().orEmpty()
                refreshVisibleApps()
            }
        })

        btnFilterAll.setOnClickListener { setFilter(FILTER_ALL) }
        btnFilterEnabled.setOnClickListener { setFilter(FILTER_ENABLED) }
        btnFilterDisabled.setOnClickListener { setFilter(FILTER_DISABLED) }

        cbSelectAll.setOnCheckedChangeListener { _, checked ->
            if (updatingBatchUi) return@setOnCheckedChangeListener
            val selectable = visibleApps.filter { !rules.current.excludePackages.contains(it.packageName) }
            if (checked) {
                for (a in selectable) selected.add(a.packageName)
            } else {
                for (a in selectable) selected.remove(a.packageName)
            }
            adapter.notifyDataSetChanged()
            updateBatchBar()
        }

        btnBatchEnable.setOnClickListener { applyBatch(true) }
        btnBatchDisable.setOnClickListener { applyBatch(false) }

        // ---------------- 日志 ----------------
        btnLogRefresh.setOnClickListener { refreshLog() }
        btnLogShare.setOnClickListener { shareLog() }
        btnLogClear.setOnClickListener {
            Logs.clear()
            refreshLog()
        }
        btnLogDump.setOnClickListener {
            val svc = AdSkipService.instance
            if (svc == null) {
                Toast.makeText(this, "无障碍服务未连接，无法抓取节点", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this, "请立刻切到目标 App 的开屏广告页，4 秒后自动抓取节点树", Toast.LENGTH_SHORT).show()
                svc.dumpAfterDelay(4000L)
            }
        }

        // ---------------- 底部导航 ----------------
        tabHome.setOnClickListener { switchTab(TAB_HOME) }
        tabApps.setOnClickListener { switchTab(TAB_APPS) }
        tabLogs.setOnClickListener { switchTab(TAB_LOGS) }

        filterMode = FILTER_ALL
        updateFilterSelection()
        bindConfig()
        // 应用列表改为后台线程枚举，避免主线程 queryIntentActivities/getApplicationLabel 拖慢启动
        refreshApps(true)
        switchTab(TAB_HOME)
    }

    override fun onResume() {
        super.onResume()
        bindConfig()
        refreshHome()
        if (currentTab == TAB_APPS) refreshVisibleApps()
        if (currentTab == TAB_LOGS) refreshLog()
        syncKeeper()
        ensureNotifPermission()
    }

    override fun onPause() {
        super.onPause()
        // 页面不可见时停掉呼吸，回到页面由 refreshStatus 自动续上
        cancelBrandAnims()
    }

    /**
     * 保活联动：无障碍开着就拉起常驻前台服务，关掉就停止。
     * 放在 onResume 是为了覆盖“用户在系统设置里开关无障碍后切回本页”以及后台启动受限的场景。
     */
    private fun syncKeeper() {
        // 只有「无障碍已开启」且「总开关打开」才挂常驻前台服务；任一条不满足就收掉通知
        if (isAccessibilityEnabled() && rules.current.enabled) {
            KeeperService.start(this)
            KeeperService.ping(this)
        } else {
            KeeperService.stop(this)
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_NOTIF) {
            val granted = grantResults.isNotEmpty() &&
                grantResults[0] == android.content.pm.PackageManager.PERMISSION_GRANTED
            if (granted) {
                Logs.i("通知权限已授予")
            } else {
                Logs.w("通知权限被拒绝：常驻通知不会显示，可到系统设置里手动开启")
            }
            // 这里只同步服务状态，绝不再触发权限请求：否则拒绝/自动拒绝时会形成
            // onRequestPermissionsResult → requestPermissions → 回调 的死循环
            syncKeeper()
        }
    }

    /**
     * Android 13+ 不授权 POST_NOTIFICATIONS 时，前台服务照跑但通知不会出现在通知栏
     * （只会在系统「任务管理器」里可见），看起来就像“没有通知”。
     * 每个 Activity 实例最多主动请求一次；被拒绝后不再自动重试（避免无限弹窗/回调循环），
     * 用户可到系统设置里手动开启，下次打开应用会再提示一次。
     */
    private fun ensureNotifPermission() {
        if (android.os.Build.VERSION.SDK_INT < 33) return
        val granted = checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
        if (granted) return
        if (notifPermissionRequested) return
        notifPermissionRequested = true
        Toast.makeText(this, "还没允许通知：常驻守护通知不会显示", Toast.LENGTH_LONG).show()
        Logs.w("通知权限未授予（POST_NOTIFICATIONS），前台服务通知不会显示")
        try {
            requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIF)
        } catch (e: Exception) {
            Logs.w("请求通知权限失败：${e.message}")
        }
    }

    // =====================================================================
    // 导航
    // =====================================================================

    private fun switchTab(tab: Int) {
        val index = tab
        currentTab = index
        pageHome.visibility = if (index == TAB_HOME) View.VISIBLE else View.GONE
        pageApps.visibility = if (index == TAB_APPS) View.VISIBLE else View.GONE
        pageLogs.visibility = if (index == TAB_LOGS) View.VISIBLE else View.GONE
        setTabState(tabHome, ivTabHome, tvTabHome, index == TAB_HOME)
        setTabState(tabApps, ivTabApps, tvTabApps, index == TAB_APPS)
        setTabState(tabLogs, ivTabLogs, tvTabLogs, index == TAB_LOGS)
        when (index) {
            TAB_HOME -> refreshHome()
            TAB_APPS -> refreshApps(false)
            TAB_LOGS -> refreshLog()
        }
    }

    private fun setTabState(tab: View, icon: ImageView, label: TextView, on: Boolean) {
        tab.isSelected = on
        icon.isSelected = on
        label.isSelected = on
    }

    // =====================================================================
    // 首页
    // =====================================================================

    private fun updatePresetSelection(delay: Long) {
        btnPresetFast.isSelected = delay == 0L
        btnPresetNormal.isSelected = delay == 40L
        btnPresetSafe.isSelected = delay == 200L
    }

    private fun bindConfig() {
        binding = true
        val c = rules.current
        swMaster.isChecked = c.enabled
        swWhiteList.isChecked = c.whiteListMode
        swJumpGuard.isChecked = c.jumpGuardEnabled
        swMiniAd.isChecked = c.miniProgramAdEnabled
        etDelay.setText(c.skipDelayMs.toString())
        etAttempts.setText(c.maxAttempts.toString())
        updatePresetSelection(c.skipDelayMs)
        binding = false
        applyMasterGate()
    }

    /**
     * 主从联动：只有「启用守护」打开时，下面的功能开关与识别节奏设置才可操作；
     * 总开关关闭时统一置灰禁用（保留已保存的值，重新启用守护后恢复可编辑）。
     */
    private fun applyMasterGate() {
        val on = rules.current.enabled
        val dim = if (on) 1f else 0.4f
        swWhiteList.isEnabled = on
        swJumpGuard.isEnabled = on
        swMiniAd.isEnabled = on
        (swWhiteList.parent as? View)?.alpha = dim
        (swJumpGuard.parent as? View)?.alpha = dim
        (swMiniAd.parent as? View)?.alpha = dim
        btnPresetFast.isEnabled = on
        btnPresetNormal.isEnabled = on
        btnPresetSafe.isEnabled = on
        etDelay.isEnabled = on
        etAttempts.isEnabled = on
        btnSave.isEnabled = on
        // 整个识别节奏卡片一起置灰（父容器是 btnSave 所在的卡片 LinearLayout）
        (btnSave.parent as? View)?.alpha = dim
    }

    private fun saveTiming() {
        if (!rules.current.enabled) return
        val delay = etDelay.text.toString().trim().toLongOrNull() ?: 80L
        val attempts = etAttempts.text.toString().trim().toIntOrNull() ?: 3
        rules.setTiming(delay, attempts)
        bindConfig()
        Toast.makeText(this, "已保存：延迟 ${delay.coerceIn(0L, 3000L)}ms，最多尝试 ${attempts.coerceIn(1, 8)} 次", Toast.LENGTH_SHORT).show()
    }

    /** 一键套用速度预设，立即生效（不需要再点保存） */
    private fun applyPreset(delayMs: Long) {
        etDelay.setText(delayMs.toString())
        saveTiming()
    }

    private fun refreshHome() {
        refreshStatus()
        val snap = StatsStore.read(this)
        tvStatTotal.text = snap.total.toString()
        tvStatToday.text = snap.today.toString()
        val enabled = appsCache.count { rules.isEnabledFor(it.packageName) }
        setStatAppsText(enabled, appsCache.size)
        val lastPkg = snap.lastPkg
        if (snap.lastAt > 0L && !lastPkg.isNullOrEmpty()) {
            val label = appsCache.firstOrNull { it.packageName == lastPkg }?.label ?: lastPkg
            val time = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(snap.lastAt))
            tvLastSkip.text = "最近跳过：$label · $time"
            tvLastSkip.visibility = View.VISIBLE
        } else {
            tvLastSkip.visibility = View.GONE
        }
    }

    /** 统计带第三列：大号主数字 + 小号弱化的「/ 总数」 */
    private fun setStatAppsText(enabled: Int, total: Int) {
        val head = enabled.toString()
        val sp = SpannableString("$head / $total")
        val start = head.length
        sp.setSpan(RelativeSizeSpan(0.52f), start, sp.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        sp.setSpan(ForegroundColorSpan(getColor(R.color.muted)), start, sp.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        tvStatApps.text = sp
    }

    private fun openAccessibilitySettings() {
        try {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        } catch (e: Exception) {
            Toast.makeText(this, "无法打开无障碍设置，请手动前往系统设置", Toast.LENGTH_SHORT).show()
        }
    }

    private fun refreshStatus() {
        val on = isAccessibilityEnabled()
        val master = rules.current.enabled
        // “真正在守护”= 无障碍已开启 且 首页总开关打开；只开无障碍但总开关关掉时显示“已暂停”
        val active = on && master
        val connecting = active && AdSkipService.instance == null
        tvDot.setBackgroundResource(if (active) R.drawable.bg_dot_on else R.drawable.bg_dot_off)
        tvStatus.text = when {
            !on -> "未开启"
            !master -> "已暂停"
            connecting -> "连接中"
            else -> "守护中"
        }
        tvStatus.setTextColor(getColor(if (active) R.color.ink else R.color.secondary))
        // 副标题只补充主状态没说到的信息：已暂停时不再重复解释，直接隐藏
        tvStatusSub.visibility = if (on && !master) View.GONE else View.VISIBLE
        tvStatusSub.text = when {
            !on -> "开启后自动跳过开屏广告"
            !master -> ""
            connecting -> "正在连接无障碍服务…"
            rules.current.whiteListMode -> "白名单模式 · 仅勾选的应用生效"
            else -> "全部应用 · 开屏广告自动跳过"
        }
        // 开启态：左下角安静的设置入口；未开启态：首屏唯一主行动
        btnOpenSettings.visibility = if (on) View.VISIBLE else View.GONE
        btnGoEnable.visibility = if (on) View.GONE else View.VISIBLE
        // 品牌标：状态变化时播放切换过渡（原色弹性放大 / 灰阶内收淡化），守护中持续轻微呼吸
        if (brandActive != active) {
            val first = brandActive == null
            brandActive = active
            animateBrand(active, animate = !first)
        } else if (brandStateAnim == null && active && brandPulseAnim?.isRunning != true) {
            startBrandPulse()
        } else if (brandStateAnim == null && !active && brandPulseAnim == null) {
            applyBrandFrame(0f, 0.5f, 1f)
        }
    }

    // =====================================================================
    // 品牌标状态动效
    // =====================================================================

    /** 统一落笔：饱和度 1=原色 / 0=灰阶，alpha 与缩放同帧生效 */
    private fun applyBrandFrame(saturation: Float, alpha: Float, scale: Float) {
        ivBrand.alpha = alpha
        ivBrand.scaleX = scale
        ivBrand.scaleY = scale
        ivBrand.colorFilter = if (saturation >= 0.995f) {
            null
        } else {
            ColorMatrixColorFilter(ColorMatrix().apply { setSaturation(saturation.coerceIn(0f, 1f)) })
        }
    }

    private fun cancelBrandAnims() {
        brandStateAnim?.let { brandStateAnim = null; it.cancel() }
        brandPulseAnim?.let { brandPulseAnim = null; it.cancel() }
    }

    /**
     * 状态切换动效：
     *  - 开启：灰阶淡化态弹回原色（easeOutBack 轻微过冲），结束后进入呼吸循环；
     *  - 关闭：原色内收并淡化为灰阶，停掉呼吸。
     */
    private fun animateBrand(active: Boolean, animate: Boolean) {
        cancelBrandAnims()
        if (!animate) {
            applyBrandFrame(if (active) 1f else 0f, if (active) 1f else 0.5f, 1f)
            if (active) startBrandPulse()
            return
        }
        val startSat = if (active) 0f else 1f
        val endSat = if (active) 1f else 0f
        val startAlpha = if (active) 0.5f else 1f
        val endAlpha = if (active) 1f else 0.5f
        val anim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = if (active) 460L else 240L
            interpolator = LinearInterpolator()
            addUpdateListener { va ->
                val t = va.animatedValue as Float
                val f = 1f - (1f - t) * (1f - t)   // 颜色/透明度：减速淡入淡出
                val scale = if (active) {
                    // easeOutBack：弹回时带一点过冲
                    val c1 = 2.2f
                    val c3 = c1 + 1f
                    val x = t - 1f
                    val back = 1f + c3 * x * x * x + c1 * x * x
                    0.82f + (1f - 0.82f) * back
                } else {
                    1f - 0.10f * f
                }
                applyBrandFrame(startSat + (endSat - startSat) * f, startAlpha + (endAlpha - startAlpha) * f, scale)
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    if (brandStateAnim !== animation) return
                    brandStateAnim = null
                    if (brandActive == true) startBrandPulse() else applyBrandFrame(0f, 0.5f, 1f)
                }
            })
        }
        brandStateAnim = anim
        anim.start()
    }

    /** 守护中呼吸：约 2 秒一个来回的轻微缩放与明暗浮动 */
    private fun startBrandPulse() {
        brandPulseAnim?.let { brandPulseAnim = null; it.cancel() }
        val anim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 1900L
            repeatCount = ValueAnimator.INFINITE
            repeatMode = ValueAnimator.REVERSE
            interpolator = AccelerateDecelerateInterpolator()
            addUpdateListener { va ->
                val f = va.animatedValue as Float
                applyBrandFrame(1f, 1f - 0.05f * f, 1f + 0.03f * f)
            }
        }
        brandPulseAnim = anim
        anim.start()
    }

    private fun isAccessibilityEnabled(): Boolean {
        val expected = ComponentName(this, AdSkipService::class.java)
        val enabled = try {
            Settings.Secure.getString(contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
        } catch (e: Exception) {
            null
        } ?: return false
        val splitter = TextUtils.SimpleStringSplitter(':')
        splitter.setString(enabled)
        while (splitter.hasNext()) {
            val cn = ComponentName.unflattenFromString(splitter.next())
            if (cn != null && cn == expected) return true
        }
        return false
    }

    // =====================================================================
    // 应用列表 & 批量管理
    // =====================================================================

    private fun refreshApps(reload: Boolean) {
        if ((reload || appsCache.isEmpty()) && !appsLoading) {
            loadAppsAsync()
            return
        }
        refreshVisibleApps()
    }

    /** 后台线程枚举可启动应用（queryIntentActivities + getApplicationLabel 走 Binder，别放主线程） */
    private fun loadAppsAsync() {
        appsLoading = true
        Thread {
            val list = try {
                InstalledApps.load(this)
            } catch (t: Throwable) {
                Logs.w("加载应用列表失败: ${t.message}")
                emptyList()
            }
            runOnUiThread {
                appsLoading = false
                appsCache = list
                refreshVisibleApps()
                if (currentTab == TAB_HOME) refreshHome()
            }
        }.start()
    }

    private fun setFilter(mode: Int) {
        if (filterMode == mode) return
        filterMode = mode
        updateFilterSelection()
        refreshVisibleApps()
    }

    private fun updateFilterSelection() {
        btnFilterAll.isSelected = filterMode == FILTER_ALL
        btnFilterEnabled.isSelected = filterMode == FILTER_ENABLED
        btnFilterDisabled.isSelected = filterMode == FILTER_DISABLED
    }

    private fun refreshVisibleApps() {
        val c = rules.current
        val q = searchQuery.trim().lowercase()
        val list = appsCache.filter { app ->
            val matchQ = q.isEmpty() || app.label.lowercase().contains(q) || app.packageName.lowercase().contains(q)
            if (!matchQ) return@filter false
            when (filterMode) {
                FILTER_ENABLED -> rules.isEnabledFor(app.packageName)
                FILTER_DISABLED -> !rules.isEnabledFor(app.packageName) && !c.excludePackages.contains(app.packageName)
                else -> true
            }
        }
        visibleApps = list
        selected.retainAll(list.map { it.packageName }.toSet())
        adapter.submit(list)
        updateAppSummary()
        updateBatchBar()
    }

    private fun updateAppSummary() {
        val enabled = appsCache.count { rules.isEnabledFor(it.packageName) }
        val total = appsCache.size
        val disabled = appsCache.count {
            !rules.isEnabledFor(it.packageName) && !rules.current.excludePackages.contains(it.packageName)
        }
        val mode = if (rules.current.whiteListMode) "白名单模式" else "全部生效"
        tvAppSummary.text = "$mode · 已启用 $enabled / $total"
        tvCountAll.text = total.toString()
        tvCountEnabled.text = enabled.toString()
        tvCountDisabled.text = disabled.toString()
        if (currentTab == TAB_HOME) {
            setStatAppsText(enabled, total)
        }
    }

    private fun setBatchMode(on: Boolean) {
        if (batchMode == on) return
        batchMode = on
        if (!on) selected.clear()
        btnBatch.text = if (on) "完成" else "批量管理"
        adapter.notifyDataSetChanged()
        updateBatchBar()
    }

    private fun updateBatchBar() {
        if (!batchMode) {
            batchBar.visibility = View.GONE
            return
        }
        batchBar.visibility = View.VISIBLE
        val selectable = visibleApps.filter { !rules.current.excludePackages.contains(it.packageName) }
        val selCount = selectable.count { selected.contains(it.packageName) }
        tvSelected.text = "已选 $selCount 个 / 可选 ${selectable.size} 个"
        updatingBatchUi = true
        cbSelectAll.isChecked = selectable.isNotEmpty() && selCount == selectable.size
        cbSelectAll.isEnabled = selectable.isNotEmpty()
        updatingBatchUi = false
        val canAct = selCount > 0
        btnBatchEnable.isEnabled = canAct
        btnBatchDisable.isEnabled = canAct
        btnBatchEnable.alpha = if (canAct) 1f else 0.4f
        btnBatchDisable.alpha = if (canAct) 1f else 0.4f
    }

    private fun applyBatch(enable: Boolean) {
        val c = rules.current
        val targets = selected.filter { !c.excludePackages.contains(it) }
        if (targets.isEmpty()) {
            Toast.makeText(this, "请先勾选应用", Toast.LENGTH_SHORT).show()
            return
        }
        rules.setOverrides(targets, enable)
        val n = targets.size
        Toast.makeText(this, if (enable) "已启用 $n 个应用" else "已停用 $n 个应用", Toast.LENGTH_SHORT).show()
        setBatchMode(false)
        refreshVisibleApps()
    }

    // =====================================================================
    // 日志
    // =====================================================================

    private fun refreshLog() {
        // 只取尾部展示：日志缓冲理论可达数百万字符，整份塞进 Spannable/TextView 会卡主线程并抬高内存峰值
        val t = Logs.tailText(LOG_VIEW_MAX_CHARS)
        if (t.isEmpty()) {
            tvLog.text = "（暂无日志）"
            return
        }
        // 终端着色：时间为弱灰，OK 用松烟绿，W 用琥珀，其余级别退为灰
        val sb = SpannableStringBuilder(t)
        val cTime = getColor(R.color.log_dim)
        val cOk = getColor(R.color.term_jade)
        val cWarn = 0xFFD8A55E.toInt()
        val cInfo = 0xFF8A9088.toInt()
        var start = 0
        while (start < t.length) {
            var end = t.indexOf('\n', start)
            if (end < 0) end = t.length
            // 行首格式固定为 "HH:mm:ss.SSS [LVL]"，仅对匹配行着色
            if (end - start >= 15 && t[start + 13] == '[') {
                val close = t.indexOf(']', start + 14)
                if (close in (start + 14) until end) {
                    val lvl = t.substring(start + 14, close)
                    sb.setSpan(ForegroundColorSpan(cTime), start, start + 12, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    val color = when (lvl) {
                        "OK" -> cOk
                        "W" -> cWarn
                        else -> cInfo
                    }
                    sb.setSpan(ForegroundColorSpan(color), start + 13, close + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
            }
            start = end + 1
        }
        tvLog.text = sb
    }

    /** 把当前内存日志作为文本分享出去（发到微信/邮件/备忘录等），方便反馈调试 */
    private fun shareLog() {
        var text = Logs.text()
        if (text.isEmpty()) {
            Toast.makeText(this, "暂无日志可分享", Toast.LENGTH_SHORT).show()
            return
        }
        // Intent 文本走 Binder（~1MB 上限）：超长会被系统拒绝（TransactionTooLargeException），截断后分享
        if (text.length > MAX_SHARE_CHARS) {
            text = "（日志过长，仅保留最近部分）\n" + text.takeLast(MAX_SHARE_CHARS)
        }
        try {
            val send = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_SUBJECT, "AdSkipGuard 日志")
                putExtra(Intent.EXTRA_TEXT, text)
            }
            startActivity(Intent.createChooser(send, "分享日志"))
        } catch (e: Exception) {
            Toast.makeText(this, "分享失败，可长按日志文本手动复制", Toast.LENGTH_SHORT).show()
        }
    }

    companion object {
        private const val TAB_HOME = 0
        private const val TAB_APPS = 1
        private const val TAB_LOGS = 2

        private const val FILTER_ALL = 0
        private const val FILTER_ENABLED = 1

        private const val REQ_NOTIF = 1001
        private const val FILTER_DISABLED = 2

        /** 日志页最多展示尾部字符数 */
        private const val LOG_VIEW_MAX_CHARS = 64_000
        /** 分享日志最多携带字符数（UTF-16 约 400KB，低于 Binder ~1MB 事务上限） */
        private const val MAX_SHARE_CHARS = 200_000
    }
}
