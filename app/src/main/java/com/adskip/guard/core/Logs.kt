package com.adskip.guard.core

import android.content.Context
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/**
 * 极简内存日志 + 本地周日志：
 *  - 内存环形缓冲最多保留 [MAX] 条，供界面展示与“分享日志”；
 *  - 同时输出到 logcat（tag = AdSkipGuard），便于 `adb logcat -s AdSkipGuard` 抓取；
 *  - 追加写入应用专属外部文件目录，按自然周（周一起算）分文件：adskip-YYYY-Www.log。
 *    自动保留最近 [MAX_WEEKS] 周、单周上限 [MAX_WEEK_FILE_BYTES] 字节，
 *    可用 `adb pull` 或文件管理器取回自己的周日志，不联网、不上传。
 *
 * 隐私边界：
 *  - 应用没有 INTERNET 权限，日志只存在于本机应用专属目录，其他应用无法读取，也不会上传到任何服务器；
 *  - 抓取到的“当前窗口节点树”（可能包含其它 App 的界面文字）只进内存缓冲 + logcat，
 *    默认不落盘（见 [memI]）；只有用户主动点“分享日志”才会把内存日志带出去。
 */
object Logs {
    private const val MAX = 400

    /** 单周日志文件上限：超过后本周不再追加，防止异常刷屏占满存储 */
    private const val MAX_WEEK_FILE_BYTES = 1_000_000L

    /** 本地保留的周日志份数 */
    private const val MAX_WEEKS = 8
    private const val MAX_MSG_CHARS = 20_000
    const val TAG = "AdSkipGuard"

    private const val LOG_PREFIX = "adskip-"
    private const val LOG_SUFFIX = ".log"
    private const val LEGACY_FILE_NAME = "adskip.log"
    private const val LEGACY_OLD_FILE_NAME = "adskip.log.old"
    private val WEEK_FILE_REGEX = Regex("""adskip-\d{4}-W\d{2}\.log""")

