package com.github.avbox.osc.util

import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.LinkedBlockingQueue

/**
 * 独立的诊断日志：直接写外部存储，不依赖 logcat，也不受 R8 影响。
 * 路径：/sdcard/Android/data/<pkg>/files/diag.log
 *
 * 异步写盘：调用线程（含 UI 主线程/触摸手势路径）只入队，实际 open/write 由单独
 * 守护线程做。之前同步 appendText 每条日志都 open/close 文件，搜索 32 线程 +
 * 每次触摸写日志会把 UI 线程卡住，是"加载/滑动发涩"的来源之一。
 */
object DiagLog {

    private val queue = LinkedBlockingQueue<String>(16384)
    private var writer: Thread? = null

    @Volatile
    private var enabled: Boolean? = null

    /** 诊断日志开关：默认关。首次读取后缓存，避免每条日志读一次 KV。 */
    fun isEnabled(): Boolean {
        enabled?.let { return it }
        val v = runCatching { KV.get(KVKeys.DIAG_LOG_ENABLED, false) }.getOrDefault(false)
        enabled = v
        return v
    }

    fun setEnabled(value: Boolean) {
        enabled = value
        runCatching { KV.put(KVKeys.DIAG_LOG_ENABLED, value) }
        if (!value) queue.clear()
    }

    private fun file(): File? {
        val dir = try {
            AppContextHolder.context()?.getExternalFilesDir(null)
        } catch (t: Throwable) {
            null
        } ?: return null
        val f = File(dir, "diag.log")
        if (f.length() > 4L * 1024 * 1024) f.delete()
        return f
    }

    private fun ensureWriter() {
        if (writer != null) return
        synchronized(this) {
            if (writer != null) return
            writer = Thread({
                while (true) {
                    val line = try {
                        queue.take()
                    } catch (e: InterruptedException) {
                        break
                    }
                    runCatching { file()?.appendText(line) }
                }
            }, "diag-log").apply {
                isDaemon = true
                start()
            }
        }
    }

    fun d(tag: String, msg: String) {
        write("D", tag, msg)
    }

    @JvmStatic
    fun i(tag: String, msg: String) {
        write("I", tag, msg)
    }

    fun e(tag: String, msg: String, tr: Throwable? = null) {
        write("E", tag, msg + (tr?.let { " | " + it.javaClass.simpleName + ": " + it.message } ?: ""))
    }

    private fun write(level: String, tag: String, msg: String) {
        if (!isEnabled()) return
        ensureWriter()
        val line = SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(Date()) +
            " " + level + "/" + tag + ": " + msg + "\n"
        // 队列满就丢弃，绝不阻塞调用线程（日志不能拖慢业务）
        queue.offer(line)
    }
}
