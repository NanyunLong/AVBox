package com.github.avbox.osc.net

import java.net.InetAddress
import java.util.concurrent.ConcurrentHashMap

/**
 * DNS 结果缓存：视频源常按域名拉分片，系统解析每次都有几十毫秒开销。
 * 命中缓存的解析结果直接返回，显著缩短首帧前的连接建立时间。
 */
class CachingDns(private val upstream: okhttp3.Dns) : okhttp3.Dns {

    override fun lookup(hostname: String): List<InetAddress> {
        val now = System.currentTimeMillis()
        val hit = cache[hostname]
        if (hit != null && now - hit.at < TTL_MS && hit.addrs.isNotEmpty()) {
            return hit.addrs
        }
        // 上游（DoH）慢或失败时，直接走系统 DNS，不让整条链路等 DoH 超时。
        // 上游失败也不再阻塞：超时返回空列表让调用方按 UnknownHost 处理。
        val resolved = try {
            upstream.lookup(hostname)
        } catch (e: Throwable) {
            try {
                okhttp3.Dns.SYSTEM.lookup(hostname)
            } catch (t: Throwable) {
                emptyList()
            }
        }
        if (resolved.isNotEmpty()) {
            if (cache.size > MAX_ENTRIES) cache.clear()
            cache[hostname] = Entry(resolved, now)
        }
        return resolved
    }

    private class Entry(val addrs: List<InetAddress>, val at: Long)

    companion object {
        private const val TTL_MS = 10L * 60L * 1000L
        private const val MAX_ENTRIES = 256
        private val cache = ConcurrentHashMap<String, Entry>()

        fun clear() = cache.clear()
    }
}
