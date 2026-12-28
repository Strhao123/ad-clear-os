package com.adskip.guard.core

/**
 * 单次“应用进入前台”的会话状态。
 * 一轮会话 = 某个包名进入前台后 [windowMs] 毫秒内的时间窗口，期间持续寻找跳过控件。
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

    fun start(pkg: String, now: Long, windowMs: Long) {
        ownerPkg = pkg
        startedAt = now
        adSeenAt = 0L
        attempts = 0
        lastClickAt = 0L
        rolledBack = false
        skipped = false
        extended = false
        this.windowMs = windowMs
    }

    fun reset() {
        ownerPkg = null
        startedAt = 0L
        adSeenAt = 0L
        attempts = 0
        lastClickAt = 0L
        rolledBack = false
        skipped = false
        extended = false
    }

    /**
     * 广告出现较晚的 App（如 B 站冷启动 7~10 秒才出跳过按钮）：
     * 本轮已经看到广告痕迹（广告标识/候选）但还没跳过时，把窗口延长到“至少还剩 minRemainingMs”，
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
}
