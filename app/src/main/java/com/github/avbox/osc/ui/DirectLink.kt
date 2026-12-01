package com.github.avbox.osc.ui

import com.github.avbox.osc.bean.VodInfo
import com.github.avbox.osc.util.AppLog
import com.github.avbox.osc.util.HeaderGuard
import org.json.JSONObject

/**
 * 直链提取：把当前集播放地址转成可直接在浏览器 / IDM 使用的链接。
 *
 * 部分源返回的是加密推送码（NBY- / push:// / thunder:// / 纯十六进制串），
 * 这类地址必须先用迅雷解析器还原成 http 直链，否则复制出去无法使用。
 */
object DirectLink {

    data class Result(
        val url: String,
        val headers: Map<String, String>,
        val decrypted: Boolean = false,
    ) {
        fun toClipboardText(): String {
            val sb = StringBuilder(url)
            if (headers.isNotEmpty()) {
                val obj = JSONObject()
                headers.forEach { (k, v) -> obj.put(k, v) }
                sb.append("\n\n请求头：\n").append(obj.toString(2))
            }
            return sb.toString()
        }
    }

    fun currentEpisode(vod: VodInfo?): Result? {
        val info = vod ?: return null
        val list = info.seriesMap?.get(info.playFlag) ?: return null
        val series = list.getOrNull(info.playIndex) ?: return null
        val raw = series.url?.takeIf { it.isNotBlank() } ?: return null
        // 播放链路已经解析出的真实地址优先（NBY- 之类推送码只有它能解开）
        val resolved = com.github.avbox.osc.data.ResolvedUrlStore.get(info.name, series.name)
        if (resolved != null) {
            val headers0 = runCatching {
                com.github.avbox.osc.api.ApiConfig.get().getSource(info.sourceKey)
                    ?.header.orEmpty()
                    .filterKeys { HeaderGuard.isSendable(it, "x") }
            }.getOrElse { emptyMap() }
            return Result(resolved, headers0, true)
        }
        val headers = runCatching {
            com.github.avbox.osc.api.ApiConfig.get().getSource(info.sourceKey)
                ?.header.orEmpty()
                .filterKeys { HeaderGuard.isSendable(it, "x") }
        }.getOrElse {
            AppLog.e("DirectLink", it)
            emptyMap()
        }
        val resolved = resolve(raw)
        return Result(resolved.first, headers, resolved.second)
    }

    /** 需要解密还原的地址特征。 */
    fun needsDecrypt(url: String): Boolean {
        val lower = url.lowercase()
        if (lower.startsWith("http://") || lower.startsWith("https://")) return false
        if (lower.startsWith("magnet:") || lower.startsWith("ed2k://")) return false
        return true
    }

    private fun resolve(url: String): Pair<String, Boolean> {
        if (!needsDecrypt(url)) return url to false
        val decrypted = runCatching {
            com.xunlei.downloadlib.XLDownloadManager.getInstance().parserThunderUrl(url)
        }.getOrNull()
        if (!decrypted.isNullOrBlank() && decrypted.startsWith("http")) {
            AppLog.i("DirectLink decrypted: ${url.take(16)}... -> ${decrypted.take(60)}...")
            return decrypted to true
        }
        return url to false
    }
}
