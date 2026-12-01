package com.github.avbox.osc.ui

import com.github.avbox.osc.bean.VodInfo
import com.github.avbox.osc.util.AppLog
import com.github.avbox.osc.util.HeaderGuard
import org.json.JSONObject

/**
 * 直链提取：把当前集的播放地址拼成可直接在浏览器 / IDM 使用的链接。
 * 带 header 的源会把 header 以 JSON 形式附在链接后面，IDM 可识别。
 */
object DirectLink {

    data class Result(val url: String, val headers: Map<String, String>) {
        fun toClipboardText(): String {
            if (headers.isEmpty()) return url
            val obj = JSONObject()
            headers.forEach { (k, v) -> obj.put(k, v) }
            return url + "\n\n请求头：\n" + obj.toString(2)
        }
    }

    fun currentEpisode(vod: VodInfo?): Result? {
        val info = vod ?: return null
        val list = info.seriesMap?.get(info.playFlag) ?: return null
        val series = list.getOrNull(info.playIndex) ?: return null
        val url = series.url?.takeIf { it.isNotBlank() } ?: return null
        val headers = runCatching {
            val bean = com.github.avbox.osc.api.ApiConfig.get().getSource(info.sourceKey)
            bean?.header.orEmpty().filterKeys { HeaderGuard.isSendable(it, "x") }
        }.getOrElse {
            AppLog.e("DirectLink", it)
            emptyMap()
        }
        return Result(url, headers)
    }


}
