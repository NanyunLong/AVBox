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

    private fun trustAllCertificates(): javax.net.ssl.X509TrustManager {
        return object : javax.net.ssl.X509TrustManager {
            override fun checkClientTrusted(chain: Array<java.security.cert.X509Certificate>, authType: String) {}
            override fun checkServerTrusted(chain: Array<java.security.cert.X509Certificate>, authType: String) {}
            override fun getAcceptedIssuers(): Array<java.security.cert.X509Certificate> = arrayOf()
        }
    }

    /**
     * 下载/解析共用 client：信任所有证书（很多小众 CDN/二次解析源证书主机名不匹配，
     * 严格校验会 SSLPeerUnverifiedException 直接拒掉，EasyBox/FongMi 都信任所有证书才能下）。
     * 长读超时，供分片下载用。
     */
    private val client: OkHttpClient = run {
        val trustManager = trustAllCertificates()
        val sslContext = javax.net.ssl.SSLContext.getInstance("TLS")
        sslContext.init(null, arrayOf<javax.net.ssl.TrustManager>(trustManager), java.security.SecureRandom())
        OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(60, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .retryOnConnectionFailure(true)
            .sslSocketFactory(sslContext.socketFactory, trustManager)
            .hostnameVerifier { _, _ -> true }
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
        client.newCall(request(url, headers)).execute().use { resp ->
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
            val n = body.byteStream().use { it.read(buf) }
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
