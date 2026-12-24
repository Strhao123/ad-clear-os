package com.adskip.guard.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.adskip.guard.core.AdDetector
import com.adskip.guard.core.AdSession
import com.adskip.guard.core.InstalledApps
import com.adskip.guard.core.Logs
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
        handler.removeCallbacksAndMessages(null)
        // 无障碍被关闭/解绑：常驻通知没有意义了，顺手停掉
        KeeperService.stop(this)
        Logs.w("无障碍服务已解绑")
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        handler.removeCallbacksAndMessages(null)
        scanExecutor.shutdownNow()
        super.onDestroy()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        val pkg = event.packageName?.toString() ?: return
        when (event.eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> {
                val cls = event.className?.toString()?.substringAfterLast('.') ?: ""
                // 只按“包名变化”判断真正的前台切换。
                // （v0.1.12~0.1.14 曾在同包名静默 2.5s 后把窗口变化当成“重新进入前台”重开会话，
                //   实测微信等 App 内部切页面——设置、聊天、图片查看——都会命中，等于在正常页面开 8s 扫描窗口，
                //   是“没广告却乱点”的主要来源之一，已移除。）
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
        // 忽略非“桌面可启动应用”的瞬态窗口（如 com.vivo.systemuiplugin、锁屏/系统插件）：
        // 它们会短暂出现在前台，但不是真正的应用切换，不能用来开会话或触发误跳转回退
        if (!InstalledApps.isLaunchable(this, pkg)) {
            return
        }
        val prev = lastPkg
        lastPkg = pkg
        if (!::rules.isInitialized) return
        val c = rules.current
        if (!c.enabled) {
            handler.removeCallbacks(pollRunnable)
            session.reset()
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
        //  - 只有再次看到带“跳过”词的控件，才说明上次没点掉，撤销 skipped 允许再试；
        //  - 不带“跳过”词的候选（“关闭/×/倒计时数字”）直接忽略——以前没有这道拦截，
        //    页面上的其它“×/关闭”会被连着点 2~3 次，这就是“没广告却连续点”的主要来源。
        if (session.skipped) {
            if (!hit.hasSkipWord) return
            session.skipped = false
            Logs.i("复验: $pkg 仍存在跳过控件'${hit.text}'，继续尝试跳过")
        }
        // 只有明确的“跳过”控件才算“看到了广告”，用于误跳转回退判定；
        // 以前任意命中（关闭/数字）都会写入 adSeenAt，假命中后用户自己切 App 也可能被误拉回
        if (hit.hasSkipWord) session.adSeenAt = SystemClock.uptimeMillis()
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
            // 复检/等延迟期间可能已经点过一次跳过：仍然只允许“跳过”词候选继续
            if (session.skipped) {
                if (!again.hasSkipWord) return@postDelayed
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
        private const val NOTE_LOG_INTERVAL_MS = 1000L
        private const val POLL_INTERVAL_MS = 100L
        private const val POLL_START_DELAY_MS = 40L
        private const val FAST_CLICK_NO_RESCAN_MS = 100L
        private const val SLOW_SCAN_MS = 300L

        /** 点击跳过后的复验期：期间只对明确的“跳过”词控件做复检，不再点关闭/倒计时类弱候选 */
        private const val VERIFY_WINDOW_MS = 1500L

        /** 当前已连接的服务实例；未开启无障碍时为 null */
        @Volatile
        var instance: AdSkipService? = null
    }
}
