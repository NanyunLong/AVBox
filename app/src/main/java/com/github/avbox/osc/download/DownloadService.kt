package com.github.avbox.osc.download

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.github.avbox.osc.R
import com.github.avbox.osc.ui.MainActivity
import com.github.avbox.osc.util.AppLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/**
 * 下载保活服务：前台通知 + 进度展示，进程不被回收。
 */
class DownloadService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var watcher: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
        // Android 14+ 要求 5 秒内完成 startForeground，先挂占位通知再起协程
        runCatching {
            startForeground(NOTIFY_ID, buildNotification(0, true, "准备下载"))
        }.onFailure { AppLog.e("DownloadService", it) }
        watcher = scope.launch { watch() }
    }

    private suspend fun watch() {
        OfflineStore.tasks.collectLatest { tasks ->
            val active = tasks.filter {
                it.state == TaskState.RUNNING || it.state == TaskState.QUEUED
            }
            if (active.isEmpty()) {
                if (tasks.any { it.state == TaskState.PAUSED }) {
                    notify(buildNotification(0, false, "已暂停 ${tasks.count { it.state == TaskState.PAUSED }} 集"))
                } else {
                    notify(buildNotification(100, false, "缓存已完成"))
                    delay(1500)
                    stopSelf()
                }
                return@collectLatest
            }
            val totalDone = active.sumOf { it.doneBytes }
            val totalAll = active.sumOf { if (it.totalBytes > 0) it.totalBytes else 0L }
            val speed = active.sumOf { it.speedBps }
            val text = buildString {
                append(active.size).append(" 集下载中")
                if (speed > 0) append(" · ").append(formatSpeed(speed))
                if (totalAll > 0) {
                    append(" · ").append(formatBytes(totalDone)).append("/").append(formatBytes(totalAll))
                }
            }
            val progress = if (totalAll > 0) (totalDone * 100 / totalAll).toInt() else 0
            notify(buildNotification(progress, totalAll <= 0, text))
        }
    }

    private fun notify(n: Notification) {
        runCatching {
            val mgr = getSystemService(NotificationManager::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                !mgr.areNotificationsEnabled()
            ) {
                AppLog.i("DownloadService: notifications disabled, skip update")
                return
            }
            mgr?.notify(NOTIFY_ID, n)
        }.onFailure { AppLog.e("DownloadService", it) }
    }

    private fun buildNotification(progress: Int, indeterminate: Boolean, text: String): Notification {
        val content = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_tab_offline)
            .setContentTitle("TaoBox 离线缓存")
            .setContentText(text)
            .setContentIntent(content)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setProgress(100, progress, indeterminate)
            .build()
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val mgr = getSystemService(NotificationManager::class.java) ?: return
        if (mgr.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "离线缓存",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "显示离线缓存下载进度"
            setShowBadge(false)
        }
        mgr.createNotificationChannel(channel)
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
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

    private fun formatSpeed(bps: Long): String = formatBytes(bps) + "/s"

    companion object {
        private const val CHANNEL_ID = "taobox_download"
        private const val NOTIFY_ID = 0x7A00

        fun start(context: Context) {
            // Android 13+ 没授通知权限时前台服务通知不可见，先引导授权
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    val mgr = context.getSystemService(NotificationManager::class.java)
                    if (mgr != null && !mgr.areNotificationsEnabled()) {
                        com.github.avbox.osc.util.PermissionHelper.requestNotificationIfNeeded(context as? android.app.Activity)
                    }
                }
            }.onFailure { AppLog.e("DownloadService", it) }
            runCatching {
                val intent = Intent(context, DownloadService::class.java)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            }.onFailure { AppLog.e("DownloadService", it) }
        }

        fun stop(context: Context) {
            runCatching { context.stopService(Intent(context, DownloadService::class.java)) }
        }
    }
}
