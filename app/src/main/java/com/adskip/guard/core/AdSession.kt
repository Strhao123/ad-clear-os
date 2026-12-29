package com.adskip.guard.core

/**
 * 单次“应用进入前台”的会话状态。
 * 一轮会话 = 某个包名进入前台后 [windowMs] 毫秒内时间窗口，期间持续寻找跳过控件。
 *
 * 并发说明：状态会被主线程（start/reset/点击回调）与扫描线程（只读快照 + 少量写入）访问。
 * 为避免旧会话的异步结果污染新会话，会话带一个单调递增的 [generation] 代次令牌：
 * 所有异步任务（扫描、延迟点击、复检）在启动时捕获当时的 generation，回来时若不一致直接作废。
 * 字段各自 @Volatile 只保证可见性，复合状态的一致性由调用方“主线程串行修改 + 代次校验”保证。
 */
class AdSession {
    @Volatile
    var ownerPkg: String? = null

    @Volatile
    var startedAt: Long = 0L

    /** 最近一次“看到广告特征（广告标识 / 跳过控件）”的时间；用于误跳转回退判定 */
    @Volatile
    var adSeenAt: Long = 0L

    /** 本轮已点击次数 */
    @Volatile
    var attempts: Int = 0

    @Volatile
    var lastClickAt: Long = 0L

    /** 本轮是否已经执行过误跳转回退（每轮最多一次，避免来回弹） */
    @Volatile
    var rolledBack: Boolean = false

    /** 本轮是否已经成功点击过一次跳过（点击成功后广告应已关闭，之后的跨应用切换不再当作误跳转） */
    @Volatile
    var skipped: Boolean = false

    @Volatile
    var windowMs: Long = 8000L

    /** 本轮是否已经因为“看到广告痕迹但还没跳过”而延长过窗口（每轮最多延长一次） */
    @Volatile
    var extended: Boolean = false

    /** 本轮是否已经计入一次跳过统计（复验重试不重复计数） */
    @Volatile
    var skipRecorded: Boolean = false

    /** 会话代次：每次 start/reset 自增，用来作废旧会话残留的异步回调 */
    @Volatile
    var generation: Int = 0

    // ---- 纯倒计时（无“跳过”字样）两阶段确认状态 ----
    // 纯数字候选第一次出现时先只记录、不点击，等后续扫描看到数值严格递减才确认是倒计时按钮；
    // 静态数字（价格/角标/评分等）永远不会递减，超时后把该位置标记为已拒绝，本会话不再点它。
    @Volatile
    var cdValue: Int = -1
    @Volatile
    var cdCx: Int = -1
    @Volatile
    var cdCy: Int = -1
    @Volatile
    var cdFirstAt: Long = 0L
    @Volatile
    var cdRejectedCx: Int = -1
    @Volatile
    var cdRejectedCy: Int = -1

    private fun clearCountdownConfirm() {
        cdValue = -1
        cdCx = -1
        cdCy = -1
        cdFirstAt = 0L
        cdRejectedCx = -1
        cdRejectedCy = -1
    }

    fun start(pkg: String, now: Long, windowMs: Long) {
        // 先自增代次，让旧会话在途的扫描/延迟点击立刻失效，再覆盖其余字段
        generation++
        ownerPkg = pkg
        startedAt = now
        adSeenAt = 0L
        attempts = 0
        lastClickAt = 0L
        rolledBack = false
        skipped = false
        extended = false
        skipRecorded = false
        clearCountdownConfirm()
        this.windowMs = windowMs
    }

    fun reset() {
        generation++
        ownerPkg = null
        startedAt = 0L
        adSeenAt = 0L
        attempts = 0
        lastClickAt = 0L
        rolledBack = false
        skipped = false
        extended = false
        skipRecorded = false
        clearCountdownConfirm()
    }

    /**
     * 广告出现较晚的 App（如 B 站冷启动 7~10 秒才出跳过按钮），或冷启动节点扫描很慢、
     * 8 秒窗口几乎全耗在跨进程遍历上的 App（如百度网盘）：
     * 本轮已经看到广告痕迹 / 扫描耗时明显但还没跳过时，把窗口延长到“至少还剩 minRemainingMs”，
     * 总时长不超过 maxTotalMs。每轮只延长一次，返回是否发生了延长。
     */
    fun extendForLateAd(now: Long, minRemainingMs: Long, maxTotalMs: Long): Boolean {
        if (extended) return false
        val elapsed = now - startedAt
        if (elapsed > maxTotalMs) return false
        val want = minOf(maxTotalMs, elapsed + minRemainingMs)
        if (want <= windowMs) return false
        windowMs = want
        extended = true
        return true
    }

    fun isActive(now: Long): Boolean =
        ownerPkg != null && now - startedAt <= windowMs

    /** 延迟点击的宽限期：扫描/等待期间窗口刚好过期时，仍允许把已命中的一次点击完成 */
    fun canClickAt(now: Long, graceMs: Long): Boolean {
        if (ownerPkg == null) return false
        return now - startedAt <= windowMs + graceMs
    }
}
