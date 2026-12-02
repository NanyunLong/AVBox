package com.github.avbox.osc.bean

/**
 * 弹幕搜索结果清洗：把「【qq】 仙逆 第1话 离乡」这类原始标题
 * 拆成「剧集名 / 集数 / 来源」三段，便于按集数排序与分组展示。
 */
object DanmuTitleUtil {

    // 第3集 / 第03话 / 第十二集
    private val P_EP_CN = Regex("第\\s*([0-9]{1,4}|[一二三四五六七八九十]{1,3})\\s*[集话話回期章篇]")
    // 03集 / 12话（无「第」字）
    private val P_EP_SUFFIX = Regex("([0-9]{1,4})\\s*[集话話回期章篇]")
    // EP03 / E12
    private val P_EP_EN = Regex("(?i)\\bEP?\\.?\\s*([0-9]{1,4})\\b")
    // 尾部孤立数字（「天下 03」）
    private val P_TAIL_NUMBER = Regex("[\\s\\-_·|,，.。:：;；/]+([0-9]{1,3})\\s*$")
    // 裸数字，排除年份与分辨率
    private val P_BARE = Regex("(?<![0-9])([0-9]{1,3})(?![0-9])")
    // 【qq】 / [bili] 这类来源标记
    private val P_SOURCE_TAG = Regex("^[【\\[]([^】\\]]{1,8})[】\\]]\\s*")

    private val CN_NUM = mapOf(
        '一' to 1, '二' to 2, '三' to 3, '四' to 4, '五' to 5,
        '六' to 6, '七' to 7, '八' to 8, '九' to 9, '十' to 10,
    )

    private fun cnToInt(text: String): Int {
        if (text.length == 1) return CN_NUM[text[0]] ?: -1
        if (text.length == 2 && text[0] == '十') return 10 + (CN_NUM[text[1]] ?: 0)
        if (text.length == 2 && text[1] == '十') return (CN_NUM[text[0]] ?: 0) * 10
        if (text.length == 3 && text[1] == '十') {
            return (CN_NUM[text[0]] ?: 0) * 10 + (CN_NUM[text[2]] ?: 0)
        }
        return -1
    }

    private fun toNum(raw: String): Int {
        raw.toIntOrNull()?.let { return it }
        return cnToInt(raw)
    }

    /** 从标题里提取集数：第X集 > X集 > EPx > 裸数字（排除 1080/720/年份）。 */
    fun episodeOf(text: String?): Int {
        if (text.isNullOrEmpty()) return -1
        P_EP_CN.find(text)?.groupValues?.getOrNull(1)?.let { v ->
            val n = toNum(v.trim())
            if (n > 0) return n
        }
        P_EP_SUFFIX.find(text)?.groupValues?.getOrNull(1)?.let { v ->
            v.toIntOrNull()?.let { if (it in 1..999) return it }
        }
        P_EP_EN.find(text)?.groupValues?.getOrNull(1)?.let { v ->
            v.toIntOrNull()?.let { if (it in 1..999) return it }
        }
        val cleaned = text
            .replace(Regex("(?i)\\b(1080|720|2160|480|360)[pPiI]\\b"), " ")
            .replace(Regex("\\b(19|20)\\d{2}\\b"), " ")
        P_BARE.find(cleaned)?.groupValues?.getOrNull(1)?.let { v ->
            v.toIntOrNull()?.let { if (it in 1..999) return it }
        }
        return -1
    }

    /** 从【qq】这类前缀里取来源名。 */
    fun sourceOf(raw: String?): String {
        if (raw.isNullOrEmpty()) return ""
        val m = P_SOURCE_TAG.find(raw) ?: return ""
        return m.groupValues.getOrNull(1)?.trim().orEmpty()
    }

    /** 把集数片段和来源标记从标题里抠掉，只留剧集名。 */
    fun cleanName(raw: String?, keyword: String?): String {
        val text = raw?.takeIf { it.isNotBlank() } ?: return keyword.orEmpty()
        var out = text
        out = P_SOURCE_TAG.replace(out, "")
        out = P_EP_CN.replace(out, " ")
        out = P_EP_SUFFIX.replace(out, " ")
        out = P_EP_EN.replace(out, " ")
        out = out.replace(Regex("\\s+"), " ").trim()
        // 「天下 03」这种没写「第…集」的尾部数字
        P_TAIL_NUMBER.find(out)?.let { m ->
            out = out.substring(0, m.range.first).trim()
        }
        out = out.replace(Regex("^[\\s\\-_·|,，.。:：;；/]+"), "")
        out = out.replace(Regex("[\\s\\-_·|,，.。:：;；/]+$"), "").trim()
        if (out.isEmpty()) out = keyword.orEmpty()
        if (out.length > 28) out = out.substring(0, 28)
        return out
    }

    /**
     * 清洗一批结果：抽出集数与来源，并按「集数升序」排好。
     * 同时按关键词做一次轻过滤，避免把不相关的剧混进来。
     */
    fun refine(items: List<DanmuSearchResult>, keyword: String?): List<DanmuSearchResult> {
        val base = compact(keyword)
        val out = ArrayList<DanmuSearchResult>(items.size)
        for (item in items) {
            if (item == null) continue
            val raw = item.name
            if (raw.isNullOrBlank()) continue
            val episode = episodeOf(raw)
            val source = item.source.ifEmpty { sourceOf(raw) }
            val clean = cleanName(raw, keyword)
            // 有关键词时，剧名必须包含关键词（归一化后），否则视为噪音
            if (base.isNotEmpty() && !compact(clean).contains(base)) continue
            out.add(DanmuSearchResult(clean, item.url, item.isBuiltIn, episode, source))
        }
        // 关键词过滤后为空，退回未过滤的列表，避免界面空白
        val picked = if (out.isEmpty()) {
            items.map { item ->
                val raw = item.name
                val episode = episodeOf(raw)
                val source = item.source.ifEmpty { sourceOf(raw) }
                DanmuSearchResult(cleanName(raw, keyword), item.url, item.isBuiltIn, episode, source)
            }
        } else out
        return picked.sortedWith(
            compareBy<DanmuSearchResult> { if (it.episode > 0) it.episode else Int.MAX_VALUE }
                .thenBy { it.name },
        )
    }

    private fun compact(text: String?): String {
        if (text.isNullOrEmpty()) return ""
        return text.lowercase()
            .replace(Regex("[\\s\\p{Punct}·・—－_:：,，。.、!！?？【】\\[\\]（）()]"), "")
            .trim()
    }
}