    private val buffer = ArrayDeque<String>()
    private val fmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.getDefault())
    private val fileFmt = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.getDefault())

    @Volatile
    private var logDir: File? = null

    // 以下状态只在单线程 writer 中读写
    private var curStamp: String? = null
    private var curFile: File? = null

    /**
     * 文件写入放到单线程后台执行器：add() 常在无障碍主线程 / 扫描线程被调用，
     * 不能因为 appendText + exists/length 的磁盘 IO 卡住界面线程或点击派发。
     * 单线程保证写入顺序与跨周切换不交错。
     */
    private val writer = Executors.newSingleThreadExecutor { r ->
        Thread(r, "adskip-log").apply { isDaemon = true }
    }

    fun init(context: Context) {
        try {
            val dir = context.getExternalFilesDir(null) ?: context.filesDir
            logDir = dir
            migrateLegacyFile(dir)
        } catch (_: Throwable) {
        }
    }

    /** 旧版单文件日志若存在且本周文件还没建立，直接并进本周文件，历史不断档 */
    private fun migrateLegacyFile(dir: File) {
        try {
            val legacy = File(dir, LEGACY_FILE_NAME)
            if (!legacy.exists() || legacy.length() == 0L) return
            val target = File(dir, weekFileName(Date()))
            if (!target.exists()) legacy.renameTo(target)
        } catch (_: Throwable) {
        }
    }

    /**
     * ISO 周编号（周一为一周开始，含 4 天以上为第 1 周），格式如 2026-W53。
     * 与文件名排序一致，便于清理旧周。
     */
    private fun weekStamp(now: Date): String {
        val cal = Calendar.getInstance(Locale.US)
        cal.firstDayOfWeek = Calendar.MONDAY
        cal.minimalDaysInFirstWeek = 4
        cal.time = now
        val week = cal.get(Calendar.WEEK_OF_YEAR)
        var year = cal.get(Calendar.YEAR)
        if (week == 1 && cal.get(Calendar.MONTH) == Calendar.DECEMBER) {
            year += 1
        } else if (week >= 52 && cal.get(Calendar.MONTH) == Calendar.JANUARY) {
            year -= 1
        }
        return String.format(Locale.US, "%04d-W%02d", year, week)
    }

    private fun weekFileName(now: Date): String = "$LOG_PREFIX${weekStamp(now)}$LOG_SUFFIX"

    /**
     * 写入一条日志。[persist] 为 false 时只进内存缓冲与 logcat，不写磁盘（用于节点树抓取等
     * 可能包含其它 App 界面文字的调试信息）。
     * 锁内只做缓冲与入队；logcat 输出放到锁外，避免持锁期间被 logcat 拖慢其它线程。
     */
    fun add(level: String, msg: String, persist: Boolean = true) {
        // 单条超长消息（如整棵节点树）截断，避免一条日志就占掉几十 KB
        val clipped = if (msg.length > MAX_MSG_CHARS) msg.substring(0, MAX_MSG_CHARS) + "\n...[已截断]" else msg
        val now = Date()
        synchronized(this) {
            val line = "${fmt.format(now)} [$level] $clipped"
            buffer.addLast(line)
            while (buffer.size > MAX) buffer.removeFirst()
            if (persist) {
                val fileLine = "${fileFmt.format(now)} [$level] $clipped\n"
                try {
                    val dir = logDir
                    if (dir != null) {
                        writer.execute {
                            try {
                                appendWeekLine(dir, now, fileLine)
                            } catch (_: Throwable) {
                            }
                        }
                    }
                } catch (_: Throwable) {
                }
            }
        }
        try {
            Log.println(Log.INFO, TAG, "[$level] $clipped")
        } catch (_: Throwable) {
        }
    }

    /** 写线程内调用：跨周自动切换文件，并顺手清理过期周日志 */
    private fun appendWeekLine(dir: File, now: Date, fileLine: String) {
        val stamp = weekStamp(now)
        if (stamp != curStamp || curFile == null) {
            curStamp = stamp
            curFile = File(dir, "$LOG_PREFIX$stamp$LOG_SUFFIX")
            cleanupOldWeeks(dir)
        }
        val f = curFile ?: return
        if (f.length() >= MAX_WEEK_FILE_BYTES) return
        f.appendText(fileLine, Charsets.UTF_8)
    }

    /** 只保留最近 [MAX_WEEKS] 份周日志（文件名按时间递增，直接按名排序取最早的删） */
    private fun cleanupOldWeeks(dir: File) {
        try {
            val logs = (dir.listFiles() ?: return)
                .filter { it.isFile && WEEK_FILE_REGEX.matches(it.name) }
                .sortedBy { it.name }
            if (logs.size <= MAX_WEEKS) return
            for (f in logs.take(logs.size - MAX_WEEKS)) {
                if (f.name != curFile?.name) f.delete()
            }
        } catch (_: Throwable) {
        }
    }

    fun i(msg: String) = add("I", msg)
    fun s(msg: String) = add("OK", msg)
    fun w(msg: String) = add("W", msg)

    /** 只在内存 + logcat 输出的信息级日志：不落盘（用于抓取节点树等含敏感界面文字的内容） */
    fun memI(msg: String) = add("I", msg, persist = false)
    fun memW(msg: String) = add("W", msg, persist = false)

    @Synchronized
    fun text(): String = buffer.joinToString("\n")

    /** 只取尾部 [limitChars] 个字符（尽量从完整行开始），供界面展示，避免把整份大日志塞进 TextView */
    @Synchronized
    fun tailText(limitChars: Int): String {
        if (limitChars <= 0) return ""
        val all = buffer.joinToString("\n")
        if (all.length <= limitChars) return all
        val cut = all.length - limitChars
        val nl = all.indexOf('\n', cut)
        return if (nl >= 0 && nl < all.length - 1) all.substring(nl + 1) else all.substring(cut)
    }

    @Synchronized
    fun clear() {
        buffer.clear()
        // 界面上的「清空日志」同时清掉磁盘上的全部周日志（排到写线程末尾，避免与在写任务竞争）
        try {
            val dir = logDir ?: return
            writer.execute {
                try {
                    dir.listFiles()?.forEach { f ->
                        val isWeek = f.isFile && WEEK_FILE_REGEX.matches(f.name)
                        val isLegacy = f.name == LEGACY_FILE_NAME || f.name == LEGACY_OLD_FILE_NAME
                        if (f.isFile && (isWeek || isLegacy)) f.delete()
                    }
                } catch (_: Throwable) {
                }
            }
        } catch (_: Throwable) {
        }
    }
}
