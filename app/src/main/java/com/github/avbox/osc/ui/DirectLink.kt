package com.github.avbox.osc.ui

import com.github.avbox.osc.bean.VodInfo
import com.github.avbox.osc.player.DirectLinkResolver
import com.github.avbox.osc.util.AppLog
import org.json.JSONObject

/**
 * 直链提取：独立向源解析一次当前集的真实地址。
 *
 * 不复用播放器的解析结果——那类地址往往一次一签、用过即失效，
 * 复制出去在浏览器 / IDM 里就变成 403。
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

    /** 单独解析当前集，成功返回可用的 http 直链。 */
    suspend fun resolveCurrent(vod: VodInfo?): Result? {
        val info = vod ?: return null
        val resolved = runCatching { DirectLinkResolver.resolve(info) }
            .onFailure { AppLog.e("DirectLink", it) }
            .getOrNull() ?: return null
        return Result(resolved.url, resolved.headers, true)
    }
}
