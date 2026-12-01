package com.github.avbox.osc.data

import com.github.avbox.osc.util.KV
import com.github.avbox.osc.util.KVKeys

/**
 * 片头/片尾记忆：按「源 + 剧名」记录用户手动跳过的时长，
 * 下次播放同一部剧自动沿用，避免每集手动拖进度。
 */
object SkipMemory {

    private const val PREFIX = "skip.intro."
    private const val PREFIX_OUTRO = "skip.outro."

    fun introMs(sourceKey: String?, vodName: String): Long =
        KV.get(key(PREFIX, sourceKey, vodName), 0L)

    fun outroMs(sourceKey: String?, vodName: String): Long =
        KV.get(key(PREFIX_OUTRO, sourceKey, vodName), 0L)

    fun saveIntro(sourceKey: String?, vodName: String, ms: Long) {
        if (ms < MIN_MS || ms > MAX_MS) return
        KV.put(key(PREFIX, sourceKey, vodName), ms)
    }

    fun saveOutro(sourceKey: String?, vodName: String, ms: Long) {
        if (ms < MIN_MS || ms > MAX_MS) return
        KV.put(key(PREFIX_OUTRO, sourceKey, vodName), ms)
    }

    fun clear(sourceKey: String?, vodName: String) {
        KV.put(key(PREFIX, sourceKey, vodName), 0L)
        KV.put(key(PREFIX_OUTRO, sourceKey, vodName), 0L)
    }

    private fun key(prefix: String, sourceKey: String?, vodName: String): String =
        prefix + (sourceKey ?: "default") + "." + Integer.toHexString(vodName.hashCode())

    private const val MIN_MS = 3_000L

    private const val MAX_MS = 15L * 60L * 1000L
}
