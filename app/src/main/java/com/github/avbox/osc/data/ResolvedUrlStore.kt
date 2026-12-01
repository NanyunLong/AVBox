package com.github.avbox.osc.data

import java.util.concurrent.ConcurrentHashMap

/**
 * 记录播放链路解析出的「真实播放地址」。
 *
 * 很多源返回的是加密推送码（NBY- / push:// / thunder:// / 纯 hex），
 * 只有走完整播放解析流程才能拿到可用的 http 直链。
 * 这里把解析结果缓存下来，供「直链复制」和「离线缓存」直接复用，
 * 避免重复解析或拿到不可用的原始码。
 */
object ResolvedUrlStore {

    private const val MAX_ENTRIES = 200

    private val map = ConcurrentHashMap<String, String>()

    fun keyOf(vodName: String?, episodeName: String?): String =
        "${vodName.orEmpty()}|${episodeName.orEmpty()}"

    fun put(vodName: String?, episodeName: String?, url: String?) {
        val u = url?.takeIf { it.startsWith("http://") || it.startsWith("https://") } ?: return
        if (map.size > MAX_ENTRIES) map.clear()
        map[keyOf(vodName, episodeName)] = u
    }

    fun get(vodName: String?, episodeName: String?): String? = map[keyOf(vodName, episodeName)]

    fun clear() = map.clear()
}
