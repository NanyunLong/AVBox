package com.github.avbox.osc.ai

import com.github.avbox.osc.util.AppLog
import org.json.JSONArray
import org.json.JSONObject

/**
 * AI 辅助判断：换源时哪些候选和当前影片是同一部。
 * 规则引擎先筛，规则拿不准的交给 AI 二次确认。
 */
object AiSourceJudge {

    private const val SYSTEM = """你是一个影视资源匹配助手。
用户会给出一个「目标影片」和一批「候选影片」，你需要判断每个候选是否与目标是同一部作品。
判断依据：剧名、季数、年份、版本类型（剧场版/特别篇/真人版/动画版等）。
规则：
- 剧名必须实质相同（忽略画质、语言、标点差异）
- 季数不同则不是同一部（第一季可等同于未标季）
- 剧场版、特别篇、真人版、动画版必须类型一致
- 年份不同且都是明确的年份时，不是同一部
只输出一个 JSON 数组，包含所有匹配的候选编号（整数），不要任何解释。没有匹配就输出 []。"""

    /**
     * @param target  目标影片描述，如 "仙逆 (2023) 第1季"
     * @param candidates 候选列表，每项是 "编号|标题|年份"
     * @return 匹配的候选编号集合；AI 不可用或失败时返回 null 表示「未判断」
     */
    suspend fun match(target: String, candidates: List<String>): Set<Int>? {
        if (!AiClient.isReady()) return null
        if (candidates.isEmpty()) return emptySet()
        val prompt = buildString {
            append("目标影片：").append(target).append("\n\n候选影片：\n")
            candidates.forEachIndexed { i, c -> append(i).append(". ").append(c).append('\n') }
            append("\n请输出匹配的编号 JSON 数组。")
        }
        val raw = AiClient.chat(prompt, SYSTEM, 400) ?: return null
        AppLog.i("AiSourceJudge raw=${raw.take(120)}")
        return parseIndexes(raw, candidates.size)
    }

    private fun parseIndexes(raw: String, size: Int): Set<Int> {
        val text = raw.trim()
            .removePrefix("```json").removePrefix("```")
            .removeSuffix("```")
            .trim()
        val start = text.indexOf('[')
        val end = text.lastIndexOf(']')
        if (start < 0 || end <= start) return emptySet()
        return runCatching {
            val arr = JSONArray(text.substring(start, end + 1))
            (0 until arr.length())
                .mapNotNull { i -> arr.opt(i)?.toString()?.toIntOrNull() }
                .filter { it in 0 until size }
                .toSet()
        }.getOrDefault(emptySet())
    }

    /** 测试连通性：发一句最短的话，返回是否成功。 */
    suspend fun test(): Boolean {
        val r = AiClient.chat("回复 OK", null, 8)
        return !r.isNullOrBlank()
    }

    /** 让 AI 生成个性化推荐关键词，用于首页搜索。 */
    suspend fun recommendKeywords(historyTitles: List<String>, count: Int = 8): List<String> {
        if (!AiClient.isReady()) return emptyList()
        if (historyTitles.isEmpty()) return emptyList()
        val prompt = buildString {
            append("我看过这些影视：").append(historyTitles.take(15).joinToString("、")).append("。\n")
            append("请推荐 ").append(count).append(" 部我可能喜欢的同类影视，")
            append("只输出 JSON 字符串数组，每项是剧名，不要解释。")
        }
        return AiClient.chatList(prompt, null, 400)
    }

    /** 把结构化候选拼成给 AI 看的文本。 */
    fun describe(index: Int, name: String?, year: Int, season: Int, edition: String): String {
        val sb = StringBuilder()
        sb.append(index).append('|').append(name.orEmpty())
        if (year > 0) sb.append(" (").append(year).append(')')
        if (season > 0) sb.append(" 第").append(season).append("季")
        if (edition.isNotEmpty()) sb.append(" [").append(edition).append(']')
        return sb.toString()
    }
}
