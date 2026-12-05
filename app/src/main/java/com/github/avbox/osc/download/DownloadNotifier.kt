package com.github.avbox.osc.download

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import androidx.core.app.NotificationCompat
import com.github.avbox.osc.R
import com.github.avbox.osc.ui.MainActivity
import com.github.avbox.osc.util.AppLog

/**
 * 下载进度通知：带「暂停/继续/重试」与「删除」两个操作按钮。
 * 普通通知实现，不依赖前台服务（前台服务在 Android 14+ 易被系统回收）。
 */
object DownloadNotifier {

    private const val CHANNEL_ID = "taobox_download"
    private const val NOTIFY_ID = 0x7A01
    private const val ACTION_TOGGLE = "com.taobox.download.TOGGLE"
    private const val ACTION_DELETE = "com.taobox.download.DELETE"
    private const val EXTRA_KEY = "task_key"

    private var receiver: BroadcastReceiver? = null

    /** 当前通知所代表的那个任务（多任务时取第一个活跃的）。 */
    @Volatile
    private var activeKey: String? = null

    @Volatile
    private var activeState: TaskState = TaskState.QUEUED

    private fun ensureReceiver(context: Context) {
        if (receiver != null) return
        val r = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, intent: Intent) {
                val key = intent.getStringExtra(EXTRA_KEY) ?: activeKey ?: return
                when (intent.action) {
                    ACTION_TOGGLE -> {
                        val st = OfflineStore.stateOf(key)
                        if (st == TaskState.RUNNING || st == TaskState.QUEUED) {
                            OfflineStore.pause(key)
                        } else {
                            OfflineStore.resume(key)
                        }
                        AppLog.i("DownloadNotifier toggle key=$key state=$st")
                    }
                    ACTION_DELETE -> {
                        OfflineStore.deleteOffline(key)
                        AppLog.i("DownloadNotifier delete key=$key")
                    }
                }
            }
        }
        receiver = r
        val filter = IntentFilter().apply {
            addAction(ACTION_TOGGLE)
            addAction(ACTION_DELETE)
        }
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.applicationContext.registerReceiver(r, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                context.applicationContext.registerReceiver(r, filter)
            }
        }.onFailure {
            AppLog.e("DownloadNotifier", it)
            receiver = null  // 注册失败要允许重试，否则按钮永久失效
        }
    }

    private fun pending(context: Context, action: String, key: String): PendingIntent {
        val intent = Intent(action).apply {
            setPackage(context.packageName)
            putExtra(EXTRA_KEY, key)
        }
        // requestCode 固定按 action 区分即可；key 走 extra，不用参与 requestCode，
        // 否则 key 变化会让旧 PendingIntent 残留、点击失效
        val reqCode = when (action) {
            ACTION_TOGGLE -> 1001
            ACTION_DELETE -> 1002
            else -> 1003
        }
        return PendingIntent.getBroadcast(
            context,
            reqCode,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }

    private fun channel(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val mgr = context.getSystemService(NotificationManager::class.java) ?: return
        if (mgr.getNotificationChannel(CHANNEL_ID) != null) return
        mgr.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "离线缓存", NotificationManager.IMPORTANCE_LOW).apply {
                description = "显示离线缓存下载进度"
                setShowBadge(false)
            },
        )
    }

    /**
     * @param key   当前主任务（用于按钮操作）
     * @param state 当前主任务状态，决定按钮显示成「暂停 / 继续 / 重试」
     */
    fun update(
        context: Context,
        key: String,
        state: TaskState,
        activeCount: Int,
        done: Long,
        total: Long,
        speed: Long,
    ) {
        runCatching {
            val mgr = context.getSystemService(NotificationManager::class.java) ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !mgr.areNotificationsEnabled()) {
                AppLog.i("DownloadNotifier: notifications disabled")
                return
            }
            ensureReceiver(context)
            channel(context)
            activeKey = key
            activeState = state

            val content = PendingIntent.getActivity(
                context, 0,
                Intent(context, MainActivity::class.java).apply {
                    putExtra("target", "offline")
                    // NEW_TASK：通知点击时 App 可能已在运行或已被杀，都能正确落到 MainActivity
                    addFlags(
                        Intent.FLAG_ACTIVITY_NEW_TASK or
                            Intent.FLAG_ACTIVITY_SINGLE_TOP or
                            Intent.FLAG_ACTIVITY_CLEAR_TOP,
                    )
                },
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )

            // 文案随状态变化：点击暂停/继续按钮后文字立即切换，给用户明确的点击反馈
            // （此前只有小图标切换，通知栏上几乎看不出来）
            val verb = when (state) {
                TaskState.RUNNING, TaskState.QUEUED -> "下载中"
                TaskState.PAUSED -> "已暂停"
                TaskState.FAILED -> "失败"
                else -> "下载中"
            }
            val text = buildString {
                append(activeCount).append(" 集").append(verb)
                if (state == TaskState.RUNNING && speed > 0) append(" · ").append(formatBytes(speed)).append("/s")
                if (total > 0) append(" · ").append(formatBytes(done)).append("/").append(formatBytes(total))
            }

            // 一个按钮承担 暂停 / 继续 / 重试 三态
            val (toggleIcon, toggleLabel) = when (state) {
                TaskState.RUNNING, TaskState.QUEUED -> R.drawable.ic_dl_pause to "暂停"
                TaskState.FAILED -> R.drawable.ic_dl_retry to "重试"
                else -> R.drawable.ic_dl_resume to "继续"
            }

            val n = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_tab_offline)
                .setContentTitle("TaoBox 离线缓存")
                .setContentText(text)
                .setContentIntent(content)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setSilent(true)
                .addAction(toggleIcon, toggleLabel, pending(context, ACTION_TOGGLE, key))
                .addAction(R.drawable.ic_dl_delete, "删除", pending(context, ACTION_DELETE, key))
                .apply {
                    when {
                        total > 0 -> setProgress(100, (done * 100 / total).toInt().coerceIn(0, 100), false)
                        state == TaskState.FAILED -> {
                            setProgress(0, 0, false)
                            setContentText("${text} · 点重试")
                        }
                        // 暂停时不转圈（转圈=还在动，误导）：静止等待
                        state == TaskState.PAUSED -> setProgress(0, 0, false)
                        else -> setProgress(0, 0, true)
                    }
                }
                .build()
            mgr.notify(NOTIFY_ID, n)
        }.onFailure { AppLog.e("DownloadNotifier", it) }
    }

    fun clear(context: Context) {
        runCatching {
            activeKey = null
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
