package com.adskip.guard.core

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.SystemClock
import java.util.concurrent.ConcurrentHashMap

data class InstalledApp(
    val label: String,
    val packageName: String
)

object InstalledApps {

    /** 缓存条目带时间戳：新装应用/切换默认桌面后最迟 TTL 自动生效，不再永久缓存（含负结果） */
    private class Entry(val value: Boolean, val at: Long)

    private const val CACHE_TTL_MS = 15_000L

    private val launchableCache = ConcurrentHashMap<String, Entry>()
    private val homeCache = ConcurrentHashMap<String, Entry>()

    private fun cached(map: ConcurrentHashMap<String, Entry>, pkg: String): Boolean? {
        val e = map[pkg] ?: return null
        if (SystemClock.uptimeMillis() - e.at > CACHE_TTL_MS) {
            map.remove(pkg, e)
            return null
        }
        return e.value
    }

    /**
     * 该包名是否是系统桌面（默认 HOME）。
     * 桌面一般没有 MAIN/LAUNCHER 入口（isLaunchable 为 false），但它是“离开当前 App、回到桌面”的明确信号。
     */
    fun isHome(context: Context, pkg: String): Boolean {
        cached(homeCache, pkg)?.let { return it }
        val ok = try {
            val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
            val ri = context.packageManager.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY)
            ri?.activityInfo?.packageName == pkg
        } catch (e: Exception) {
            false
        }
        homeCache[pkg] = Entry(ok, SystemClock.uptimeMillis())
        return ok
    }

    /**
     * 该包名是否是一个“用户可从桌面启动的应用”（有 LAUNCHER 入口）。
     * 用于过滤 com.vivo.systemuiplugin 这类系统插件的瞬态窗口：
     * 它们会闪过前台，但不是真正的应用切换，既不该开跳过会话，也不该触发误跳转回退。
     */
    fun isLaunchable(context: Context, pkg: String): Boolean {
        cached(launchableCache, pkg)?.let { return it }
        val ok = try {
            val intent = Intent(Intent.ACTION_MAIN)
                .addCategory(Intent.CATEGORY_LAUNCHER)
                .setPackage(pkg)
            val ri = context.packageManager.resolveActivity(intent, 0)
            ri != null && ri.activityInfo != null && ri.activityInfo.packageName == pkg
        } catch (e: Exception) {
            false
        }
        launchableCache[pkg] = Entry(ok, SystemClock.uptimeMillis())
        return ok
    }

    /** 返回所有“有桌面启动图标”的应用，按名称排序 */
    fun load(context: Context): List<InstalledApp> {
        // 重新枚举应用列表时清空判定缓存：应用卸载/新装/改默认桌面后立刻生效，不必等 TTL
        launchableCache.clear()
        homeCache.clear()
        val pm = context.packageManager
        val intent = Intent(Intent.ACTION_MAIN, null).addCategory(Intent.CATEGORY_LAUNCHER)
        val resolved = try {
            pm.queryIntentActivities(intent, 0)
        } catch (e: Exception) {
            emptyList()
        }
        val seen = HashSet<String>()
        val result = ArrayList<InstalledApp>()
        for (ri in resolved) {
            val info: ApplicationInfo = ri.activityInfo.applicationInfo ?: continue
            val pkg = info.packageName ?: continue
            if (!seen.add(pkg)) continue
            val label = try {
                pm.getApplicationLabel(info).toString()
            } catch (e: Exception) {
                pkg
            }
            result.add(InstalledApp(label, pkg))
        }
        return result.sortedBy { it.label.lowercase() }
    }
}
