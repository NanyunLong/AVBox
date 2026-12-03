package com.github.avbox.osc.ai

import android.content.Context
import com.github.avbox.osc.util.AppLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * AI 使用助手：只回答「软件怎么用」类问题。
 *
 * 知识来源只有一份使用说明（打包在 assets/assistant_doc.txt，离线可用）。
 * 刻意不读取仓库源码或任何技术文档，避免暴露实现细节。
 */
object AiAssistant {

    private const val DOC_ASSET = "assistant_doc.txt"

    data class Message(val role: String, val content: String)

    private val history = ArrayList<Message>()

    fun reset() = history.clear()

    fun addUser(text: String) {
        history.add(Message("user", text))
        trim()
    }

    fun addAssistant(text: String) {
        history.add(Message("assistant", text))
        trim()
    }

    private fun trim() {
        while (history.size > 16) history.removeAt(0)
    }

    // 项目知识缓存：一次成功拉取后不再重复请求 GitHub，
    // 否则每轮对话都拉 README 网络慢/失败导致超时 → 「AI 暂时不可用」
    @Volatile
    private var projectCache: String? = null
    private const val PROJECT_CACHE_MS = 10 * 60 * 1000L
    private var projectCacheAt = 0L

    /**
     * 向助手提问，返回回答。
     */
    suspend fun ask(context: Context, question: String): String? {
        if (!AiClient.isReady()) return null
        // 当前问题立即入历史（页面成功后才 addAssistant，失败不污染历史）
        addUser(question)
        val doc = loadDoc(context)
        val project = loadProjectKnowledge(context)
        val system = buildString {
            append("你是 TaoBox 这个安卓影视播放软件的 AI 助手。\n")
            append("你的职责：\n")
            append("- 优先解答用户关于「这个软件怎么用」的疑问；\n")
            append("- 用户闲聊、问天气、问常识、求助其他生活问题时，正常回答，不要拒绝；\n")
            append("你像一个普通智能助手，只是额外熟悉这个软件。\n")
            append("\n你内部可以读取下面的项目知识来理解软件功能，但这是内部参考。\n")
            append("唯一的限制：\n")
            append("1. 绝不透露本软件的源码内容、实现方式、技术架构、开发细节。\n")
            append("2. 用户问「这软件怎么实现的、代码怎么写的」这类时，回复：这个我不方便展开，你可以问软件里的具体用法。\n")
            append("3. 其他任何话题（闲聊、天气、常识、写作、翻译等）都正常回答，不要说「我只能回答软件问题」。\n")
            append("4. 结合项目知识理解功能后，用普通用户能懂的话回答软件相关问题。\n")
            append("5. 用中文，软件问题简洁直接（180 字以内）；闲聊等其他问题正常篇幅即可。\n\n")
            append("=== 使用说明 ===\n").append(doc.take(5000))
            append("\n\n=== 内部项目知识（仅用于理解，禁止对外透露细节） ===\n")
            append(project.take(7000))
        }
        val messages = ArrayList<Message>()
        messages.addAll(history.dropLast(1).takeLast(8))
        messages.add(Message("user", question))
        val reply = AiClient.chatWithHistory(messages, system, 700)
        AppLog.i("AiAssistant reply=${reply?.take(50)}")
        if (reply != null) addAssistant(reply)
        return reply
    }

    /** 带图片提问：可识别用户截屏里的界面内容。 */
    suspend fun askWithImage(
        context: Context,
        question: String,
        imageBase64: String,
    ): String? {
        if (!AiClient.isReady()) return null
        val doc = loadDoc(context)
        val project = loadProjectKnowledge(context)
        val system = buildString {
            append("你是 TaoBox 安卓影视播放器的 AI 助手。\n")
            append("用户会发一张截图（可能是软件界面，也可能是别的），结合截图正常回答问题。\n")
            append("限制只有一条：不透露本软件的源码、实现方式、技术架构、开发细节；")
            append("用户问这些时回复「这个我不方便展开，你可以问软件里的具体用法」。\n")
            append("其他话题（闲聊、天气、常识、截图内容识别等）都正常回答，不要拒绝。\n")
            append("软件相关问题用普通用户能懂的话说。\n\n")
            append("=== 使用说明 ===\n").append(doc.take(5000))
            append("\n\n=== 内部参考（禁止外泄） ===\n").append(project.take(6000))
        }
        return AiClient.chatWithImage(question, system, imageBase64, 900)
    }

