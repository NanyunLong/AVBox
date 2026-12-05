package com.github.avbox.osc.download

import com.github.avbox.osc.util.AppLog
import java.io.File
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.CancellationException
import java.util.concurrent.CompletionService
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorCompletionService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

data class HlsVariant(val url: String, val bandwidth: Long)

data class HlsSegment(val index: Int, val url: String, val keyLine: String?, val durationSec: Double = 0.0)

data class HlsPlaylist(
    val segments: List<HlsSegment>,
    val variants: List<HlsVariant>,
    val keyText: String?,
) {
    /** 播放列表声明的总时长（#EXTINF 之和），用于估算总字节数。 */
    val totalDurationSec: Double get() = segments.sumOf { it.durationSec }
}

class HlsDownloader(
    private val headers: Map<String, String>,
) {
    // HLS 分片并发基准（实际窗口在 download 里自适应到 24）。
    // 跟随设置里的「单任务下载线程」，改完立即生效；下限 8 保证不会太慢。
    private val concurrency: Int
        get() = com.github.avbox.osc.util.KV.get(
            com.github.avbox.osc.util.KVKeys.DOWNLOAD_THREADS,
            com.github.avbox.osc.util.KVKeys.DOWNLOAD_THREADS_DEFAULT,
        ).coerceIn(4, 16)

    fun isHls(url: String, contentType: String? = null): Boolean {
        val lower = url.lowercase()
        if (lower.contains(".m3u8")) return true
        return contentType?.contains("mpegurl", ignoreCase = true) == true
    }

    fun probeIsPlaylist(url: String): Boolean = HttpFetch.probeIsPlaylist(url, headers)

    fun parse(url: String, depth: Int = 0): HlsPlaylist {
        val text = fetchText(url)
        val lines = text.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        if (lines.isEmpty()) error("empty playlist")
        if (!lines.first().startsWith("#EXTM3U")) error("not a playlist")

        val variants = mutableListOf<HlsVariant>()
        lines.forEachIndexed { i, line ->
            if (line.startsWith("#EXT-X-STREAM-INF")) {
                val bw = Regex("BANDWIDTH=(\\d+)").find(line)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
                val next = lines.getOrNull(i + 1)
                if (next != null && !next.startsWith("#")) variants += HlsVariant(absolute(url, next), bw)
            }
        }
        if (variants.isNotEmpty() && depth < MAX_VARIANT_DEPTH) {
            val best = variants.maxByOrNull { it.bandwidth } ?: variants.first()
            return parse(best.url, depth + 1)
        }

        val segments = mutableListOf<HlsSegment>()
        var keyLine: String? = null
        var pendingKey: String? = null
        var pendingDuration = 0.0
        var idx = 0
        lines.forEach { line ->
            when {
                line.startsWith("#EXTINF:") -> {
                    pendingDuration = line.removePrefix("#EXTINF:").substringBefore(',').trim().toDoubleOrNull() ?: 0.0
                }
                line.startsWith("#EXT-X-KEY") -> pendingKey = line
                line.startsWith("#") -> Unit
                else -> {
                    segments += HlsSegment(idx++, absolute(url, line), pendingKey, pendingDuration)
                    pendingKey = null
                    pendingDuration = 0.0
                }
            }
        }
        if (segments.isEmpty()) error("no segments")
        keyLine = segments.firstOrNull { it.keyLine != null }?.keyLine
        return HlsPlaylist(segments, variants, keyLine)
    }

    /** 预估总字节数：分片逐个探测（前 5 个采样），失败按已测平均估算。 */
    fun estimateTotalBytes(playlist: HlsPlaylist): Long {
        val samples = playlist.segments.take(5)
        var sum = 0L
        var counted = 0
        for (seg in samples) {
            val len = HttpFetch.contentLength(seg.url, headers)
            if (len > 0) {
                sum += len
                counted++
            }
        }
        if (counted == 0) return -1L
        val avg = sum / counted
        return avg * playlist.segments.size
    }

    /** 探测整个视频的总大小：优先分片实测，失败用真实时长×码率估算。 */
    fun probeVideoTotalBytes(playlist: HlsPlaylist): Long {
        // 1) 分片采样（HEAD 被拒时用 GET Range 兜底）
        val samples = playlist.segments.take(5)
        var sum = 0L
        var counted = 0
        for (seg in samples) {
            val len = HttpFetch.contentLength(seg.url, headers)
            if (len <= 0) {
                val byGet = HttpFetch.contentLengthByGet(seg.url, headers)
                if (byGet > 0) { sum += byGet; counted++ }
            } else { sum += len; counted++ }
        }
        if (counted > 0) {
            val avg = sum / counted
            return avg * playlist.segments.size
        }
        // 2) 真实总时长 × 码率估算
        val totalDurationSec = playlist.totalDurationSec
        if (totalDurationSec > 0) {
            val bitrateBps = playlist.variants.maxByOrNull { it.bandwidth }?.bandwidth?.takeIf { it > 0 } ?: 1_500_000L
            val est = (totalDurationSec * bitrateBps / 8).toLong()
            if (est > 0) return est
        }
        // 3) 最后兜底：分片数 × 默认 6 秒 × 1.5Mbps
        val est = (playlist.segments.size * 6.0 * 1_500_000L / 8).toLong()
        return if (est > 0) est else -1L
    }

    /**
     * HLS 断点续传：resumeState 为进度文件（记录已连续完成的分片数）。
     * TS 按序写入，tmp 已写入部分 = 前 N 个分片的总和；校验一致才续传，否则从头。
     */
    fun download(
        playlist: HlsPlaylist,
        target: File,
        onProgress: (Long) -> Unit,
        isCanceled: () -> Boolean,
        resumeState: File? = null,
    ): Int {
        target.parentFile?.mkdirs()
        // 并发分片共享：AES-128 key 缓存必须线程安全（getOrPut 在 HashMap 上非原子）
        val keyCache = java.util.concurrent.ConcurrentHashMap<String, ByteArray>()
        val segments = playlist.segments
        if (segments.isEmpty()) return 0
        // 并发分片下载（对齐 EasyBox）：旧实现 for 循环串行逐个下，单连接慢。
        // 现在 N 线程并发取分片，主线程按 index 顺序写盘（TS 流必须有序）。
        // 线程池按最大窗口建（否则窗口涨了也没线程可用）
        val maxThreads = concurrency.coerceAtMost(16).coerceAtMost(segments.size)
        val workers = Executors.newFixedThreadPool(maxThreads)
        // 分片域名预解析：分片 URL 通常只有 1-3 个不同 host，预先并发解析好，
        // 避免每个分片请求都现做一次 DNS（DoH+系统DNS 竞速要几十毫秒）。
        val hosts = segments.mapNotNull { seg ->
            runCatching { java.net.URL(seg.url).host }.getOrNull()
        }.distinct()
        if (hosts.isNotEmpty()) {
            val dnsPool = java.util.concurrent.Executors.newFixedThreadPool(hosts.size)
            hosts.forEach { h ->
                dnsPool.submit {
                    // 用 App 的 DNS 链路（CustomDns：hosts 映射 + DoH 兜底），
                    // Dns.SYSTEM 解析不了部分 CDN 域名（如 zjcdn 系的 NXDOMAIN）
                    runCatching {
                        com.github.avbox.osc.net.HttpClients.itvClient()?.dns?.lookup(h)
                            ?: okhttp3.Dns.SYSTEM.lookup(h)
                    }
                }
            }
            dnsPool.shutdown()
            dnsPool.awaitTermination(3, java.util.concurrent.TimeUnit.SECONDS)
        }
        val completion = ExecutorCompletionService<Result>(workers)
        // 断点续传：状态文件格式 "分片数|首片URL指纹|已连续完成数"。
        // playlist 变化（分片数/首片不同）则视为不可续传，从头下。
        var startIdx = 0
        if (resumeState != null && resumeState.exists() && target.exists() && target.length() > 0) {
            // 状态格式：分片数|首片URL指纹|已连续完成分片数|已写入字节数
            // 完整性关键：已写字节数必须与 tmp 实际长度一致，否则 = 中间有重复/缺块，
            // 拼接出来是错位文件（播放花屏）——直接从头重下，绝不续拼
            val parts = runCatching { resumeState.readText().trim().split("|") }.getOrDefault(emptyList())
            val savedSegs = parts.getOrNull(0)?.toIntOrNull() ?: 0
            val savedFp = parts.getOrNull(1) ?: ""
            val savedContig = parts.getOrNull(2)?.toLongOrNull() ?: 0L
            val savedBytes = parts.getOrNull(3)?.toLongOrNull() ?: -1L
            val fp = runCatching {
                java.security.MessageDigest.getInstance("MD5")
                    .digest((segments.size.toString() + "|" + segments.first().url).toByteArray())
                    .joinToString("") { "%02x".format(it) }.take(16)
            }.getOrDefault("")
            val bytesMatch = savedBytes == target.length()
            if (savedSegs == segments.size && savedFp == fp && savedContig in 1 until segments.size && bytesMatch) {
                startIdx = savedContig.toInt()
                com.github.avbox.osc.util.DiagLog.i(
                    "CACHE",
                    "hls resume from idx=$startIdx bytes=$savedBytes tmpLen=${target.length()}",
                )
            } else {
                com.github.avbox.osc.util.DiagLog.i(
                    "CACHE",
                    "hls resume invalid: segsMatch=${savedSegs == segments.size} fpMatch=${savedFp == fp} " +
                        "bytesMatch=$bytesMatch (saved=$savedBytes tmp=${target.length()}) restart",
                )
            }
        }
        com.github.avbox.osc.util.DiagLog.i("CACHE", "hls concurrent download start segments=${segments.size} threads=$maxThreads startIdx=$startIdx")
        val total = AtomicLong(0L)
        var lastProgress = 0L
        var lastProgressTs = 0L
        try {
        java.io.FileOutputStream(target, startIdx > 0).buffered().use { out ->
            if (startIdx > 0) {
                // append 模式从文件尾续写；总进度从已写入字节数起步
                total.addAndGet(target.length())
                onProgress(total.get())
            }
            var nextWrite = startIdx
            var skipped = 0
            // 自适应并发窗口：
            // - 失败变多说明被 CDN 限流 → 收缩（保底 4）
            // - 持续成功说明服务器扛得住 → 逐步扩容（上限 maxWindow），否则永远卡在初始 8，
            //   慢源只能跑出源本身限速（实测同源 HTTP/1.1 16 并发 12MB/s vs 8 并发 14MB/s，
            //   而默认 HTTP/2 多路复用只有 6MB/s）
            // 初始窗口跟随设置「单任务下载线程」，上限 16（与直链一致）。
            // 慢源靠多连接提速（实测 4 线程=一两兆、8 线程=翻倍），但不能超过用户设定上限。
            var window = concurrency
            val maxWindow = 16
            var sinceGrow = 0
            val pending = HashMap<Int, Future<Result>>()
            // 提交起点与续传起点对齐：startIdx>0 时若仍从 0 提交，主循环 remove(nextWrite=startIdx)
            // 会取不到 Future → NPE（暂停继续必失败的根因）
            var submitted = startIdx
            while (nextWrite < segments.size || pending.isNotEmpty()) {
                if (isCanceled()) return -1
                // 补满并发窗口
                while (submitted < segments.size && pending.size < window) {
                    val seg = segments[submitted]
                    val future = completion.submit { fetchSegmentBytes(seg, keyCache) }
                    pending[submitted] = future
                    submitted++
                }
                // 只等下一个该写的分片（按序），其余在后台并发取。
                // 单片 5 次重试仍失败（或超时）时跳过该片继续，避免个别坏片拖死整单（实测 0B/1.5M 卡死）。
                com.github.avbox.osc.util.DiagLog.i("CACHE", "hls waiting idx=$nextWrite submitted=$submitted window=$window")
                val result = try {
                    // 安全取：理论上 submitted 循环保证 pending 覆盖 nextWrite，
                    // 防御性处理避免任何不一致直接 NPE 崩任务
                    pending.remove(nextWrite)?.get() ?: throw IllegalStateException(
                        "future missing for idx=$nextWrite submitted=$submitted",
                    )
                } catch (e: java.util.concurrent.ExecutionException) {
                    com.github.avbox.osc.util.DiagLog.i("CACHE", "hls skip idx=$nextWrite reason=${e.cause?.message?.take(80)}")
                    null
                } catch (e: CancellationException) {
                    throw e
                }
                if (isCanceled()) return -1
                nextWrite++
                if (result == null) {
                    skipped++
                    // 不收缩并发：单片失败已由 fetchSegmentBytes 内部重试 5 次，
                    // 这里再把窗口降到 4 会让慢源永久只有一两兆（实测 4 线程=慢源水平，
                    // 8 线程直接翻倍）。保持窗口，靠单片重试扛掉偶发失败。
                    continue
                }
                // 持续成功就扩容：服务器扛得住就多开连接
                if (++sinceGrow >= 12 && window < maxWindow) {
                    window = (window + 4).coerceAtMost(maxWindow)
                    sinceGrow = 0
                    com.github.avbox.osc.util.DiagLog.i("CACHE", "hls grow concurrency to $window")
                }
                out.write(result.data)
                val now = total.addAndGet(result.data.size.toLong())
                // 断点续传状态：每片完成即落盘（~60B/次，量级无害）。
                // 字节数与分片数同时记录，恢复时二者必须与 tmp 实际长度/playlist 双重吻合才续传
                if (resumeState != null) {
                    runCatching {
                        val fp = java.security.MessageDigest.getInstance("MD5")
                            .digest((segments.size.toString() + "|" + segments.first().url).toByteArray())
                            .joinToString("") { "%02x".format(it) }.take(16)
                        resumeState.writeText("${segments.size}|$fp|${nextWrite + 1}|$now")
                    }
                }
                if (now - lastProgress > 1_048_576L || System.currentTimeMillis() - lastProgressTs > 500) {
                    lastProgress = now
                    lastProgressTs = System.currentTimeMillis()
                    onProgress(now)
                    com.github.avbox.osc.util.DiagLog.i("CACHE", "hls progress written=$now seg=${nextWrite - 1}/${segments.size} skipped=$skipped")
                }
            }
            onProgress(total.get())
            if (resumeState != null) runCatching { resumeState.delete() }
            if (skipped > 0) {
                com.github.avbox.osc.util.DiagLog.i("CACHE", "hls done with $skipped skipped of ${segments.size}")
            }
            return skipped
        }
        } finally {
            workers.shutdownNow()
        }
    }

    private class Result(val data: ByteArray)

    /** 取单个分片（含 AES-128 解密）。重试 5 次、退避 0.5s/1s/2s/4s 递增，尽量把暂时性失败救回来。 */
    private fun fetchSegmentBytes(seg: HlsSegment, keyCache: MutableMap<String, ByteArray>): Result {
        var lastErr: Throwable? = null
        repeat(5) { attempt ->
            if (attempt > 0) Thread.sleep(500L shl (attempt - 1))
            runCatching {
                var data = HttpFetch.bytesHls(seg.url, headers)
                val key = seg.keyLine
                if (key != null) {
                    val method = Regex("METHOD=([A-Za-z0-9-]+)").find(key)?.groupValues?.get(1) ?: "NONE"
                    if (method.equals("AES-128", ignoreCase = true)) {
                        val uri = Regex("URI=\"([^\"]+)\"").find(key)?.groupValues?.get(1)
                        val ivHex = Regex("IV=0x([0-9A-Fa-f]+)").find(key)?.groupValues?.get(1)
                        if (uri != null) {
                            val keyUrl = absolute(seg.url, uri)
                            val keyBytes = keyCache.getOrPut(keyUrl) { fetchBytes(keyUrl) }
                            data = decryptAes128(data, keyBytes, ivHex, seg.index)
                        }
                    }
                }
                return Result(data)
            }.onFailure { err ->
                lastErr = err
                AppLog.i("hls seg fail attempt=$attempt idx=${seg.index} code=${err.message?.take(80)} url=${seg.url.take(90)}")
            }
        }
        throw lastErr ?: IllegalStateException("segment fetch failed")
    }

    private fun decryptAes128(data: ByteArray, key: ByteArray, ivHex: String?, index: Int): ByteArray {
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        val iv = if (ivHex != null) hexToBytes(ivHex) else defaultIv(index)
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
        return cipher.doFinal(data)
    }

    private fun defaultIv(index: Int): ByteArray {
        val iv = ByteArray(16)
        var v = index.toLong()
        for (i in 15 downTo 0) {
            iv[i] = (v and 0xFF).toByte()
            v = v shr 8
        }
        return iv
    }

    private fun hexToBytes(hex: String): ByteArray {
        val clean = if (hex.length % 2 == 0) hex else "0$hex"
        return ByteArray(clean.length / 2) { i ->
            clean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
    }

    fun fetchText(url: String): String = HttpFetch.text(url, headers)

    fun fetchBytes(url: String): ByteArray = HttpFetch.bytes(url, headers)

    private fun absolute(base: String, ref: String): String {
        if (ref.startsWith("http://") || ref.startsWith("https://")) return ref
        return try {
            URL(URL(base), ref).toString()
        } catch (t: Throwable) {
            AppLog.e("Hls", t)
            ref
        }
    }

    companion object {
        private const val MAX_VARIANT_DEPTH = 3
        fun fingerprint(text: String): String {
            val md = MessageDigest.getInstance("MD5")
            return md.digest(text.toByteArray()).joinToString("") { "%02x".format(it) }
        }
    }
}
