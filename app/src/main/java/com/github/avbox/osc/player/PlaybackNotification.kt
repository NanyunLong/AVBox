package com.github.avbox.osc.player

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import com.github.avbox.osc.R
import com.github.avbox.osc.ui.DetailActivity
import com.github.avbox.osc.util.AppLog

/** 画中画播放时同步到通知栏：标题、集数、播放/暂停状态、关闭按钮。 */
object PlaybackNotification {

    private const val CHANNEL_ID = "taobox_playback"
    private const val NOTIFY_ID = 9002
    private const val ACTION_CLOSE = "taobox.playback.close"

    fun update(context: Context, title: String, episode: String, playing: Boolean, isPip: Boolean) {
        runCatching {
            val mgr = context.getSystemService(NotificationManager::class.java) ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !mgr.areNotificationsEnabled()) return

            channel(context)
            // 点击直达播放页：不绕 MainActivity。播放页是 singleTop，
            // 已在栈顶时复用实例（onNewIntent），不在时新建并带 id/sourceKey/title。
            // 不用 CLEAR_TOP：那会把栈上所有页面清掉，只留播放页，破坏返回栈。
            val lastVod = com.github.avbox.osc.ui.DetailActivity.lastVodInfo
            val tapIntent = if (lastVod != null) {
                Intent(context, com.github.avbox.osc.ui.DetailActivity::class.java).apply {
                    putExtra("id", lastVod.id)
                    putExtra("sourceKey", lastVod.sourceKey)
                    putExtra("title", lastVod.name)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                }
            } else {
                // 兜底：没播放过任何影片时回主界面
                Intent(context, com.github.avbox.osc.ui.MainActivity::class.java)
            }
            val content = PendingIntent.getActivity(
                context, 0, tapIntent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            val close = PendingIntent.getBroadcast(
                context, 0,
                Intent(context, PlaybackNotificationReceiver::class.java).setAction(ACTION_CLOSE),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )

            val text = buildString {
                if (episode.isNotBlank()) append(episode)
                append(" · ").append(if (playing) "播放中" else "已暂停")
                if (isPip) append(" · 画中画")
            }

            val n = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_tab_offline)
                .setContentTitle(title)
                .setContentText(text)
                .setContentIntent(content)
                .setOngoing(isPip)
                .setOnlyAlertOnce(true)
                .setSilent(true)
                .addAction(R.drawable.ic_pip_close, "关闭", close)
                .build()
            mgr.notify(NOTIFY_ID, n)
        }.onFailure { AppLog.e("PlaybackNotification", it) }
    }

    fun clear(context: Context) {
        runCatching {
            val mgr = context.getSystemService(NotificationManager::class.java) ?: return
            mgr.cancel(NOTIFY_ID)
        }
    }

    private fun channel(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val mgr = context.getSystemService(NotificationManager::class.java) ?: return
        val ch = NotificationChannel(CHANNEL_ID, "播放通知", NotificationManager.IMPORTANCE_LOW)
        mgr.createNotificationChannel(ch)
    }
}

class PlaybackNotificationReceiver : android.content.BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == "taobox.playback.close") {
            // 真正停掉后台播放：释放整个播放引擎（含画面、声音、服务）
            runCatching {
                com.github.avbox.osc.player.PlaybackService.peek()?.release()
            }.onFailure {
                com.github.avbox.osc.util.AppLog.e("PlaybackNotification", it)
            }
            PlaybackNotification.clear(context)
        }
    }
}
