package com.github.avbox.osc.download

import android.os.Handler
import android.os.Looper
import androidx.core.os.HandlerCompat
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future

/**
 * FongMi Download.java 的最小依赖集（从 catvod utils 移植）。
 * 只实现 FmDownload 实际用到的方法：Crypto.sha256 / Path.chmod / Path.requireSpace / Task.submit。
 */
object FmDeps {

    object Crypto {
        @JvmStatic
        fun sha256(value: String): String {
            val digest = MessageDigest.getInstance("SHA-256")
            val bytes = digest.digest(value.toByteArray(Charsets.UTF_8))
            val sb = StringBuilder(bytes.size * 2)
            for (b in bytes) {
                val v = b.toInt() and 0xFF
                sb.append("0123456789abcdef"[v ushr 4]).append("0123456789abcdef"[v and 0x0F])
            }
            return sb.toString()
        }
    }

    object Path {
        /** 让文件可读（FongMi 用它给 partial 设置权限），失败不致命。 */
        @JvmStatic
        fun chmod(file: File) {
            runCatching { file.setReadable(true, false) }
            runCatching { file.setWritable(true, false) }
        }

        /** 确保目录有足够剩余空间存放 length 字节，不足则抛 IOException。 */
        @JvmStatic
        fun requireSpace(directory: File, length: Long) {
            if (length <= 0) return
            val usable = directory.usableSpace
            if (usable in 1 until length) {
                throw IOException("Insufficient storage space: need $length, have $usable")
            }
        }
    }

    object Task {
        private val handler: Handler = HandlerCompat.createAsync(Looper.getMainLooper())
        private val executor: ExecutorService = Executors.newSingleThreadExecutor { r ->
            Thread(r, "fm-download").apply { isDaemon = true }
        }

        @JvmStatic
        fun submit(runnable: Runnable): Future<*> = executor.submit(runnable)

        @JvmStatic
        fun post(action: Runnable) {
            handler.post(action)
        }
    }
}
