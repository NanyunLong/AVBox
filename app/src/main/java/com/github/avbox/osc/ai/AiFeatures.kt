package com.github.avbox.osc.ai

import com.github.avbox.osc.util.AppLog
import com.github.avbox.osc.util.KV
import com.github.avbox.osc.util.KVKeys
import org.json.JSONArray
import org.json.JSONObject

/**
 * AI 能力总入口：配置 + 各项具体能力。
 *
 * 能力清单：
 *  - 换源判断（规则兜底）
 *  - 首页个性化推荐
 *  - 搜索智能重排
 *  - 播放失败诊断
 *  - 剧情简介/看点生成
 */
object AiFeatures {

    // ---------- 开关 ----------

    fun judgeSourceEnabled(): Boolean =
        KV.get(KVKeys.AI_JUDGE_SOURCE, true)

    fun recommendEnabled(): Boolean =
        KV.get(KVKeys.AI_RECOMMEND, false)

    fun searchRerankEnabled(): Boolean =
        KV.get(KVKeys.AI_SEARCH_RERANK, false)

    fun diagnoseEnabled(): Boolean =
        KV.get(KVKeys.AI_DIAGNOSE, true)

    fun summaryEnabled(): Boolean =
        KV.get(KVKeys.AI_SUMMARY, true)

    // ---------- 首页个性化推荐 ----------

    /**
     * 根据观看历史生成推荐剧名列表。
     * 返回空列表表示 AI 未启用或失败，调用方应回退到默认首页。
     */
    suspend fun recommendFromHistory(historyTitles: List<String>, count: Int = 10): List<String> {
        if (!AiClient.isReady() || !recommendEnabled()) return emptyList()
        if (historyTitles.isEmpty()) return emptyList()
        val prompt = buildString {
            append("我最近看过这些影视作品：\n")
            historyTitles.take(20).forEach { append("- ").append(it).append('\n') }
            append("\n请推荐 ").append(count).append(" 部风格相近、质量较高的作品。")
            append("要求：只输出 JSON 字符串数组，每项是作品名，不要包含任何解释、序号或标点。")
            append("如果某部我已经看过，不要推荐。")
        }
        val system = """你是影视推荐助手。根据用户的观看历史推荐同类优秀作品。
只输出 JSON 数组，例如 ["作品A","作品B"]，不要任何其他文字。"""
        val list = AiClient.chatList(prompt, system, 500)
        AppLog.i("AiFeatures recommend=${list.size}")
        return list.distinct().take(count)
    }

    // ---------- 搜索智能重排 ----------

    /**
     * 对搜索到的片名做智能排序：把最可能是用户想找的排前面。
     * 返回重排后的索引顺序；失败返回 null 表示保持原序。
     */
    suspend fun rerankSearch(query: String, titles: List<String>): List<Int>? {
        if (!AiClient.isReady() || !searchRerankEnabled()) return null
        if (titles.size <= 1) return null
        val prompt = buildString {
            append("用户搜索：").append(query).append("\n\n候选结果：\n")
            titles.forEachIndexed { i, t -> append(i).append(". ").append(t).append('\n') }
            append("\n请按「与搜索意图的相关度」从高到低排序，")
            append("只输出编号的 JSON 数组，例如 [3,0,5]。")
        }
        val system = "你是搜索排序助手。只输出 JSON 整数数组，不要解释。"
        val raw = AiClient.chat(prompt, system, 300) ?: return null
        return parseIntArray(raw, titles.size)
    }

    // ---------- 播放失败诊断 ----------

    /**
     * 根据错误信息给出人类可读的原因与建议。
     */
    suspend fun diagnosePlaybackError(
        vodName: String?,
        episode: String?,
        errorMsg: String,
        url: String?,
    ): String? {
        if (!AiClient.isReady() || !diagnoseEnabled()) return null
        val prompt = buildString {
            append("播放失败的影视：").append(vodName.orEmpty())
            if (!episode.isNullOrEmpty()) append(" ").append(episode)
            append("\n错误信息：").append(errorMsg.take(300))
            if (!url.isNullOrEmpty()) append("\n地址：").append(url.take(200))
            append("\n\n请用一句中文说明最可能的原因，并给出一条可操作的建议（如换源、换线路、清理缓存等）。")
            append("总字数不超过 60 字。")
        }
        return AiClient.chat(prompt, null, 200)?.takeIf { it.isNotBlank() }
    }

    // ---------- 剧情简介 / 看点 ----------

    /**
     * 为影片生成简短看点，用于详情页展示。
     */
    suspend fun summarize(vodName: String?, year: Int, type: String?, rawDesc: String?): String? {
        if (!AiClient.isReady() || !summaryEnabled()) return null
        val name = vodName?.takeIf { it.isNotBlank() } ?: return null
        val prompt = buildString {
            append("作品：").append(name)
            if (year > 0) append("（").append(year).append("）")
            if (!type.isNullOrBlank()) append(" 类型：").append(type)
            if (!rawDesc.isNullOrBlank()) append("\n原始简介：").append(rawDesc.take(500))
            append("\n\n请用 60 字以内概括这部作品的核心看点，不要剧透结局，不要分点。")
        }
        return AiClient.chat(prompt, null, 200)?.takeIf { it.isNotBlank() }
    }

    // ---------- 工具 ----------

    private fun parseIntArray(raw: String, size: Int): List<Int>? {
        val text = raw.trim()
            .removePrefix("```json").removePrefix("```")
            .removeSuffix("```")
            .trim()
        val start = text.indexOf('[')
        val end = text.lastIndexOf(']')
        if (start < 0 || end <= start) return null
        return runCatching {
            val arr = JSONArray(text.substring(start, end + 1))
            (0 until arr.length())
                .mapNotNull { i -> arr.opt(i)?.toString()?.toIntOrNull() }
                .filter { it in 0 until size }
                .distinct()
        }.getOrNull()
    }
}
