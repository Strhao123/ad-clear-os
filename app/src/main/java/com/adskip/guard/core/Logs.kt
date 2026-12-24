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
 *  - 追加写入应用外部文件目录 adskip.log（/sdcard/Android/data/com.adskip.guard/files/adskip.log），
 *    部分国产 ROM 会过滤第三方应用 logcat，文件是最稳的调试通道，可用 `adb pull` 或文件管理器取。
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

    @Synchronized
    fun add(level: String, msg: String) {
        // 单条超长消息（如整棵节点树）截断，避免一条日志就占掉几十 KB
        val clipped = if (msg.length > MAX_MSG_CHARS) msg.substring(0, MAX_MSG_CHARS) + "\n...[已截断]" else msg
        val line = "${fmt.format(Date())} [$level] $clipped"
        buffer.addLast(line)
        while (buffer.size > MAX) buffer.removeFirst()
        try {
            Log.println(Log.INFO, TAG, "[$level] $clipped")
        } catch (_: Throwable) {
        }
        val fileLine = "${fileFmt.format(Date())} [$level] $clipped\n"
        try {
            val f = logFile ?: return
            writer.execute {
                try {
                    rotateIfNeeded(f)
                    f.appendText(fileLine, Charsets.UTF_8)
                } catch (_: Throwable) {
                }
            }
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

    @Synchronized
    fun text(): String = buffer.joinToString("\n")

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
