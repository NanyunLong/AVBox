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

    /**
     * 向助手提问，返回回答。
     */
    suspend fun ask(context: Context, question: String): String? {
        if (!AiClient.isReady()) return null
        val doc = loadDoc(context)
        val system = buildString {
            append("你是 TaoBox 这个安卓影视播放软件的使用助手。\n")
            append("你的职责：只解答用户关于「这个软件怎么用」的疑问。\n")
            append("严格约束：\n")
            append("1. 只依据下面提供的《使用说明》回答，不要臆测软件里不存在的功能。\n")
            append("2. 不讨论源码、实现原理、技术架构、接口协议、依赖库等任何技术细节。\n")
            append("3. 如果用户问技术实现、源码或内部机制，统一回复：这个我不方便展开，你可以问软件里的具体用法。\n")
            append("4. 说明里没有的内容，就说「说明里没写」，并给出一条实用的操作建议。\n")
            append("5. 用中文，语气简洁直接，控制在 180 字以内，必要时用短列表。\n\n")
            append("=== 使用说明 ===\n")
            append(doc.take(6000))
        }
        val messages = ArrayList<Message>()
        messages.addAll(history.takeLast(8))
        messages.add(Message("user", question))
        val reply = AiClient.chatWithHistory(messages, system, 700)
        AppLog.i("AiAssistant reply=${reply?.take(50)}")
        return reply
    }

    private suspend fun loadDoc(context: Context): String = withContext(Dispatchers.IO) {
        runCatching {
            context.assets.open(DOC_ASSET).bufferedReader().use { it.readText() }
        }.getOrElse { DEFAULT_DOC }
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
