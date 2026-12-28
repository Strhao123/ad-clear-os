package com.adskip.guard.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.ComponentName
import android.content.Intent
import android.content.pm.ServiceInfo
import android.provider.Settings
import android.text.TextUtils
import android.os.Build
import android.os.IBinder
import com.adskip.guard.R
import com.adskip.guard.core.Logs
import com.adskip.guard.core.RuleStore
import com.adskip.guard.ui.MainActivity

/**
 * 常驻守护前台服务。
 *
 * 目的：给应用进程挂一个常驻通知，把进程优先级抬到前台级（OOM_ADJ 更低），
 * 降低被系统 / ROM 后台清理杀掉的概率，从而让同进程的无障碍服务（AdSkipService）活得更久。
 *
 * 注意：它挡不住 ROM “最近任务上滑”这种 force-stop 级清理；真正的保活组合是
 *  - MainActivity 的 excludeFromRecents=true（不出现在最近任务里，无法被上滑删卡）
 *  - 本服务（前台优先级 + 通知）
 *  - 系统设置里的自启动 / 后台高耗电白名单 / 最近任务锁定
 *
 * 生命周期由 AdSkipService 与 MainActivity 驱动：无障碍开启时启动，关闭时停止。
 */
class KeeperService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
        if (!postForeground()) {
            stopSelf()
            return
        }
        running = true
        Logs.i("常驻守护服务已启动（前台通知）")
    }

    /**
     * 把当前通知重新提交为前台通知。
     * 注意：若首次 startForeground 时通知权限还没给，系统会把通知丢掉且不会自动补发；
     * 所以每次 onStartCommand（含授予权限后回到界面触发的 ping）都重新提交一次。
     */
    private fun postForeground(): Boolean {
        val n = buildNotification()
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else {
                startForeground(NOTIF_ID, n)
            }
            true
        } catch (e: Exception) {
            Logs.w("前台服务启动失败：${e.javaClass.simpleName}: ${e.message}")
            false
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // 被系统回收后 START_STICKY 重启（intent 为 null）时，先确认“现在确实该跑”：
        // 若期间无障碍被关掉或总开关关掉，就不能把常驻通知再挂回来
        if (intent == null && !shouldKeepRunning()) {
            stopSelf()
            return START_NOT_STICKY
        }
        // 权限补授后需要重新提交，否则系统不会补发被丢掉的常驻通知；
        // 若此刻仍无法进入前台，直接停掉自己，避免留下没有前台通知的“伪保活”服务
        if (!postForeground()) {
            stopSelf()
            return START_NOT_STICKY
        }
        running = true
        if (intent?.action == ACTION_PING) {
            val now = android.os.SystemClock.elapsedRealtime()
            if (now - lastDiagAt < DIAG_INTERVAL_MS) return START_STICKY
            lastDiagAt = now
            val nm = getSystemService(NotificationManager::class.java)
            val enabled = nm?.areNotificationsEnabled() ?: false
            val ch = nm?.getNotificationChannel(CHANNEL_ID)
            val chImp = ch?.importance ?: -1
            if (!enabled) {
                Logs.w("常驻诊断：服务在跑，但通知被系统/用户关闭（去 设置→通知管理→AdSkipGuard 打开）")
            } else if (chImp == NotificationManager.IMPORTANCE_NONE) {
                Logs.w("常驻诊断：服务在跑，但通知渠道「守护常驻」被关闭")
            } else {
                Logs.i("常驻诊断：服务在跑，通知可用（渠道重要性=$chImp）")
            }
        }
        // 被系统回收后尽量重建（force-stop / 上滑清理不会走到这里）
        return START_STICKY
    }

    /** 只有「无障碍服务已开启」且「总开关打开」时才应该保活 */
    private fun shouldKeepRunning(): Boolean {
        if (!RuleStore.get(this).current.enabled) return false
        return try {
            val expected = ComponentName(this, AdSkipService::class.java)
            val enabled = Settings.Secure.getString(
                contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            ) ?: return false
            val splitter = TextUtils.SimpleStringSplitter(':')
            splitter.setString(enabled)
            while (splitter.hasNext()) {
                if (ComponentName.unflattenFromString(splitter.next()) == expected) return true
            }
            false
        } catch (e: Exception) {
            false
        }
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // 能走到这里说明系统只移除了任务、进程还活着：无障碍服务不受影响，记录一下便于排查
        Logs.w("最近任务被移除，但进程仍存活；常驻通知继续保持")
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        running = false
        Logs.i("常驻守护服务已停止")
        super.onDestroy()
    }

    private fun ensureChannel() {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        if (nm.getNotificationChannel(CHANNEL_ID) != null) return
        val ch = NotificationChannel(CHANNEL_ID, "守护常驻", NotificationManager.IMPORTANCE_DEFAULT)
        ch.description = "保持开屏广告跳过服务在后台存活"
        ch.setShowBadge(false)
        ch.setSound(null, null)
        ch.enableVibration(false)
        ch.lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        nm.createNotificationChannel(ch)
    }

    private fun buildNotification(): Notification {
        val open = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_skip)
            .setContentTitle("AdSkipGuard 守护中")
            .setContentText("开屏广告自动跳过运行中，点击回到应用")
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setCategory(Notification.CATEGORY_SERVICE)
            .build()
    }

    companion object {
        @Volatile
        var running: Boolean = false
            private set

        /** 无障碍开启时调用：启动常驻前台服务。已启动则直接返回，不抛异常。 */
        fun start(ctx: Context) {
            try {
                val i = Intent(ctx, KeeperService::class.java)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    ctx.startForegroundService(i)
                } else {
                    ctx.startService(i)
                }
            } catch (e: Exception) {
                // 后台启动前台服务受限（Android 12+）等情况：不崩溃，等下次回到界面时再启动
                Logs.w("常驻守护服务启动被拒：${e.javaClass.simpleName}: ${e.message}")
            }
        }

        /**
         * 诊断用：每次回到界面喊一次服务“报个到”，把当前真实状态（通知是否被系统屏蔽/权限缺失）
         * 写进日志，便于在应用内「日志」页直接看到保活到底走到哪一步。
         */
        fun ping(ctx: Context) {
            try {
                ctx.startService(Intent(ctx, KeeperService::class.java).setAction(ACTION_PING))
            } catch (e: Exception) {
                Logs.w("常驻守护服务 ping 失败：${e.message}")
            }
        }

        private const val ACTION_PING = "com.adskip.guard.PING"
        private const val DIAG_INTERVAL_MS = 15_000L
        private var lastDiagAt = 0L
        const val CHANNEL_ID = "adskip_keeper"
        private const val NOTIF_ID = 1001

        /** 无障碍关闭 / 总开关关闭时调用：停掉常驻前台服务（无条件调用，不依赖 running 标记） */
        fun stop(ctx: Context) {
            try {
                ctx.stopService(Intent(ctx, KeeperService::class.java))
            } catch (e: Exception) {
                Logs.w("常驻守护服务停止失败：${e.message}")
            }
        }
    }
}
