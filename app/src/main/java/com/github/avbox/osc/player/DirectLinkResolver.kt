package com.github.avbox.osc.player

import com.github.avbox.osc.api.ApiConfig
import com.github.avbox.osc.bean.VodInfo
import com.github.avbox.osc.sourcedata.SourceViewModel
import com.github.avbox.osc.util.AppLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject

/**
 * 独立直链解析：不依赖播放器，单独向源请求一次播放信息，
 * 拿到真实 http 地址后返回。
 *
 * 播放、直链复制、离线缓存各自解析一次，避免共用一个会过期的一次性地址。
 */
object DirectLinkResolver {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    data class Resolved(
        val url: String,
        val headers: Map<String, String>,
    )

    /**
     * 解析某集的真实地址。
     * @param timeoutMs 单次解析超时
     */
    suspend fun resolve(
        vod: VodInfo?,
        playFlag: String? = null,
        playIndex: Int = -1,
        timeoutMs: Long = 20_000L,
    ): Resolved? {
        val info = vod ?: return null
        val flag = playFlag ?: info.playFlag
        val list = info.seriesMap?.get(flag) ?: return null
        val idx = if (playIndex >= 0) playIndex else info.playIndex
        val series = list.getOrNull(idx) ?: return null
        val rawUrl = series.url?.takeIf { it.isNotBlank() } ?: return null
        val sourceKey = info.sourceKey ?: return null

        // 已经是 http 地址，直接返回
        if (rawUrl.startsWith("http://") || rawUrl.startsWith("https://")) {
            val hdr = headersOf(sourceKey)
            if (!looksLikeParsePage(rawUrl)) return Resolved(rawUrl, hdr)
        }

        val vm = SourceViewModel()
        val progressKey = "$sourceKey|${info.id}|$flag|$idx"
        val result = withTimeoutOrNull(timeoutMs) {
            val job = scope.launch {
                runCatching {
                    vm.getPlay(sourceKey, flag, progressKey, rawUrl, null)
                }.onFailure { AppLog.e("DirectLinkResolver", it) }
            }
            val json = runCatching { vm.playResult.flow.first() }.getOrNull()
            job.cancel()
            json
        }
        if (result == null) {
            AppLog.i("DirectLinkResolver timeout for ${info.name} / ${series.name}")
            return null
        }
        return parseResult(result, sourceKey)
    }

    private fun parseResult(json: JSONObject, sourceKey: String): Resolved? {
        val msg = json.optString("msg", "")
        if (msg.isNotBlank()) {
            AppLog.i("DirectLinkResolver source msg: $msg")
            return null
        }
        // parse=1 表示返回的是需要再解析的页面，不是真实媒体地址
        if (json.optString("parse", "0") == "1") {
            AppLog.i("DirectLinkResolver: source returned parse page, not direct link")
            return null
        }
        val playUrl = json.optString("playUrl", "")
        val raw = json.opt("url")
        var url = when (raw) {
            is JSONArray -> raw.optString(0, "")
            null -> ""
            else -> raw.toString()
        }
        if (url.startsWith("[")) {
            url = runCatching { JSONArray(url).optString(0, "") }.getOrDefault("")
        }
        val combined = playUrl + url
        if (combined.isBlank()) return null
        if (!combined.startsWith("http://") && !combined.startsWith("https://")) {
            AppLog.i("DirectLinkResolver non-http result: ${combined.take(24)}")
            return null
        }
        val headers = HashMap<String, String>()
        json.optJSONObject("header")?.let { obj ->
            obj.keys().forEach { k -> headers[k] = obj.optString(k, "") }
        }
        if (headers.isEmpty()) headers.putAll(headersOf(sourceKey))
        return Resolved(combined, headers)
    }

    private fun headersOf(sourceKey: String?): Map<String, String> =
        runCatching {
            ApiConfig.get().getSource(sourceKey)?.header.orEmpty()
                .filterKeys { com.github.avbox.osc.util.HeaderGuard.isSendable(it, "x") }
        }.getOrElse { emptyMap() }

    /** 明显是解析页而不是媒体文件的地址。 */
    private fun looksLikeParsePage(url: String): Boolean {
        val lower = url.lowercase()
        if (lower.contains(".m3u8") || lower.contains(".mp4") || lower.contains(".ts")) return false
        if (lower.contains(".mpd") || lower.contains(".flv") || lower.contains(".mkv")) return false
        return lower.contains("/parse") || lower.contains("jx=") || lower.contains("/player/")
    }
}
