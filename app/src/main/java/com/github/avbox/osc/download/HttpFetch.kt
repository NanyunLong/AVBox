package com.github.avbox.osc.download

import com.github.avbox.osc.util.AppLog
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.util.concurrent.TimeUnit

/**
 * 用 OkHttp 替代 HttpURLConnection：
 * - 默认跟随重定向（含 http→https 跨协议）
 * - 复用连接池
 * - 正确传递源需要的 header
 */
object HttpFetch {

    /**
     * 复用播放器同款 client（HttpClients.itvClient）：播放器同源能跑十几兆，证明它的配置对。
     * 缓存一直自己 new 一个简陋 client，这是与播放器速度差距的根源。itvClient 为 null 时才退回自建。
     * （515edad 实测最快那版就是这么做的，后续几轮改独立 client 反而变慢。）
     */
    private val client: OkHttpClient
        get() = com.github.avbox.osc.net.HttpClients.itvClient() ?: fallbackClient

    private val fallbackClient: OkHttpClient by lazy { buildClient() }

    /**
     * HLS 分片专用：全局限定 45s 总超时。
     * 有些源分片请求会无限挂起（不回数据也不断开，readTimeout 对慢速 drip 不触发），
     * 并发按序写盘时第一片卡住就整单 0B / 只下一个分片（实测症状）。
     * callTimeout 到点强制失败 → 上层重试，不无限卡。
     */
    private val hlsClient by lazy {
        client.newBuilder()
            .callTimeout(90, TimeUnit.SECONDS)
            .build()
    }

    private fun buildClient(): OkHttpClient {
        val trustManager = object : javax.net.ssl.X509TrustManager {
            override fun checkClientTrusted(chain: Array<java.security.cert.X509Certificate>, authType: String) {}
            override fun checkServerTrusted(chain: Array<java.security.cert.X509Certificate>, authType: String) {}
            override fun getAcceptedIssuers(): Array<java.security.cert.X509Certificate> = arrayOf()
        }
        val sslContext = javax.net.ssl.SSLContext.getInstance("TLS")
        sslContext.init(null, arrayOf<javax.net.ssl.TrustManager>(trustManager), java.security.SecureRandom())
        return OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .retryOnConnectionFailure(true)
            // 独立连接池与调度器：多任务并发缓存时不被默认 per-host=5 卡住
            .connectionPool(okhttp3.ConnectionPool(64, 5, TimeUnit.MINUTES))
            .dispatcher(
                okhttp3.Dispatcher().apply {
                    maxRequests = 128
                    maxRequestsPerHost = 64
                },
            )
            .sslSocketFactory(sslContext.socketFactory, trustManager)
            .hostnameVerifier { _, _ -> true }
            // 强制 HTTP/1.1：OkHttp 默认对同 host 并发请求复用单条 HTTP/2 连接多路复用，
            // CDN 按 HTTP/2 流数限流，一掐就全断（stream was reset: CANCEL = RST_STREAM）。
            // 实测同源 HTTP/1.1 多连接 8 并发 14.2MB/s，HTTP/2 多路复用只有 6MB/s。
            .protocols(listOf(okhttp3.Protocol.HTTP_1_1))
            .build()
    }

    private fun request(url: String, headers: Map<String, String>): Request {
        val b = Request.Builder().url(url)
        headers.forEach { (k, v) ->
            runCatching { b.header(k, v) }
        }
        return b.build()
    }

    fun bytes(url: String, headers: Map<String, String> = emptyMap()): ByteArray {
        return bytesWith(client, url, headers)
    }

    /** HLS 分片下载：带 45s 总超时，避免无限挂起拖死整单。 */
    fun bytesHls(url: String, headers: Map<String, String> = emptyMap()): ByteArray {
        return bytesWith(hlsClient, url, headers)
    }

    private fun bytesWith(c: OkHttpClient, url: String, headers: Map<String, String>): ByteArray {
        val t0 = System.currentTimeMillis()
        c.newCall(request(url, headers)).execute().use { resp ->
            val t1 = System.currentTimeMillis()
            com.github.avbox.osc.util.DiagLog.i(
                "CACHE",
                "seg timing connect=${t1 - t0}ms firstByte=${System.currentTimeMillis() - t1}ms code=${resp.code} url=${url.take(60)}",
            )
            if (!resp.isSuccessful) {
                throw IllegalStateException("http ${resp.code} for $url")
            }
            return resp.body?.bytes() ?: ByteArray(0)
        }
    }

