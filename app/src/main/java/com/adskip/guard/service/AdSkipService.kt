package com.adskip.guard.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityService.TakeScreenshotCallback
import android.accessibilityservice.GestureDescription
import android.graphics.Bitmap
import android.graphics.Path
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.adskip.guard.core.AdDetector
import com.adskip.guard.core.AdSession
import com.adskip.guard.core.InstalledApps
import com.adskip.guard.core.Logs
import com.adskip.guard.core.MiniAdDetector
import com.adskip.guard.core.RuleStore
import com.adskip.guard.core.StatsStore
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 开屏广告跳过服务。
 *
 * 事件路由：
 *  - TYPE_WINDOW_STATE_CHANGED：判断“谁进入了前台”→ 维护会话、处理误跳转回退、开启新会话
 *  - TYPE_WINDOW_CONTENT_CHANGED：当前会话属于该包名时，尝试识别并点击跳过控件
 */
class AdSkipService : AccessibilityService() {

    private val handler = Handler(Looper.getMainLooper())
    private lateinit var rules: RuleStore
    private val session = AdSession()

    private var lastPkg: String? = null
    private var lastScanAt = 0L
    private var lastNoteLoggedAt = 0L
    @Volatile
    private var pendingClick = false

    // ---- 微信小程序封面广告（截屏识别）状态 ----
    /** 探测轮次令牌：每次开始 / 结束都自增，用来作废上一轮还在路上的截图回调 */
    private var miniToken = 0
    private var miniProbing = false
    private var miniStartedAt = 0L
    private var miniTaps = 0
    private var miniLastTapAt = 0L
    private var miniLastTriggerAt = 0L
    /** 已点击“跳过”，等复验确认广告消失 */
    private var miniExpectGone = false
    private var miniShotInFlight = false
    private var miniShotFailures = 0

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        rules = RuleStore.get(this)
        // 服务（重新）连接时清空上一次的前台记录：连接后第一件事如果是用户拉起/切到某个 App，
        // 也能正常触发一次“进入前台”会话（不依赖此前是否残留同包名记录）
        lastPkg = null
        session.reset()
        // 重连时必须复位点击中标记：onUnbind 会 removeCallbacksAndMessages，挂起的点击回调被清掉后
        // 没人再把它置回 false，否则重连后 pendingClick 永远为 true，服务再也不点任何控件
        pendingClick = false
        lastScanAt = 0L
        lastNoteLoggedAt = 0L
        resetMiniAdState()
        // 无障碍已连上且总开关打开：拉起同进程的常驻前台服务，抬高优先级降低被清理概率
        if (rules.current.enabled) KeeperService.start(this)
        Logs.i("无障碍服务已连接，总开关=${rules.current.enabled}，白名单模式=${rules.current.whiteListMode}")
    }

    override fun onInterrupt() {
        Logs.w("无障碍服务被中断")
    }

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        if (instance === this) instance = null
        pendingClick = false
        resetMiniAdState()
        handler.removeCallbacksAndMessages(null)
        // 无障碍被关闭/解绑：常驻通知没有意义了，顺手停掉
        KeeperService.stop(this)
        Logs.w("无障碍服务已解绑")
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        resetMiniAdState()
        handler.removeCallbacksAndMessages(null)
        scanExecutor.shutdownNow()
        super.onDestroy()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        val pkg = event.packageName?.toString() ?: return
        when (event.eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> {
                val fullCls = event.className?.toString() ?: ""
                val cls = fullCls.substringAfterLast('.')
                // 微信不会把小程序界面暴露给无障碍节点树，封面广告只能靠“进入小程序页面”这个事件
                // 触发截屏识别（见 MiniAdProbe 部分），这里单独路由，不影响普通 App 的开屏会话。
                if (pkg == WECHAT_PKG) {
                    if (isMiniProgramActivity(fullCls)) {
                        onMiniProgramEntered(fullCls)
                    } else if (fullCls.startsWith("com.tencent.mm.")) {
                        cancelMiniAdProbe()
                    }
                }
                if (pkg != lastPkg) onForegroundChanged(pkg, cls)
            }

            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> {
                if (!::rules.isInitialized) return
                val now = SystemClock.uptimeMillis()
                if (session.ownerPkg == pkg && session.isActive(now)) {
                    // 不在事件回调里直接扫节点树：广告页动画/视频会高频刷 CONTENT_CHANGED，
                    // 每来一个事件就同步扫一遍会把主线程占满，反而让点击延后。
                    // 这里只投递一个去重的扫描任务，由主线程队列按顺序执行。
                    requestScan()
                }
            }

            else -> {}
        }
    }

    // ---------------------------------------------------------------------
    // 前台变化：误跳转回退 + 新会话
    // ---------------------------------------------------------------------

    private fun onForegroundChanged(pkg: String, cls: String) {
        val now = SystemClock.uptimeMillis()
        // 切到别的 App 时，正在进行的“小程序封面广告”探测立即作废
        if (pkg != WECHAT_PKG) cancelMiniAdProbe()
        // 忽略非“桌面可启动应用”的瞬态窗口（如 com.vivo.systemuiplugin、锁屏/系统插件）：
        // 它们会短暂出现在前台，但不是真正的应用切换，不能用来开会话或触发误跳转回退
        if (!InstalledApps.isLaunchable(this, pkg)) {
            // 系统桌面（默认 HOME）是“离开当前 App”的明确信号：桌面一般没有 LAUNCHER 入口、isLaunchable
            // 判断不到，之前这里直接 return 会让 lastPkg 停留在上一个 App，导致“回桌面 → 再点开同一个 App”
            // 永远不触发新一轮会话（B 站 / 百度地图等“有时候跳过失效”的根因之一）。
            if (InstalledApps.isHome(this, pkg)) {
                lastPkg = null
                handler.removeCallbacks(pollRunnable)
                session.reset()
                Logs.i("回到桌面，前台记录已重置")
            }
            return
        }
        val prev = lastPkg
        lastPkg = pkg
        if (!::rules.isInitialized) return
        val c = rules.current
        if (!c.enabled) {
            handler.removeCallbacks(pollRunnable)
            session.reset()
            cancelMiniAdProbe()
            // 总开关已关：常驻通知也没有存在意义，顺手收掉
            KeeperService.stop(this)
            return
        }

        // 1) 误跳转回退：刚从“看到过广告的 App”跳到另一个非系统 App，且发生在观察窗口内
        val owner = session.ownerPkg
        if (c.jumpGuardEnabled &&
            prev != null && prev == owner && owner != pkg &&
            session.adSeenAt > 0L &&
            now - session.adSeenAt <= c.jumpGuardWindowMs &&
            !session.rolledBack &&
            !session.skipped &&
            !c.excludePackages.contains(pkg)
        ) {
            session.rolledBack = true
            val ok = performGlobalAction(GLOBAL_ACTION_BACK)
            Logs.w("疑似广告误跳转: $owner -> $pkg，已执行返回(ok=$ok)")
            // 执行返回后系统会切回 owner，把 lastPkg 预先归位，避免 owner 再次进入时被当作新会话
            lastPkg = owner
            return
        }

        // 2) 不可处理的应用：关闭会话
        if (c.excludePackages.contains(pkg) || !rules.isEnabledFor(pkg)) {
            handler.removeCallbacks(pollRunnable)
            session.reset()
            return
        }

        // 3) 开启新会话：窗口时长内持续寻找跳过控件
        handler.removeCallbacks(pollRunnable)
        session.start(pkg, now, c.adWindowMs)
        Logs.i("进入前台: $pkg / $cls，会话 ${c.adWindowMs}ms")

        // 轮询兜底 + 快速响应：会话窗口内每 POLL_INTERVAL_MS 主动扫描一次节点树，
        // 不依赖系统是否及时下发 CONTENT_CHANGED（实测部分 App 的广告节点就绪后没有内容变化事件，
        // 只等事件会把跳过推迟 1~3 秒）。CONTENT_CHANGED 仍然作为即时快路径保留。
        handler.postDelayed(pollRunnable, POLL_START_DELAY_MS)
    }

    /** 会话窗口内的轮询扫描：窗口过期 / 已成功跳过且过了复验期 / 会话切换时自动停止 */
    private val pollRunnable = object : Runnable {
        override fun run() {
            val pkg = session.ownerPkg ?: return
            val now = SystemClock.uptimeMillis()
            if (!rules.current.enabled) { session.reset(); return }
            if (!session.isActive(now)) return
            // 跳过成功后保留一小段“复验期”：期间继续扫描，确认广告真的没了
            if (session.skipped && now - session.lastClickAt > VERIFY_WINDOW_MS) return
            requestScan()
            handler.postDelayed(this, POLL_INTERVAL_MS)
        }
    }

    /** 扫描线程：节点遍历涉及大量跨进程调用（getChild），目标 App 冷启动繁忙时会阻塞数秒，
     *  放到独立线程，主线程不被卡住，命中后点击能立刻派发 */
    private val scanExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "adskip-scan").apply { isDaemon = true }
    }
    private val scanQueued = AtomicBoolean(false)

    /** 去重的扫描任务：已有任务在排队/执行时不再重复投递（由扫描线程执行）。
     *  scanQueued 必须在任务结束时才复位：之前在任务开头复位，单线程被慢扫描（网盘冷启动可达 3~4s）占用时，
     *  poll 每 100ms 都会再投递一个任务，队列会堆几十个并连续补跑。 */
    private fun requestScan() {
        if (!scanQueued.compareAndSet(false, true)) return
        try {
            scanExecutor.execute {
                try {
                    val pkg = session.ownerPkg ?: return@execute
                    val now = SystemClock.uptimeMillis()
                    if (!session.isActive(now)) return@execute
                    if (session.skipped && now - session.lastClickAt > VERIFY_WINDOW_MS) return@execute
                    if (::rules.isInitialized && rules.isEnabledFor(pkg)) tryHandle(pkg, now)
                } catch (t: Throwable) {
                    Logs.w("扫描异常: ${t.message}")
                } finally {
                    scanQueued.set(false)
                }
            }
        } catch (t: Throwable) {
            scanQueued.set(false)
            Logs.w("提交扫描任务失败: ${t.message}")
        }
    }

    // ---------------------------------------------------------------------
    // 识别 → 延迟 → 点击（带冷却、尝试上限）
    // ---------------------------------------------------------------------

    private fun tryHandle(pkg: String, now: Long) {
        val c = rules.current
        if (!session.isActive(now)) return
        if (pendingClick) return
        if (session.attempts >= c.maxAttempts) return
        if (now - session.lastClickAt < c.clickCooldownMs) return
        if (now - lastScanAt < SCAN_MIN_INTERVAL_MS) return
        lastScanAt = now

        val scanStart = SystemClock.uptimeMillis()
        val scanned = AdDetector.scan(this, pkg)
        val scanCost = SystemClock.uptimeMillis() - scanStart
        val hit = scanned.hit
        if (hit == null) {
            // 广告出现较晚的 App（如 B 站冷启动 7~10 秒才出跳过按钮）：
            // 开屏前几秒已经看到广告痕迹（广告标识/候选）但本轮窗口快到头时，把窗口延长一次
            if (scanned.note.isNotEmpty() &&
                now - session.startedAt <= LATE_AD_EVIDENCE_WINDOW_MS &&
                session.extendForLateAd(now, LATE_AD_EXTEND_MS, LATE_AD_MAX_TOTAL_MS)
            ) {
                Logs.i("看到广告痕迹，本轮会话延长至 ${session.windowMs}ms: $pkg")
            }
            // 没命中时把扫描概况（取到几个窗口/多少节点/耗时）与最像跳过按钮的候选写进日志，便于适配调试（限频避免刷屏）
            val logNow = SystemClock.uptimeMillis()
            if (logNow - lastNoteLoggedAt >= NOTE_LOG_INTERVAL_MS) {
                lastNoteLoggedAt = logNow
                val extra = if (scanned.note.isEmpty()) "" else " | ${scanned.note}"
                val slow = if (scanCost >= SLOW_SCAN_MS) " [慢扫描${scanCost}ms]" else ""
                Logs.i("探测: $pkg ${scanned.debug} cost=${scanCost}ms$slow$extra")
            }
            return
        }
        // 已成功点过一次“跳过”后的复验规则：
        //  - 只有再次看到“跳过”文字按钮 / 倒计时按钮，才说明上次没点掉，撤销 skipped 允许再试；
        //  - 其它弱候选（“关闭/×”等）直接忽略——以前没有这道拦截，
        //    页面上的其它“×/关闭”会被连着点 2~3 次，这就是“没广告却连续点”的主要来源。
        if (session.skipped) {
            if (!hit.hasSkipWord && !hit.countdownButton) return
            session.skipped = false
            Logs.i("复验: $pkg 仍存在跳过控件'${hit.text}'，继续尝试跳过")
        }
        // 明确的“跳过”文字按钮、或带广告标识的倒计时按钮才算“看到了广告”，用于误跳转回退判定；
        // 其它弱命中（关闭/×等）不写入 adSeenAt，避免假命中后用户自己切 App 也被误拉回
        if (hit.hasSkipWord || hit.countdownButton) session.adSeenAt = SystemClock.uptimeMillis()
        pendingClick = true
        Logs.i("命中: $pkg text='${hit.text}' score=${hit.score} (${scanned.debug}) cost=${scanCost}ms 准备点击")

        // 等一小段延迟再点击（延迟可调，0 最快）。延迟很短时命中节点就是刚拿到的，直接点，
        // 不再多扫一遍——冷启动时广告 App 的无障碍查询可能阻塞几百毫秒，复检会把点击明显推后。
        val useRescan = c.skipDelayMs > FAST_CLICK_NO_RESCAN_MS
        handler.postDelayed({
            pendingClick = false
            val t = SystemClock.uptimeMillis()
            if (session.ownerPkg != pkg || !session.isActive(t)) return@postDelayed
            // 延迟点击期间用户可能刚刚关掉总开关 / 停用该应用：以点击那一刻的最新配置为准
            if (!rules.isEnabledFor(pkg)) return@postDelayed
            if (session.attempts >= rules.current.maxAttempts) return@postDelayed

            val again = if (useRescan) {
                val rescanned = AdDetector.scan(this, pkg).hit
                if (rescanned == null) {
                    Logs.i("复检未命中，放弃本次点击: $pkg")
                    return@postDelayed
                }
                rescanned
            } else {
                hit
            }
            // 复检/等延迟期间可能已经点过一次跳过：仍然只允许“跳过”文字按钮 / 倒计时按钮继续
            if (session.skipped) {
                if (!again.hasSkipWord && !again.countdownButton) return@postDelayed
                session.skipped = false
            }
            session.attempts++
            session.lastClickAt = t

            val target = again.clickableNode
            val clicked = target != null && target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            if (clicked) {
                session.skipped = true
                StatsStore.recordSkip(this, pkg)
                Logs.s("点击跳过: $pkg text='${again.text}' score=${again.score} 第${session.attempts}次")
            } else if (tap(again.bounds.centerX(), again.bounds.centerY())) {
                session.skipped = true
                StatsStore.recordSkip(this, pkg)
                Logs.s("手势点击跳过: $pkg text='${again.text}' score=${again.score} 第${session.attempts}次")
            } else {
                Logs.w("点击失败: $pkg text='${again.text}'")
            }
        }, c.skipDelayMs)
    }

    // =====================================================================
    // 微信小程序封面广告（进入小程序时的启动广告）
    //
    // 微信不向无障碍服务暴露小程序页面的控件节点（节点树为空壳），所以无法像普通 App 那样
    // 遍历节点找“跳过”。这里改为：监听到“进入小程序页面”的事件后，在几秒内连续用
    // AccessibilityService.takeScreenshot 截屏（仅内存分析、不保存、不上传），
    // 由 MiniAdDetector 识别顶部固定的「广告 ⌄ 跳过 N秒」操作条，命中后按坐标模拟点击“跳过”。
    // =====================================================================

    private fun isMiniProgramActivity(fullCls: String): Boolean {
        return fullCls.startsWith("com.tencent.mm.plugin.appbrand.ui.AppBrandUI") ||
            fullCls.startsWith("com.tencent.mm.plugin.appbrand.launching.AppBrandLaunchProxyUI")
    }

    private fun resetMiniAdState() {
        miniToken++
        miniProbing = false
        miniExpectGone = false
        miniShotInFlight = false
        miniTaps = 0
        miniShotFailures = 0
    }

    /** 进入/切换微信页面时调用：小程序页面开启探测，其它微信页面则取消探测 */
    private fun onMiniProgramEntered(fullCls: String) {
        if (!::rules.isInitialized) return
        val c = rules.current
        if (!c.enabled || !c.miniProgramAdEnabled || !rules.isEnabledFor(WECHAT_PKG)) return
        // takeScreenshot 需要 Android 11（API 30）及以上
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        if (miniProbing) return
        val now = SystemClock.uptimeMillis()
        if (now - miniLastTriggerAt < MINI_RETRIGGER_COOLDOWN_MS) return
        miniLastTriggerAt = now
        miniToken++
        val token = miniToken
        miniProbing = true
        miniStartedAt = now
        miniTaps = 0
        miniLastTapAt = 0L
        miniExpectGone = false
        miniShotInFlight = false
        miniShotFailures = 0
        Logs.i("进入小程序: ${fullCls.substringAfterLast('.')}，检测启动广告")
        scheduleMiniProbe(token, MINI_FIRST_PROBE_MS)
    }

    /** 不再处于小程序页面 / 切走 App / 关闭开关时，结束本轮探测（静默作废在途回调） */
    private fun cancelMiniAdProbe() {
        if (!miniProbing && !miniExpectGone && !miniShotInFlight) return
        miniToken++
        miniProbing = false
        miniExpectGone = false
        miniShotInFlight = false
    }

    private fun endMiniProbe(token: Int, reason: String, log: Boolean = false) {
        if (token != miniToken) return
        miniProbing = false
        miniExpectGone = false
        miniShotInFlight = false
        miniToken++
        if (log) Logs.i("小程序启动广告检测结束: $reason")
    }

    private fun scheduleMiniProbe(token: Int, delayMs: Long) {
        if (token != miniToken || !miniProbing) return
        handler.postDelayed({ runMiniProbe(token) }, delayMs)
    }

    private fun runMiniProbe(token: Int) {
        if (token != miniToken || !miniProbing) return
        val c = rules.current
        if (!c.enabled || !c.miniProgramAdEnabled || !rules.isEnabledFor(WECHAT_PKG)) {
            endMiniProbe(token, "开关已关闭")
            return
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            endMiniProbe(token, "系统版本不支持")
            return
        }
        val now = SystemClock.uptimeMillis()
        // 已点击后多给一点时间做“广告消失”复验
        val limit = MINI_PROBE_WINDOW_MS + if (miniExpectGone) MINI_VERIFY_DELAY_MS * 2 else 0L
        if (now - miniStartedAt > limit) {
            endMiniProbe(token, "窗口结束")
            return
        }
        if (miniShotInFlight) return
        miniShotInFlight = true
        try {
            takeScreenshot(Display.DEFAULT_DISPLAY, mainExecutor, object : TakeScreenshotCallback {
                override fun onSuccess(result: ScreenshotResult) {
                    var bmp: Bitmap? = null
                    try {
                        val hb = result.hardwareBuffer
                        try {
                            val hw = Bitmap.wrapHardwareBuffer(hb, result.colorSpace)
                            // copy 成软件位图后再关闭 HardwareBuffer，避免像素访问时 buffer 已释放
                            bmp = hw?.copy(Bitmap.Config.ARGB_8888, false)
                        } finally {
                            try {
                                hb.close()
                            } catch (_: Exception) {
                            }
                        }
                    } catch (t: Throwable) {
                        Logs.w("小程序广告检测截图解码异常: ${t.message}")
                    }
                    miniShotInFlight = false
                    if (token != miniToken || !miniProbing) {
                        bmp?.recycle()
                        return
                    }
                    val d = resources.displayMetrics.density
                    val hit = try {
                        if (bmp != null) MiniAdDetector.detect(bmp, d) else null
                    } catch (t: Throwable) {
                        Logs.w("小程序广告检测分析异常: ${t.message}")
                        null
                    }
                    bmp?.recycle()
                    miniShotFailures = 0
                    handleMiniShot(token, hit)
                }

                override fun onFailure(errorCode: Int) {
                    miniShotInFlight = false
                    if (token != miniToken || !miniProbing) return
                    // code=3（ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT）只是距上次截图太近，
                    // 多等一会儿再试即可，不算致命失败
                    if (errorCode == 3) {
                        scheduleMiniProbe(token, MINI_PROBE_INTERVAL_MS + 320L)
                        return
                    }
                    miniShotFailures++
                    Logs.w("小程序广告检测截图失败 code=$errorCode (第${miniShotFailures}次)")
                    if (miniShotFailures >= MINI_MAX_SHOT_FAILURES) {
                        endMiniProbe(token, "截图不可用", log = true)
                    } else {
                        scheduleMiniProbe(token, MINI_PROBE_INTERVAL_MS)
                    }
                }
            })
        } catch (t: Throwable) {
            miniShotInFlight = false
            Logs.w("小程序广告检测发起截图异常: ${t.message}")
            endMiniProbe(token, "截图异常")
        }
    }

    private fun handleMiniShot(token: Int, hit: MiniAdDetector.Hit?) {
        if (token != miniToken || !miniProbing) return
        val now = SystemClock.uptimeMillis()
        if (hit == null) {
            if (miniExpectGone) {
                // 点击之后再看已经识别不到操作条：说明广告已经被跳过
                miniProbing = false
                miniExpectGone = false
                miniToken++
                StatsStore.recordSkip(this, WECHAT_PKG)
                Logs.s("跳过小程序启动广告: 微信 点击'跳过'成功 (${now - miniStartedAt}ms)")
                return
            }
            if (now - miniStartedAt >= MINI_PROBE_WINDOW_MS) {
                endMiniProbe(token, "未发现广告")
                return
            }
            scheduleMiniProbe(token, MINI_PROBE_INTERVAL_MS)
            return
        }
        // 看到封面广告操作条
        // 操作条刚淡入时点它大概率不响应（同类工具的经验：过早点击首次跳不过），
        // 所以探测开始后的前 1.4 秒只识别不点击，确认稳定存在后再点。
        if (now - miniStartedAt < MINI_MIN_TAP_DELAY_MS) {
            scheduleMiniProbe(token, MINI_PROBE_INTERVAL_MS)
            return
        }
        if (miniTaps >= MINI_MAX_TAPS) {
            endMiniProbe(token, "广告仍在（已达尝试上限）", log = true)
            return
        }
        if (now - miniLastTapAt < MINI_TAP_COOLDOWN_MS) {
            scheduleMiniProbe(token, MINI_PROBE_INTERVAL_MS)
            return
        }
        miniTaps++
        miniLastTapAt = now
        miniExpectGone = true
        val ok = tap(hit.x, hit.y)
        Logs.i("检测到小程序启动广告: 点击跳过(${hit.x},${hit.y}) 第${miniTaps}次 ok=$ok")
        scheduleMiniProbe(token, MINI_VERIFY_DELAY_MS)
    }

    /** 手势点击兜底：用于自身不可点击、又没有合适可点击祖先的文本节点 */
    private fun tap(x: Int, y: Int): Boolean {
        return try {
            val path = Path()
            path.moveTo(x.toFloat(), y.toFloat())
            val gesture = GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(path, 0L, 60L))
                .build()
            dispatchGesture(gesture, null, null)
        } catch (e: Exception) {
            Logs.w("dispatchGesture 异常: ${e.message}")
            false
        }
    }

    /** 界面上的「抓取当前节点」按钮调用：把当前所有窗口节点树写进日志 */
    fun dumpActiveWindow() {
        val dump = AdDetector.dumpActiveWindow(this)
        Logs.i("===== 当前窗口节点树 =====\n$dump\n===== 节点树结束 =====")
    }

    /**
     * 延时抓取：按按钮后用户切到目标 App 的广告页，[delayMs] 后自动把那个时刻的前台节点树写入日志。
     * （在应用内“立即抓取”只能抓到本应用自己的界面，抓广告页必须用延时抓取或 adb）
     */
    fun dumpAfterDelay(delayMs: Long, onDone: (() -> Unit)? = null) {
        handler.postDelayed({
            dumpActiveWindow()
            onDone?.invoke()
        }, delayMs)
    }

    companion object {
        private const val SCAN_MIN_INTERVAL_MS = 100L

        /** 微信包名 */
        private const val WECHAT_PKG = "com.tencent.mm"

        // 小程序封面广告探测节奏：进入小程序页面后 3.6 秒内反复截屏识别
        private const val MINI_FIRST_PROBE_MS = 180L
        private const val MINI_PROBE_INTERVAL_MS = 420L
        private const val MINI_VERIFY_DELAY_MS = 420L
        private const val MINI_PROBE_WINDOW_MS = 3600L
        private const val MINI_MIN_TAP_DELAY_MS = 1400L
        private const val MINI_TAP_COOLDOWN_MS = 400L
        private const val MINI_RETRIGGER_COOLDOWN_MS = 5000L
        private const val MINI_MAX_TAPS = 3
        private const val MINI_MAX_SHOT_FAILURES = 2
        private const val NOTE_LOG_INTERVAL_MS = 1000L
        private const val POLL_INTERVAL_MS = 100L
        private const val POLL_START_DELAY_MS = 40L
        private const val FAST_CLICK_NO_RESCAN_MS = 100L
        private const val SLOW_SCAN_MS = 300L

        /** 点击跳过后的复验期：期间只对明确的“跳过”词控件做复检，不再点关闭/倒计时类弱候选 */
        private const val VERIFY_WINDOW_MS = 1500L

        // 广告出现较晚的 App（如 B 站冷启动）：进入后 7.5s 内看到广告痕迹但本轮快到期时，延长一次窗口
        private const val LATE_AD_EVIDENCE_WINDOW_MS = 7500L
        private const val LATE_AD_EXTEND_MS = 6000L
        private const val LATE_AD_MAX_TOTAL_MS = 15000L

        /** 当前已连接的服务实例；未开启无障碍时为 null */
        @Volatile
        var instance: AdSkipService? = null
    }
}
