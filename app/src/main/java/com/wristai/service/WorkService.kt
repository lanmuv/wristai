package com.wristai.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import android.os.PowerManager
import com.wristai.MainActivity
import com.wristai.R

/**
 * 只在「生成回答 / 朗读」期间存在的前台服务：让息屏或切到别的应用时进程不被冻结、网络不断。
 * 同时持有一个带超时的局部唤醒锁，任务结束立即释放，平时不常驻（省电）。
 */
class WorkService : Service() {
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            // 必须带 startId：生成刚结束就开始朗读时，STOP 后面紧跟着一个新的 START，
            // 不带 startId 会连同还没处理的 START 一起停掉，系统随即以「没有调用 startForeground」让应用崩溃
            stopSelf(startId)
            return START_NOT_STICKY
        }
        startForeground(NOTIFY_ID, notification(intent?.getStringExtra(EXTRA_TEXT) ?: "正在生成回答…"))
        if (wakeLock?.isHeld != true) {
            wakeLock = getSystemService(PowerManager::class.java)
                ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "WristAI:work")
                ?.apply { acquire(10 * 60 * 1000L) }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
        super.onDestroy()
    }

    private fun notification(text: String): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "后台任务", NotificationManager.IMPORTANCE_LOW))
        }
        val open = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_notify)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setContentIntent(open)
            .setOngoing(true)
            .build()
    }

    companion object {
        private const val CHANNEL = "work"
        private const val NOTIFY_ID = 1
        private const val ACTION_STOP = "stop"
        private const val EXTRA_TEXT = "text"

        /** 引用计数：生成和朗读可能重叠，全部结束才停服务 */
        private var refs = 0

        /**
         * 占用一个引用并确保服务在前台；返回是否成功占用。
         * 只有返回 true 的调用方才能（且必须）调用一次 [stop]，否则会把别人的引用释放掉。
         */
        @Synchronized
        fun start(ctx: Context, text: String = "正在生成回答…"): Boolean {
            val ok = runCatching {
                ctx.startForegroundService(Intent(ctx, WorkService::class.java).putExtra(EXTRA_TEXT, text))
            }.getOrNull() != null
            if (ok) refs++
            return ok
        }

        @Synchronized
        fun stop(ctx: Context) {
            if (refs == 0) return
            refs--
            if (refs == 0) runCatching {
                ctx.startService(Intent(ctx, WorkService::class.java).setAction(ACTION_STOP))
            }.onFailure { ctx.stopService(Intent(ctx, WorkService::class.java)) }
        }
    }
}
