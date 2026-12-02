package com.github.avbox.osc.bean

class DanmuSearchResult(
    name: String?,
    url: String?,
    isBuiltIn: Boolean,
    val episode: Int = -1,
    val source: String = "",
) {
    private val rawName: String? = name
    private val rawUrl: String? = url
    private val builtIn: Boolean = isBuiltIn

    val name: String
        get() = if (rawName.isNullOrEmpty()) url else rawName

    val url: String
        get() = rawUrl ?: ""

    val isBuiltIn: Boolean
        get() = builtIn

    val displayName: String
        get() = buildString {
            append(name)
            if (episode > 0) append("  第").append(episode).append("集")
            if (source.isNotEmpty()) append("  ·  ").append(source)
        }
}
