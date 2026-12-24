package com.adskip.guard.core

import android.content.Context
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 轻量统计：累计/今日跳过次数、最近一次跳过的应用与时间（SharedPreferences） */
object StatsStore {
    private const val PREFS = "adskip_stats"
    private const val KEY_TOTAL = "total"
    private const val KEY_DAY = "day"
    private const val KEY_TODAY = "today"
    private const val KEY_LAST_PKG = "last_pkg"
    private const val KEY_LAST_AT = "last_at"

    data class Snapshot(val total: Long, val today: Int, val lastPkg: String?, val lastAt: Long)

    private fun todayKey(): String = SimpleDateFormat("yyyyMMdd", Locale.getDefault()).format(Date())

    @Synchronized
    fun recordSkip(context: Context, pkg: String) {
        try {
            val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val today = todayKey()
            val todayCount = if (prefs.getString(KEY_DAY, "") == today) prefs.getInt(KEY_TODAY, 0) + 1 else 1
            prefs.edit()
                .putLong(KEY_TOTAL, prefs.getLong(KEY_TOTAL, 0L) + 1L)
                .putString(KEY_DAY, today)
                .putInt(KEY_TODAY, todayCount)
                .putString(KEY_LAST_PKG, pkg)
                .putLong(KEY_LAST_AT, System.currentTimeMillis())
                .apply()
        } catch (_: Throwable) {
        }
    }

    fun read(context: Context): Snapshot {
        return try {
            val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val todayCount = if (prefs.getString(KEY_DAY, "") == todayKey()) prefs.getInt(KEY_TODAY, 0) else 0
            Snapshot(
                total = prefs.getLong(KEY_TOTAL, 0L),
                today = todayCount,
                lastPkg = prefs.getString(KEY_LAST_PKG, null),
                lastAt = prefs.getLong(KEY_LAST_AT, 0L)
            )
        } catch (e: Throwable) {
            Snapshot(0L, 0, null, 0L)
        }
    }
}
