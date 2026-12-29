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
    /** 当前挂起点击所属的会话代次；旧会话回调不得清除新会话的 pendingClick */
    @Volatile
    private var pendingClickGen = -1
    /** 服务是否处于已连接（已绑定无障碍）状态；解绑后残留在途任务一律不得点击 */
    @Volatile
    private var connected = false
    /** 上一次扫描耗时（扫描线程写，轮询线程读，用于慢扫描后的退避） */
    @Volatile
    private var lastScanCostMs = 0L
    /** 慢扫描后的短暂退避截止时间：给冷启动 App 的主线程留出渲染时间 */
    @Volatile
    private var nextScanNotBefore = 0L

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
        connected = true
        // 服务（重新）连接时清空上一次的前台记录：连接后第一件事如果是用户拉起/切到某个 App，
        // 也能正常触发一次“进入前台”会话（不依赖此前是否残留同包名记录）
        lastPkg = null
        session.reset()
        // 重连时必须复位点击中标记：onUnbind 会 removeCallbacksAndMessages，挂起的点击回调被清掉后
        // 没人再把它置回 false，否则重连后 pendingClick 永远为 true，服务再也不点任何控件
        pendingClick = false
        pendingClickGen = -1
        lastScanAt = 0L
        lastNoteLoggedAt = 0L
        lastScanCostMs = 0L
        nextScanNotBefore = 0L
        resetMiniAdState()
        // 无障碍已连上且总开关打开：拉起同进程的常驻前台服务，抬高优先级降低被清理概率
        if (rules.current.enabled) KeeperService.start(this)
        Logs.i("无障碍服务已连接，总开关=${rules.current.enabled}，白名单模式=${rules.current.whiteListMode}")
    }

    override fun onInterrupt() {
        // 系统要求中断反馈（例如被其它服务临时打断）：停止当前会话相关的所有在途工作，避免误点
        session.reset()
        pendingClick = false
        pendingClickGen = -1
        handler.removeCallbacks(pollRunnable)
        resetMiniAdState()
        Logs.w("无障碍服务被中断")
    }

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        if (instance === this) instance = null
        // 解绑后扫描线程里可能还有正在跑的 tryHandle，回来后不能对已切走的界面执行点击：
        // connected=false + session.reset()（代次自增）双保险，旧任务的结果全部作废
        connected = false
        session.reset()
        pendingClick = false
        pendingClickGen = -1
        resetMiniAdState()
        handler.removeCallbacksAndMessages(null)
        // 无障碍被关闭/解绑：常驻通知没有意义了，顺手停掉
        KeeperService.stop(this)
        Logs.w("无障碍服务已解绑")
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        connected = false
        session.reset()
        pendingClick = false
        pendingClickGen = -1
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
        // 桌面判定必须放在 isLaunchable 之前：第三方桌面自带 LAUNCHER 入口，若先判 isLaunchable
        // 会把它当普通 App 开 8 秒会话并扫描桌面，而不是触发“回到桌面”的重置逻辑。
        if (InstalledApps.isHome(this, pkg)) {
            if (pkg != WECHAT_PKG) cancelMiniAdProbe()
            lastPkg = null
            handler.removeCallbacks(pollRunnable)
            session.reset()
            resetPendingClick()
            Logs.i("回到桌面，前台记录已重置")
            return
        }
        // 忽略非“桌面可启动应用”的瞬态窗口（如 com.vivo.systemuiplugin、锁屏/系统插件、音量条等）：
        // 它们会短暂出现在前台，但不是真正的应用切换，不能用来开会话或触发误跳转回退；
        // 也不能因为它们取消正在进行的“小程序封面广告”探测（否则弹一次通知/音量条就会打断）。
        if (!InstalledApps.isLaunchable(this, pkg)) return
        // 排除名单 / 未启用的应用（输入法键盘、系统界面、本应用自身、用户关闭的 App）不是“真正的应用切换”：
        // 输入法键盘（如微信键盘 com.tencent.wetype）带 LAUNCHER 入口且内置排除，键盘一弹出/收起就会改写
        // lastPkg 并重置会话，切回原 App 时被当成“重新进入前台”新开 8 秒扫描窗口——这是闲鱼搜索页反复
        // 误点“35”、其他 App 打字后内容页被扫描的触发链路。这里直接忽略这类包的事件：不改 lastPkg、
        // 不重置当前会话，也不取消小程序探测。
        if (::rules.isInitialized) {
            val cur = rules.current
            if (cur.enabled && (cur.excludePackages.contains(pkg) || !rules.isEnabledFor(pkg))) {
                return
            }
        }
        // 确认切到了另一个真正的 App：正在进行的“小程序封面广告”探测立即作废
        if (pkg != WECHAT_PKG) cancelMiniAdProbe()
        val prev = lastPkg
        lastPkg = pkg
        if (!::rules.isInitialized) return
        val c = rules.current
        if (!c.enabled) {
            handler.removeCallbacks(pollRunnable)
            session.reset()
            resetPendingClick()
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
            resetPendingClick()
            return
        }

        // 3) 开启新会话：窗口时长内持续寻找跳过控件
        handler.removeCallbacks(pollRunnable)
        session.start(pkg, now, c.adWindowMs)
        nextScanNotBefore = 0L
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
            if (!rules.current.enabled) { session.reset(); resetPendingClick(); return }
            if (!session.isActive(now)) return
            // 跳过成功后保留一小段“复验期”：期间继续扫描，确认广告真的没了
            if (session.skipped && now - session.lastClickAt > VERIFY_WINDOW_MS) return
            requestScan()
            // 慢扫描后略作退避：冷启动 App 的主线程同时在忙，连续跨进程遍历会互相拖慢
            val backoff = lastScanCostMs.coerceIn(0L, MAX_POLL_BACKOFF_MS)
            handler.postDelayed(this, POLL_INTERVAL_MS + backoff)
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
        // 捕获发起时的会话代次：任务真正执行时若会话已切换/重置，直接作废
        val gen = session.generation
        try {
            scanExecutor.execute {
                try {
                    if (!connected) return@execute
                    if (session.generation != gen) return@execute
                    val pkg = session.ownerPkg ?: return@execute
                    val now = SystemClock.uptimeMillis()
                    if (now < nextScanNotBefore) return@execute
                    if (!session.isActive(now)) return@execute
                    if (session.skipped && now - session.lastClickAt > VERIFY_WINDOW_MS) return@execute
                    if (::rules.isInitialized && rules.isEnabledFor(pkg)) tryHandle(pkg, now, gen)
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

    private fun tryHandle(pkg: String, now: Long, gen: Int) {
        val c = rules.current
        if (session.generation != gen) return
        if (!session.isActive(now)) return
        if (pendingClick) return
        if (session.attempts >= c.maxAttempts) return
        if (now - session.lastClickAt < c.clickCooldownMs) return
        if (now - lastScanAt < SCAN_MIN_INTERVAL_MS) return
        lastScanAt = now

        val scanStart = SystemClock.uptimeMillis()
        val scanned = AdDetector.scan(this, pkg)
        val scanCost = SystemClock.uptimeMillis() - scanStart
        lastScanCostMs = scanCost
        // 扫描期间会话可能已被切换/重置/解绑：本次扫描结果一律作废
        if (!connected || session.generation != gen || session.ownerPkg != pkg) return
        val tNow = SystemClock.uptimeMillis()
        val hit = scanned.hit
        if (hit == null) {
            if (scanCost >= SLOW_SCAN_MS) {
                // 给目标 App 主线程留一点喘息时间，避免连续 IPC 遍历拖慢它的冷启动渲染
                nextScanNotBefore = tNow + (scanCost / 4).coerceIn(50L, MAX_SLOW_SCAN_BACKOFF_MS)
            }
            // 窗口快到头还没命中时延长一次，覆盖两类“来不及”的情况：
            //  1) 广告出现较晚（如 B 站冷启动 7~10 秒才出跳过按钮）——已看到广告痕迹/候选；
            //  2) 冷启动节点扫描很慢，8 秒窗口大半耗在跨进程遍历上（如百度网盘单次 1~3 秒）——扫描耗时明显。
            val elapsedStart = now - session.startedAt
            val nearEnd = elapsedStart >= session.windowMs - EXTEND_TRIGGER_BEFORE_END_MS
            val evidence = scanned.note.isNotEmpty() || scanCost >= SLOW_SCAN_MS
            if (nearEnd && evidence && session.extendForLateAd(tNow, LATE_AD_EXTEND_MS, LATE_AD_MAX_TOTAL_MS)) {
                val why = if (scanned.note.isNotEmpty()) "看到广告痕迹" else "节点扫描耗时较长(${scanCost}ms)"
                Logs.i("${why}，本轮会话延长至 ${session.windowMs}ms: $pkg")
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
        // 纯倒计时（无“跳过”字样）命中后不立即点：先观察数值是否真的在递减。
        // 静态数字（价格/角标/评分/计数等）不会递减，确认失败则本会话忽略该位置，
        // 防止把内容页角落的普通数字当倒计时跳过按钮（闲鱼“35”、美团“68”、建行“49”）。
        if (hit.countdownButton) {
            when (confirmCountdown(pkg, hit, tNow)) {
                COUNTDOWN_WAIT -> return
                COUNTDOWN_REJECT -> return
                else -> { /* 已确认递减，继续走点击流程 */ }
            }
        }
        // 已成功点过一次“跳过”后的复验规则：
        //  - 只有再次看到“跳过”文字按钮 / 倒计时按钮，才说明上次没点掉，撤销 skipped 允许再试；
        //  - 其它弱候选（“关闭/×”等）直接忽略——以前没有这道拦截，
        //    页面上的其它“×/关闭”会被连着点 2~3 次，这就是“没广告却连续点”的主要来源。
        if (session.skipped) {
            if (!hit.hasSkipWord && !hit.countdownButton) return
            if (session.generation != gen) return
            session.skipped = false
            Logs.i("复验: $pkg 仍存在跳过控件'${hit.text}'，继续尝试跳过")
        }
        // 明确的“跳过”文字按钮、或带广告标识的倒计时按钮才算“看到了广告”，用于误跳转回退判定；
        // 其它弱命中（关闭/×等）不写入 adSeenAt，避免假命中后用户自己切 App 也被误拉回
        if (session.generation != gen) return
        if (hit.hasSkipWord || hit.countdownButton) session.adSeenAt = tNow
        pendingClick = true
        pendingClickGen = gen
        Logs.i("命中: $pkg text='${hit.text}' score=${hit.score} (${scanned.debug}) cost=${scanCost}ms 准备点击")

        // 等一小段延迟再点击（延迟可调，0 最快）。延迟很短时命中节点就是刚拿到的，直接点，
        // 不再多扫一遍——冷启动时广告 App 的无障碍查询可能阻塞几百毫秒，复检会把点击明显推后。
        val useRescan = c.skipDelayMs > FAST_CLICK_NO_RESCAN_MS
        handler.postDelayed({ revalidateAndClick(pkg, gen, hit, useRescan) }, c.skipDelayMs)
    }

    /**
     * 纯倒计时候选的“递减确认”：同一位置、数值严格变小才算确认；
     * 观察超时仍未递减则判定为静态普通数字，记录该位置并在本会话内忽略。
     * 仅在扫描线程（tryHandle）调用，串行执行，无并发。
     */
    private fun confirmCountdown(pkg: String, hit: AdDetector.Hit, now: Long): Int {
        val cx = hit.bounds.centerX()
        val cy = hit.bounds.centerY()
        val v = hit.countdownValue
        if (v <= 0) return COUNTDOWN_REJECT
        // 本会话已判定为普通数字的位置：直接忽略，不再重复观察/刷日志
        if (session.cdRejectedCx >= 0 &&
            kotlin.math.abs(cx - session.cdRejectedCx) <= COUNTDOWN_POS_TOLERANCE_X &&
            kotlin.math.abs(cy - session.cdRejectedCy) <= COUNTDOWN_POS_TOLERANCE_Y
        ) return COUNTDOWN_REJECT
        // 首次看到候选：只记录，等下一轮扫描确认
        if (session.cdValue < 0) {
            session.cdValue = v
            session.cdCx = cx
            session.cdCy = cy
            session.cdFirstAt = now
            Logs.i("倒计时候选待确认: $pkg text='${hit.text}' value=$v")
            return COUNTDOWN_WAIT
        }
        val sameSpot = kotlin.math.abs(cx - session.cdCx) <= COUNTDOWN_POS_TOLERANCE_X &&
            kotlin.math.abs(cy - session.cdCy) <= COUNTDOWN_POS_TOLERANCE_Y
        if (!sameSpot) {
            // 换了位置：以新候选重新开始观察
            session.cdValue = v
            session.cdCx = cx
            session.cdCy = cy
            session.cdFirstAt = now
            return COUNTDOWN_WAIT
        }
        if (v < session.cdValue) {
            val from = session.cdValue
            session.cdValue = -1
            session.cdCx = -1
            session.cdCy = -1
            session.cdFirstAt = 0L
            Logs.i("倒计时确认递减: $pkg '$from' -> '$v'，准备点击")
            return COUNTDOWN_CONFIRMED
        }
        if (v > session.cdValue) {
            // 数值变大（比如倒计时被重置）：重新计时观察
            session.cdValue = v
            session.cdFirstAt = now
            return COUNTDOWN_WAIT
        }
        val waited = now - session.cdFirstAt
        if (waited >= COUNTDOWN_CONFIRM_TIMEOUT_MS) {
            session.cdRejectedCx = cx
            session.cdRejectedCy = cy
            session.cdValue = -1
            session.cdCx = -1
            session.cdCy = -1
            session.cdFirstAt = 0L
            Logs.i("倒计时未递减，判定为普通数字并忽略: $pkg text='${hit.text}' 观察${waited}ms")
            return COUNTDOWN_REJECT
        }
        return COUNTDOWN_WAIT
    }

    /** 只释放属于 [gen] 的挂起点击标记，避免旧会话回调清掉新会话的 pendingClick */
    private fun clearPending(gen: Int) {
        if (pendingClickGen == gen) {
            pendingClick = false
            pendingClickGen = -1
        }
    }

    /** 无条件清空挂起点击标记（会话被主线程重置时调用） */
    private fun resetPendingClick() {
        pendingClick = false
        pendingClickGen = -1
    }

    /** 点击前状态校验：服务仍连接、会话代次未变、仍在窗口+宽限期内、总开关/该应用仍启用 */
    private fun isClickStateValid(pkg: String, gen: Int, now: Long): Boolean {
        if (!connected) return false
        if (session.generation != gen || session.ownerPkg != pkg) return false
        if (!session.canClickAt(now, HIT_CLICK_GRACE_MS)) return false
        return rules.isEnabledFor(pkg)
    }

    /**
     * 延迟到期后的点击流程。需要复检时把重新扫描放到扫描线程执行，
     * 绝不在主线程遍历节点树（否则命中后的冷启动界面会卡主线程数百毫秒到数秒）。
     */
    private fun revalidateAndClick(pkg: String, gen: Int, hit: AdDetector.Hit, useRescan: Boolean) {
        val t = SystemClock.uptimeMillis()
        if (!isClickStateValid(pkg, gen, t)) { clearPending(gen); return }
        if (session.attempts >= rules.current.maxAttempts) { clearPending(gen); return }
        if (!useRescan) {
            finishClick(pkg, gen, hit, t)
            return
        }
        try {
            scanExecutor.execute {
                var again: AdDetector.Hit? = null
                var valid = false
                try {
                    val now2 = SystemClock.uptimeMillis()
                    if (isClickStateValid(pkg, gen, now2)) {
                        valid = true
                        again = AdDetector.scan(this, pkg).hit
                    }
                } catch (t: Throwable) {
                    Logs.w("复检异常: ${t.message}")
                }
                handler.post {
                    if (!valid) { clearPending(gen); return@post }
                    if (again == null) {
                        if (isClickStateValid(pkg, gen, SystemClock.uptimeMillis())) {
                            Logs.i("复检未命中，放弃本次点击: $pkg")
                        }
                        clearPending(gen)
                        return@post
                    }
                    finishClick(pkg, gen, again, SystemClock.uptimeMillis())
                }
            }
        } catch (t: Throwable) {
            clearPending(gen)
            Logs.w("提交复检任务失败: ${t.message}")
        }
    }

    /** 在主线程执行最终点击（节点可用性校验 + ACTION_CLICK + 坐标兜底 + 统计） */
    private fun finishClick(pkg: String, gen: Int, hit: AdDetector.Hit?, t: Long) {
        if (hit == null) { clearPending(gen); return }
        if (!isClickStateValid(pkg, gen, t)) { clearPending(gen); return }
        if (session.attempts >= rules.current.maxAttempts) { clearPending(gen); return }
        // 复检/等延迟期间可能已经点过一次跳过：仍然只允许“跳过”文字按钮 / 倒计时按钮继续
        if (session.skipped) {
            if (!hit.hasSkipWord && !hit.countdownButton) { clearPending(gen); return }
            session.skipped = false
        }
        clearPending(gen)
        session.attempts++
        session.lastClickAt = t

        val target = hit.clickableNode
        var clicked = false
        if (target != null) {
            // 等一下延迟期间页面可能已经切换/节点已失效：refresh() 是单次轻量校验，
            // 失效则放弃本次（也不做坐标盲点），避免把点击落到新页面上
            val alive = try { target.refresh() } catch (_: Throwable) { false }
            if (!alive) {
                Logs.i("目标节点已失效，放弃本次点击: $pkg")
                return
            }
            clicked = try {
                target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            } catch (_: Throwable) {
                false
            }
        }
        if (clicked) {
            onSkipClicked(pkg, hit, gesture = false)
        } else if (tap(hit.bounds.centerX(), hit.bounds.centerY())) {
            onSkipClicked(pkg, hit, gesture = true)
        } else {
            Logs.w("点击失败: $pkg text='${hit.text}'")
        }
    }

    private fun onSkipClicked(pkg: String, hit: AdDetector.Hit, gesture: Boolean) {
        session.skipped = true
        // 同一会话内的复验重试只计一次跳过，避免“点一次记多次”
        if (!session.skipRecorded) {
            session.skipRecorded = true
            StatsStore.recordSkip(this, pkg)
        }
        val how = if (gesture) "手势点击跳过" else "点击跳过"
        Logs.s("$how: $pkg text='${hit.text}' score=${hit.score} 第${session.attempts}次")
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
                    // 只消耗属于当前探测轮次的回调：旧轮次的迟到回调不得改动新一轮的状态标志
                    if (token != miniToken || !miniProbing) {
                        bmp?.recycle()
                        return
                    }
                    miniShotInFlight = false
                    val shot = bmp
                    if (shot == null) {
                        // 解码失败不等于“广告已消失”：按截图失败处理，不能走 handleMiniShot 的成功复验分支
                        onShotUnavailable(token, "截图解码为空")
                        return
                    }
                    // 位图拷贝（~8MB）与像素分析都放到扫描线程，避免在主线程制造掉帧
                    val density = resources.displayMetrics.density
                    try {
                        scanExecutor.execute {
                            val hit = try {
                                MiniAdDetector.detect(shot, density)
                            } catch (t: Throwable) {
                                Logs.w("小程序广告检测分析异常: ${t.message}")
                                null
                            } finally {
                                shot.recycle()
                            }
                            handler.post {
                                if (token != miniToken || !miniProbing) return@post
                                miniShotFailures = 0
                                handleMiniShot(token, hit)
                            }
                        }
                    } catch (t: Throwable) {
                        shot.recycle()
                        Logs.w("提交小程序广告分析任务失败: ${t.message}")
                        onShotUnavailable(token, "分析线程不可用")
                    }
                }

                override fun onFailure(errorCode: Int) {
                    // 同上：先确认回调归属于当前探测轮次，再复位状态
                    if (token != miniToken || !miniProbing) return
                    miniShotInFlight = false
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

    /** 本轮截图不可用（失败/解码为空）：重试或按上限结束，绝不当作“广告已消失” */
    private fun onShotUnavailable(token: Int, reason: String) {
        if (token != miniToken || !miniProbing) return
        miniShotFailures++
        Logs.w("小程序广告检测截图不可用：$reason (第${miniShotFailures}次)")
        if (miniShotFailures >= MINI_MAX_SHOT_FAILURES) {
            endMiniProbe(token, "截图不可用", log = true)
        } else {
            scheduleMiniProbe(token, MINI_PROBE_INTERVAL_MS)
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
        val ok = tap(hit.x, hit.y)
        // 只有手势真正派发成功才进入“等待消失复验”，派发失败时下一轮继续识别重试
        miniExpectGone = ok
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

    /** 界面上的「抓取当前节点」按钮调用：把当前所有窗口节点树写进内存日志（不落盘） */
    fun dumpActiveWindow() {
        val dump = AdDetector.dumpActiveWindow(this)
        Logs.memI("===== 当前窗口节点树 =====\n$dump\n===== 节点树结束 =====")
    }

    /**
     * 延时抓取：按按钮后用户切到目标 App 的广告页，[delayMs] 后自动把那个时刻的前台节点树写入日志。
     * （在应用内“立即抓取”只能抓到本应用自己的界面，抓广告页必须用延时抓取或 adb）
     * 遍历最多 400 个节点、每个节点若干次跨进程调用，放到扫描线程执行，避免阻塞主线程/ANR。
     */
    fun dumpAfterDelay(delayMs: Long, onDone: (() -> Unit)? = null) {
        handler.postDelayed({
            try {
                scanExecutor.execute {
                    try {
                        dumpActiveWindow()
                    } catch (t: Throwable) {
                        Logs.w("抓取节点异常: ${t.message}")
                    }
                    if (onDone != null) handler.post { onDone() }
                }
            } catch (t: Throwable) {
                Logs.w("提交抓取节点任务失败: ${t.message}")
                onDone?.invoke()
            }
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

        /** 慢扫描后的轮询退避上限 / 两次扫描之间的最短喘息时间 */
        private const val MAX_POLL_BACKOFF_MS = 200L
        private const val MAX_SLOW_SCAN_BACKOFF_MS = 200L

        /** 命中后等待延迟期间窗口刚过期的点击宽限（慢扫描把命中发现得较晚时仍能完成点击） */
        private const val HIT_CLICK_GRACE_MS = 2000L

        /** 点击跳过后的复验期：期间只对明确的“跳过”词控件做复检，不再点关闭/倒计时类弱候选 */
        private const val VERIFY_WINDOW_MS = 1500L

        // 纯倒计时递减确认：观察窗口与位置匹配容差（同一位置的数值在窗口内必须严格递减）
        private const val COUNTDOWN_CONFIRM_TIMEOUT_MS = 1400L
        private const val COUNTDOWN_POS_TOLERANCE_X = 48
        private const val COUNTDOWN_POS_TOLERANCE_Y = 24
        private const val COUNTDOWN_WAIT = 0
        private const val COUNTDOWN_REJECT = 1
        private const val COUNTDOWN_CONFIRMED = 2

        // 广告出现较晚（B 站冷启动 7~10 秒才出跳过）/ 冷启动扫描很慢（百度网盘单次 1~3 秒）：
        // 窗口结束前 2.5 秒内仍未命中且已有证据时，延长一次窗口
        private const val EXTEND_TRIGGER_BEFORE_END_MS = 2500L
        private const val LATE_AD_EXTEND_MS = 6000L
        private const val LATE_AD_MAX_TOTAL_MS = 15000L

        /** 当前已连接的服务实例；未开启无障碍时为 null */
        @Volatile
        var instance: AdSkipService? = null
    }
}
