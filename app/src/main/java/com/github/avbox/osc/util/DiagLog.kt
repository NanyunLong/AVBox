package com.github.avbox.osc.util

import android.os.Environment
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 独立的诊断日志：直接写外部存储，不依赖 logcat，也不受 R8 影响。
 * 路径：/sdcard/Android/data/<pkg>/files/diag.log
 */
object DiagLog {

    private val lock = Any()
    private var file: File? = null

    /** 诊断日志开关：默认关（安装后第一次打开即关），开时才写盘。 */
    fun isEnabled(): Boolean = KV.get(KVKeys.DIAG_LOG_ENABLED, false)

    fun setEnabled(enabled: Boolean) {
        KV.put(KVKeys.DIAG_LOG_ENABLED, enabled)
        if (!enabled) file = null
    }

    private fun file(): File? {
        file?.let { return it }
        val dir = try {
            AppContextHolder.context()?.getExternalFilesDir(null)
        } catch (t: Throwable) {
            null
        } ?: return null
        val f = File(dir, "diag.log")
        if (f.length() > 4L * 1024 * 1024) f.delete()
        file = f
        return f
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
        val f = file() ?: return
        val line = SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(Date()) +
            " " + level + "/" + tag + ": " + msg + "\n"
        synchronized(lock) {
            try {
                f.appendText(line)
            } catch (t: Throwable) {
            }
        }
    }
}