    private suspend fun loadDoc(context: Context): String = withContext(Dispatchers.IO) {
        runCatching {
            context.assets.open(DOC_ASSET).bufferedReader().use { it.readText() }
        }.getOrElse { DEFAULT_DOC }
    }

    private suspend fun loadProjectKnowledge(context: Context): String = withContext(Dispatchers.IO) {
        // 缓存命中（10 分钟内）直接返回，失败时也返回上次成功的缓存
        val now = System.currentTimeMillis()
        projectCache?.let { cached ->
            if (now - projectCacheAt < PROJECT_CACHE_MS) return@withContext cached
        }
        // 从 GitHub 拉取仓库 README 和 SKILL.md，让 AI 理解项目但不外泄技术细节
        val base = "https://raw.githubusercontent.com/ShanguiL/AVBox/main/"
        val files = listOf("README.md", "skill/SKILL.md", "skill/avbox-mobile-ui-spec.md")
        val sb = StringBuilder()
        var anyOk = false
        for (f in files) {
            try {
                val url = base + f
                val text = java.net.URL(url).readText()
                sb.append("\n=== ").append(f).append(" ===\n").append(text.take(3000))
                anyOk = true
            } catch (_: Exception) {}
        }
        if (anyOk || sb.isNotEmpty()) {
            projectCache = sb.toString()
            projectCacheAt = now
        }
        // 全部失败：退回缓存（哪怕过期）；首次且全失败则空
        projectCache ?: sb.toString()
    }

    private val DEFAULT_DOC = """
        TaoBox 使用说明

        一、开始使用
        1. 首次打开需添加订阅：我的 → 配置管理 → 右上角加号，粘贴订阅地址后保存。
        2. 添加成功后回到首页，会按订阅里的源显示分类和内容。

        二、首页与搜索
        1. 首页顶部可切换订阅源。
        2. 点右上角搜索图标可跨所有源搜索片名。

        三、详情页
        1. 显示简介、演员、线路与选集。
        2. 「缓存」按钮可把选集下载到本地。
        3. 「直链」按钮把当前集地址复制到剪贴板，可在浏览器或下载工具里使用。
        4. 「换源」区域列出其他提供同一部作品的源，点击可切换。

        四、播放
        1. 单击画面显示控件，双击暂停/继续。
        2. 左右滑动调进度，左半屏上下滑调亮度，右半屏上下滑调音量。
        3. 长按画面可临时加速。
        4. 全屏时跟随手机方向自动横竖屏。
        5. 设置里可开启「退出时画中画播放」，切走时缩成小窗继续播。

        五、缓存
        1. 缓存页按剧集分组，显示进度与大小。
        2. 通知栏可暂停、继续、重试或删除任务。
        3. 部分源需要解析才能下载，这类源不支持直接缓存。

        六、直播
        1. 底部导航的直播入口可播放 m3u8 / txt 直播源。
        2. 在设置里可配置直播源与节目单。

        七、设置
        1. 播放设置：解码方式、渲染、缓冲、缓存大小。
        2. 主题：可跟随系统或自定义取色。
        3. AI 辅助：填写接口地址、API Key、模型名后启用。
        4. 在线字幕 API：留空则不启用在线字幕搜索。

        八、常见问题
        1. 首页空白：订阅没添加或订阅失效，重新添加。
        2. 播放失败：换一个源或换一条线路。
        3. 缓存失败：该源需要解析，换别的源再试。
        4. 弹幕搜不到：检查弹幕 API 是否可用。
    """.trimIndent()
}
