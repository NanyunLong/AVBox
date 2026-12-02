package com.github.avbox.osc.download

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import com.github.avbox.osc.R
import com.github.avbox.osc.ui.MainActivity
import com.github.avbox.osc.util.AppLog

/**
 * 下载进度通知：普通通知，不用前台服务。
 * 前台服务在 Android 14+ 对 dataSync 类型有严格限制，
 * 容易被系统立即回收，反而导致通知不显示。
 */
object DownloadNotifier {

    private const val CHANNEL_ID = "taobox_download"
    private const val NOTIFY_ID = 0x7A01

    private fun channel(context: Context): NotificationChannel? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return null
        val mgr = context.getSystemService(NotificationManager::class.java) ?: return null
        var ch = mgr.getNotificationChannel(CHANNEL_ID)
        if (ch == null) {
            ch = NotificationChannel(CHANNEL_ID, "离线缓存", NotificationManager.IMPORTANCE_LOW).apply {
                description = "显示离线缓存下载进度"
                setShowBadge(false)
            }
            mgr.createNotificationChannel(ch)
        }
        return ch
    }

    fun update(context: Context, active: Int, done: Long, total: Long, speed: Long) {
        runCatching {
            val mgr = context.getSystemService(NotificationManager::class.java) ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !mgr.areNotificationsEnabled()) {
                AppLog.i("DownloadNotifier: notifications disabled")
                return
            }
            channel(context)
            val content = PendingIntent.getActivity(
                context, 0,
                Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            val text = buildString {
                append(active).append(" 集下载中")
                if (speed > 0) append(" · ").append(formatBytes(speed)).append("/s")
                if (total > 0) append(" · ").append(formatBytes(done)).append("/").append(formatBytes(total))
            }
            val n = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_tab_offline)
                .setContentTitle("TaoBox 离线缓存")
                .setContentText(text)
                .setContentIntent(content)
                .setOngoing(active > 0)
                .setOnlyAlertOnce(true)
                .setSilent(true)
                .apply {
                    if (total > 0) setProgress(100, (done * 100 / total).toInt(), false)
                    else setProgress(0, 0, true)
                }
                .build()
            mgr.notify(NOTIFY_ID, n)
        }.onFailure { AppLog.e("DownloadNotifier", it) }
    }

    fun clear(context: Context) {
        runCatching {
            val mgr = context.getSystemService(NotificationManager::class.java)
            mgr?.cancel(NOTIFY_ID)
        }
    }

    private fun formatBytes(bytes: Long): String {
        if (bytes <= 0) return "0 B"
        val units = arrayOf("B", "KB", "MB", "GB")
        var v = bytes.toDouble()
        var i = 0
        while (v >= 1024 && i < units.lastIndex) {
            v /= 1024
            i++
        }
        return String.format("%.1f %s", v, units[i])
    }
}