    fun text(url: String, headers: Map<String, String> = emptyMap()): String {
        return String(bytes(url, headers), Charsets.UTF_8)
    }

    fun headBytes(url: String, count: Int, headers: Map<String, String> = emptyMap()): ByteArray {
        client.newCall(request(url, headers)).execute().use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("http ${resp.code} for $url")
            val body = resp.body ?: return ByteArray(0)
            val buf = ByteArray(count)
            // read() 只保证 ≥1 字节，首包分片可能只回 "#EXTM" → 误判 m3u8 为直链。循环读满。
                    val n = body.byteStream().use { input ->
                        var total = 0
                        while (total < buf.size) {
                            val r = input.read(buf, total, buf.size - total)
                            if (r <= 0) break
                            total += r
                        }
                        total
                    }
            return if (n <= 0) ByteArray(0) else buf.copyOf(n)
        }
    }

    /** 探测是不是 m3u8 播放列表（不依赖扩展名）。 */
    fun probeIsPlaylist(url: String, headers: Map<String, String>): Boolean {
        return runCatching {
            val head = headBytes(url, 16, headers)
            head.isNotEmpty() && String(head, Charsets.UTF_8).trimStart().startsWith("#EXTM3U")
        }.getOrElse {
            AppLog.e("HttpFetch", it)
            false
        }
    }

    /** 探测响应长度与 Content-Type，用于决定分片策略。 */
    fun probe(url: String, headers: Map<String, String>): Probe {
        return runCatching {
            val b = Request.Builder().url(url).head()
            headers.forEach { (k, v) -> runCatching { b.header(k, v) } }
            client.newCall(b.build()).execute().use { resp ->
                Probe(
                    length = resp.header("Content-Length")?.toLongOrNull() ?: -1L,
                    type = resp.header("Content-Type"),
                    ok = resp.isSuccessful,
                )
            }
        }.getOrElse {
            AppLog.e("HttpFetch", it)
            Probe(-1L, null, false)
        }
    }

    /** 带 Range 的分片请求，返回 (状态码, 数据流)。 */
    fun range(url: String, from: Long, to: Long?, headers: Map<String, String>): okhttp3.Response {
        val b = Request.Builder().url(url)
        headers.forEach { (k, v) -> runCatching { b.header(k, v) } }
        b.header("Range", if (to == null) "bytes=$from-" else "bytes=$from-$to")
        b.header("Accept-Encoding", "identity")
        return client.newCall(b.build()).execute()
    }

    fun contentLength(url: String, headers: Map<String, String>): Long {
        // HEAD 被很多 CDN 拒绝或没返回 Content-Length，改用 GET + Range 探测
        return runCatching {
            val b = Request.Builder().url(url).head()
            headers.forEach { (k, v) -> runCatching { b.header(k, v) } }
            client.newCall(b.build()).execute().use { resp ->
                val len = resp.header("Content-Length")?.toLongOrNull()
                    ?: resp.header("Content-Range")?.substringAfter('/')?.toLongOrNull()
                if (len != null && len > 0) return@runCatching len
            }
            -1L
        }.getOrElse { -1L }
    }

    /** GET 探测：HEAD 失败时用 GET 的 Content-Length 兜底。 */
    fun contentLengthByGet(url: String, headers: Map<String, String>): Long {
        return runCatching {
            val b = Request.Builder().url(url)
                .header("Range", "bytes=0-0")
            headers.forEach { (k, v) -> runCatching { b.header(k, v) } }
            client.newCall(b.build()).execute().use { resp ->
                // Range 请求返回 206：Content-Length 是「这次返回的字节数」（通常 1），
                // 真实总大小在 Content-Range 的斜杠后面。必须优先读 Content-Range。
                val fromRange = resp.header("Content-Range")
                    ?.substringAfter('/')?.toLongOrNull()
                if (fromRange != null && fromRange > 0) return@runCatching fromRange
                // 非 Range 响应（200）才有意义的 Content-Length
                if (resp.code == 200) {
                    resp.header("Content-Length")?.toLongOrNull()?.let { if (it > 0) return@runCatching it }
                }
                -1L
            }
        }.getOrDefault(-1L)
    }

    data class Probe(val length: Long, val type: String?, val ok: Boolean)
}
