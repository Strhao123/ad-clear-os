package com.adskip.guard.core

import android.content.Context
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/**
 * 极简内存日志：环形缓冲，最多保留 [MAX] 条。
 * 同时做两件事：
 *  - 输出到 logcat（tag = AdSkipGuard），便于 `adb logcat -s AdSkipGuard` 抓取；
 *  - 追加写入应用专属外部文件目录 adskip.log（/sdcard/Android/data/com.adskip.guard/files/adskip.log），
 *    部分国产 ROM 会过滤第三方应用 logcat，文件是最稳的调试通道，可用 `adb pull` 或文件管理器取。
 *
 * 隐私边界：抓取到的“当前窗口节点树”（可能包含其它 App 的界面文字）只进内存缓冲 + logcat，
 * 默认不落盘（见 [memI]）；只有用户主动点“分享日志”才会把内存日志带出去。
 */
object Logs {
    private const val MAX = 400
    private const val MAX_FILE_BYTES = 300_000L
    private const val MAX_MSG_CHARS = 20_000
    const val TAG = "AdSkipGuard"
    private const val LOG_FILE_NAME = "adskip.log"
    private val buffer = ArrayDeque<String>()
    private val fmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.getDefault())
    private val fileFmt = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.getDefault())

    @Volatile
    private var logFile: File? = null

    /**
     * 文件写入放到单线程后台执行器：add() 常在无障碍主线程 / 扫描线程被调用，
     * 不能因为 appendText + exists/length 的磁盘 IO 卡住界面线程或点击派发。
     * 单线程保证写入顺序与 rotate 判断不交错。
     */
    private val writer = Executors.newSingleThreadExecutor { r ->
        Thread(r, "adskip-log").apply { isDaemon = true }
    }

    fun init(context: Context) {
        try {
            val dir = context.getExternalFilesDir(null) ?: context.filesDir
            logFile = File(dir, LOG_FILE_NAME)
        } catch (_: Throwable) {
        }
    }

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
                    val f = logFile
                    if (f != null) {
                        writer.execute {
                            try {
                                rotateIfNeeded(f)
                                f.appendText(fileLine, Charsets.UTF_8)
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

    /**
     * 文件日志容量上限：当前文件超过 [MAX_FILE_BYTES] 就改名为 adskip.log.old（旧的 .old 删除），
     * 磁盘占用恒定不超过约 2 × MAX_FILE_BYTES。每次写入前检查，不依赖进程重启。
     */
    private fun rotateIfNeeded(f: File) {
        if (!f.exists() || f.length() <= MAX_FILE_BYTES) return
        val old = File(f.parentFile, "$LOG_FILE_NAME.old")
        if (old.exists()) old.delete()
        f.renameTo(old)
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
        // 界面上的「清空日志」同时清掉磁盘上的日志文件（排到写线程末尾，避免与在写任务竞争）
        try {
            val f = logFile ?: return
            writer.execute {
                try {
                    if (f.exists()) f.delete()
                } catch (_: Throwable) {
                }
            }
        } catch (_: Throwable) {
        }
    }
}
