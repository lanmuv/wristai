package com.wristai.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import com.wristai.MainActivity
import com.wristai.R
import com.wristai.voice.SpeechText

/** 离开界面以后的通知：回答好了、出错了、在等用户选择。点开直接到那个会话 */
object Notices {
    private const val CHANNEL = "answers"
    private const val ID = 2

    fun show(context: Context, sessionId: Long, title: String, text: String) {
        val manager = context.getSystemService(NotificationManager::class.java)
        if (manager.getNotificationChannel(CHANNEL) == null) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL, "回答完成", NotificationManager.IMPORTANCE_HIGH).apply { enableVibration(true) },
            )
        }
        val open = PendingIntent.getActivity(
            context, 1,
            Intent(context, MainActivity::class.java).putExtra(MainActivity.SESSION, sessionId).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        // 手表的通知只显示几行，空行会把正文挤掉；展开后「打开」在最下面，太长要滑很久
        val body = SpeechText.plain(text).trim().take(100).replace(Regex("\\s*\n\\s*"), "\n")
        manager.notify(
            ID,
            Notification.Builder(context, CHANNEL).setSmallIcon(R.drawable.ic_notify).setContentTitle(title.replace(Regex("\\s+"), " ")).setContentText(body.replace('\n', ' '))
                .setStyle(Notification.BigTextStyle().bigText(body)).setContentIntent(open).setAutoCancel(true).build(),
        )
    }

    fun clear(context: Context) = context.getSystemService(NotificationManager::class.java).cancel(ID)
}
