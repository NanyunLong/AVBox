package com.github.avbox.osc.download

import com.github.avbox.osc.util.AppLog
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

data class HlsVariant(val url: String, val bandwidth: Long)

data class HlsSegment(val index: Int, val url: String, val keyLine: String?)

data class HlsPlaylist(
    val segments: List<HlsSegment>,
    val variants: List<HlsVariant>,
    val keyText: String?,
)

class HlsDownloader(private val headers: Map<String, String>) {

    fun isHls(url: String, contentType: String? = null): Boolean {
        val lower = url.lowercase()
        if (lower.contains(".m3u8")) return true
        return contentType?.contains("mpegurl", ignoreCase = true) == true
    }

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
        var idx = 0
        lines.forEach { line ->
            when {
                line.startsWith("#EXT-X-KEY") -> pendingKey = line
                line.startsWith("#") -> Unit
                else -> {
                    segments += HlsSegment(idx++, absolute(url, line), pendingKey)
                    pendingKey = null
                }
            }
        }
        if (segments.isEmpty()) error("no segments")
        keyLine = segments.firstOrNull { it.keyLine != null }?.keyLine
        return HlsPlaylist(segments, variants, keyLine)
    }

    /**
     * 下载全部分片并按序拼接到 [target]，AES-128 加密流自动解密。
     * 已存在完整产物时直接复用。
     */
    fun download(playlist: HlsPlaylist, target: File, onProgress: (Long) -> Unit, isCanceled: () -> Boolean) {
        target.parentFile?.mkdirs()
        val keyCache = HashMap<String, ByteArray>()
        var total = 0L
        target.outputStream().buffered().use { out ->
            for (seg in playlist.segments) {
                if (isCanceled()) return
                var data = fetchBytes(seg.url)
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
                out.write(data)
                total += data.size
                onProgress(total.toLong())
            }
        }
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

    fun fetchText(url: String): String = String(fetchBytes(url), Charsets.UTF_8)

    /** 探测地址是不是 m3u8 播放列表（不依赖扩展名，很多源用 .php?url= 之类）。 */
    fun probeIsPlaylist(url: String): Boolean {
        return runCatching {
            val conn = URL(url).openConnection() as HttpURLConnection
            conn.connectTimeout = 10000
            conn.readTimeout = 10000
            conn.instanceFollowRedirects = true
            headers.forEach { (k, v) -> runCatching { conn.setRequestProperty(k, v) } }
            try {
                if (conn.responseCode !in 200..299) return@runCatching false
                val head = conn.inputStream.use { input ->
                    val buf = ByteArray(16)
                    val n = input.read(buf)
                    if (n <= 0) "" else String(buf, 0, n, Charsets.UTF_8)
                }
                head.trimStart().startsWith("#EXTM3U")
            } finally {
                runCatching { conn.disconnect() }
            }
        }.getOrDefault(false)
    }

    fun fetchBytes(url: String): ByteArray {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 15000
        conn.readTimeout = 30000
        conn.instanceFollowRedirects = true
        headers.forEach { (k, v) -> runCatching { conn.setRequestProperty(k, v) } }
        try {
            val code = conn.responseCode
            if (code !in 200..299) error("http $code for $url")
            return conn.inputStream.use { it.readBytes() }
        } finally {
            runCatching { conn.disconnect() }
        }
    }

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
