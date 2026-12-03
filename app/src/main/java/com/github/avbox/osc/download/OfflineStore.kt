package com.github.avbox.osc.download

import android.content.Context
import com.github.avbox.osc.bean.VodInfo
import com.github.avbox.osc.util.AppLog
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.File
import java.util.concurrent.ConcurrentHashMap

data class OfflineEpisode(
    val key: String,
    val vodName: String,
    val episodeName: String,
    val fileName: String,
    val url: String,
    val headers: Map<String, String>,
    val totalBytes: Long,
)

object OfflineStore {

    private const val ROOT = "offline"
    private const val INDEX_FILE = "index.json"
    private const val TASKS_FILE = "tasks.json"

    // aria2 gid 记录：暂停后恢复时复用同一个任务实现断点续传，
    // 否则每次 resume 都会 addUri 从头下载
    private val aria2Gid = ConcurrentHashMap<String, String>()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val gson = Gson()
    private val running = mutableSetOf<String>()

    private var appContext: Context? = null
    private var downloader: SegmentedDownloader? = null

    private val _episodes = MutableStateFlow<List<OfflineEpisode>>(emptyList())
    val episodes: StateFlow<List<OfflineEpisode>> = _episodes.asStateFlow()

    private val _tasks = MutableStateFlow<List<DownloadTask>>(emptyList())
    val tasks: StateFlow<List<DownloadTask>> = _tasks.asStateFlow()

    private val maxConcurrent: Int
        get() = com.github.avbox.osc.util.KV.get(com.github.avbox.osc.util.KVKeys.OFFLINE_CONCURRENCY, 2).coerceIn(1, 5)

    fun init(context: Context) {
        if (appContext != null) return
        val ctx = context.applicationContext
        appContext = ctx
        val root = File(ctx.getExternalFilesDir(null) ?: ctx.filesDir, ROOT)
        root.mkdirs()
        val d = SegmentedDownloader(root)
        downloader = d
        _episodes.value = readIndex(root)
        restoreTasks(d)
        // 先把当前快照同步进 _tasks，避免 collect 之前的入队丢失
        _tasks.value = d.snapshot()
        scope.launch {
            d.state.collect { list ->
                _tasks.value = list
                persistTasks()
                list.filter { it.state == TaskState.DONE }.forEach { done -> addEpisodeOf(done) }
                val ctx = appContext
                if (ctx != null) {
                    val active = list.filter {
                        it.state == TaskState.RUNNING || it.state == TaskState.QUEUED ||
                            it.state == TaskState.PAUSED || it.state == TaskState.FAILED
                    }
                    val main = active.firstOrNull()
                    if (main == null) {
                        DownloadNotifier.clear(ctx)
                        // 没有任务时关闭 aria2 进程，不常驻后台
                        Aria2Rpc.stop()
                    } else {
                        // 有任务时确保 aria2 已启动
                        Aria2Rpc.start(ctx)
                        val doneBytes = active.sumOf { it.doneBytes }
                        // total 为 -1/0 的任务按「已下载字节数」兜底，避免总量比已完成还小
                        val totalBytes = active.sumOf { maxOf(it.totalBytes, it.doneBytes) }
                        val speed = active.sumOf { it.speedBps }
                        DownloadNotifier.update(
                            ctx, main.key, main.state, active.size, doneBytes, totalBytes, speed,
                        )
                    }
                }
            }
        }
    }

    private fun restoreTasks(d: SegmentedDownloader) {
        val file = File(rootDir(), TASKS_FILE)
        if (!file.exists()) return
        runCatching {
            val type = object : TypeToken<List<DownloadTask>>() {}.type
            val list: List<DownloadTask> = gson.fromJson<List<DownloadTask>>(file.readText(), type).orEmpty()
            list.forEach { task ->
                // 重启后一律落到暂停态，等用户手动继续；已完成的直接归位
                val restored = if (task.state == TaskState.DONE) task else task.copy(
                    state = TaskState.PAUSED,
                    speedBps = 0,
                    error = null,
                )
                d.put(restored)
            }
            // 磁盘上文件已消失的任务直接剔除，避免"删了还在"
            d.snapshot().forEach { task ->
                if (task.state == TaskState.DONE && !File(d.taskDir(task.key), task.fileName).exists()) {
                    d.cancel(task.key)
                }
            }
        }.onFailure { AppLog.e("OfflineStore", it) }
    }

    private fun persistTasks() {
        runCatching {
            val root = rootDir()
            root.mkdirs()
            File(root, TASKS_FILE).writeText(gson.toJson(_tasks.value))
        }
    }

    private fun requireDownloader(): SegmentedDownloader =
        downloader ?: error("OfflineStore not initialized")

    private fun rootDir(): File {
        val ctx = appContext ?: error("not initialized")
        return File(ctx.getExternalFilesDir(null) ?: ctx.filesDir, ROOT)
    }

    private fun addEpisodeOf(done: DownloadTask) {
        if (_episodes.value.any { it.key == done.key }) return
        val file = File(requireDownloader().taskDir(done.key), done.fileName)
        if (!file.exists()) return
        _episodes.value = _episodes.value + OfflineEpisode(
            key = done.key,
            vodName = done.vodName,
            episodeName = done.episodeName,
            fileName = done.fileName,
            url = done.url,
            headers = done.headers,
            totalBytes = if (done.totalBytes > 0) done.totalBytes else file.length(),
        )
        writeIndex(_episodes.value)
    }

    private fun readIndex(root: File): List<OfflineEpisode> {
        val file = File(root, INDEX_FILE)
        if (!file.exists()) return emptyList()
        return runCatching {
            val type = object : TypeToken<List<OfflineEpisode>>() {}.type
            gson.fromJson<List<OfflineEpisode>>(file.readText(), type).orEmpty()
        }.getOrElse { emptyList() }.filter { ep ->
            File(File(root, ep.key), ep.fileName).exists()
        }
    }

    private fun writeIndex(list: List<OfflineEpisode>) {
        runCatching {
            val root = rootDir()
            root.mkdirs()
            File(root, INDEX_FILE).writeText(gson.toJson(list))
        }
    }

    fun localPathOf(key: String): String? {
        val ep = _episodes.value.firstOrNull { it.key == key } ?: return null
        val f = File(File(rootDir(), ep.key), ep.fileName)
        return if (f.exists()) f.absolutePath else null
    }

    fun findLocal(vodName: String, episodeName: String): String? {
        val ep = _episodes.value.firstOrNull { it.vodName == vodName && it.episodeName == episodeName }
            ?: return null
        val f = File(File(rootDir(), ep.key), ep.fileName)
        return if (f.exists()) f.absolutePath else null
    }

    fun taskKeyOf(vodName: String, episodeName: String, url: String): String {
        // 一次性签名直链的 query 每次解析都不同（token/sign/expires），
        // 若把完整 URL 纳入 key，同一集重新缓存会生成新 key、新目录，永远无法续传。
        // key 只保留 scheme://host/path，忽略 query：同一集 = 同一稳定 key。
        val stable = runCatching {
            val u = java.net.URL(url)
            "${u.protocol}://${u.host}${u.path}"
        }.getOrDefault(url.substringBefore('?'))
        val raw = "$vodName|$episodeName|$stable"
        return HlsDownloader.fingerprint(raw).take(24)
    }

    fun enqueue(vodName: String, episodeName: String, rawUrl: String, headers: Map<String, String>): String {
        // 优先用播放链路解析出的真实地址，NBY- 之类推送码直接下载必失败
        // 播放器的解析地址是一次性签名链接，拿来缓存会拿到失效页面，必须用自己的解析结果
        val resolvedUrl = rawUrl
        // 本地代理地址（127.0.0.1:9978/proxy?...）必须还原成真实地址，
        // 否则代理返回的响应里混着自己插入的数据，下载器解析会乱码失败
        val url = unwrapProxyUrl(resolvedUrl)
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            AppLog.i("OfflineStore skip non-http url for $vodName / $episodeName")
            return ""
        }
        val key = taskKeyOf(vodName, episodeName, url)
        if (_episodes.value.any { it.key == key }) return key
        val d = requireDownloader()
        val existing = d.taskOf(key)
        if (existing != null && existing.state != TaskState.FAILED && existing.state != TaskState.CANCELED) {
            return key
        }
        val hls = HlsDownloader(headers)
        val fileName = if (hls.isHls(url)) "$key.ts" else guessFileName(key, url)
        d.put(
            DownloadTask(
                key = key,
                vodName = vodName,
                episodeName = episodeName,
                url = url,
                headers = headers,
                fileName = fileName,
            ),
        )
        _tasks.value = d.snapshot()
        persistTasks()
        appContext?.let { ctx ->
            runCatching { /* 通知由状态流统一刷新 */ }
        }
        pump()
        return key
    }

    /** 把本地代理地址还原成它包裹的原始 URL。 */
    private fun unwrapProxyUrl(url: String): String {
        if (!url.contains("127.0.0.1") && !url.contains("localhost")) return url
        if (!url.contains("/proxy?")) return url
        return runCatching {
            val query = url.substringAfter("/proxy?", "")
            val inner = query.split("&")
                .firstOrNull { it.startsWith("url=") }
                ?.substringAfter("url=")
                ?: return url
            java.net.URLDecoder.decode(inner, "UTF-8")
        }.getOrDefault(url)
    }

    private fun guessFileName(key: String, url: String): String {
        val ext = url.substringBefore('?').substringAfterLast('.', "mp4").lowercase()
        val safe = if (ext.length in 2..4 && ext.all { it.isLetterOrDigit() }) ext else "mp4"
        return "$key.$safe"
    }

    /** 只拉起 QUEUED，暂停/失败/完成一律不动。 */
    private fun pump() {
        val d = requireDownloader()
        val queued = d.snapshot().filter { it.state == TaskState.QUEUED }
        for (task in queued) {
            if (running.size >= maxConcurrent) break
            if (!running.add(task.key)) continue
            scope.launch {
                try {
                    runTask(d, task)
                } finally {
                    running.remove(task.key)
                    pump()
                }
            }
        }
    }

    private suspend fun runTask(d: SegmentedDownloader, source: DownloadTask) {
        com.github.avbox.osc.util.DiagLog.i("CACHE", "runTask ${source.episodeName} url=${source.url.take(80)}")
        // 页面按钮/进度条依赖 RUNNING 状态：aria2、HLS、分片三条路径都从这里标
        d.markExternalRunning(source.key)
        val hls = HlsDownloader(source.headers)
        // 扩展名不可信：先看 URL，再实际探测内容是不是 m3u8
        val treatAsHls = hls.isHls(source.url) ||
            runCatching { hls.probeIsPlaylist(source.url) }.getOrDefault(false)
        com.github.avbox.osc.util.DiagLog.i("CACHE", "runTask ${source.episodeName} isHls=$treatAsHls")
        if (treatAsHls) {
            // HLS 产物是 TS 流，文件名必须是 .ts
            val tsName = source.fileName.substringBeforeLast('.') + ".ts"
            val task = if (tsName != source.fileName) {
                d.put(source.copy(fileName = tsName))
                source.copy(fileName = tsName)
            } else {
                source
            }
            downloadHls(d, task, hls)
        } else {
            // 直链：入队时先探测真实大小（HEAD 被拒时 GET/Range 兜底）。
            // 注意：对直链探测到的若是 m3u8 文本大小（几 KB），不写入，
            // 由 aria2/分片下载的 Content-Range 真实值覆盖。
            runCatching {
                val headLen = HttpFetch.contentLength(source.url, source.headers)
                val len = if (headLen > 0) headLen else
                    HttpFetch.contentLengthByGet(source.url, source.headers)
                if (len > 512 * 1024) d.setExternalTotalPreserveDone(source.key, len)
            }
            // 恢复时检查 URL 是否过期（含一次性签名的源在暂停后会失效）。
            // 检测签名参数存在但当前 URL 已被用过一次时，标记任务需要重新解析
            val needsRefresh = source.url.contains(Regex("token=|sign=|sig=|auth_key=|Expires=", RegexOption.IGNORE_CASE))
            if (needsRefresh) {
                com.github.avbox.osc.util.DiagLog.i("CACHE", "url may be one-time signed: ${source.url.take(60)}")
            }
            // 优先用 aria2 多连接下载直链。恢复时复用暂停前的 gid（unpause 续传），
            // 否则每次暂停/继续都会重新 addUri 从头下载。
            val existingGid = aria2Gid[source.key]
            var gid: String? = existingGid
            if (gid != null) {
                val st = Aria2Rpc.tellStatus(gid)
                val stStatus = st?.optString("status", "")
                if (st == null || stStatus == "removed" || stStatus == "error") {
                    // gid 失效：检查续传文件是否完整。
                    // 没有 .aria2 控制文件时无法断点续传，删除部分文件强制重新
                    val taskDir = File(rootDir(), source.key).apply { mkdirs() }
                    val ctrlFile = File(taskDir, source.fileName + ".aria2")
                    if (!ctrlFile.exists()) {
                        val partFile = File(taskDir, source.fileName)
                        if (partFile.exists()) partFile.delete()
                    }
                    aria2Gid.remove(source.key)
                    gid = null
                }
            }
            if (gid == null) {
                val newGid = Aria2Rpc.addUri(
                    source.url, source.headers,
                    File(rootDir(), source.key).apply { mkdirs() }.absolutePath,
                    source.fileName,
                )
                if (newGid != null) aria2Gid[source.key] = newGid
                gid = newGid
            } else {
                // 复用旧任务：若在 aria2 内处于 paused，先恢复
                Aria2Rpc.unpause(gid)
            }
            var toldPause = false
            if (gid != null) {
                com.github.avbox.osc.util.DiagLog.i("ARIA2", "gid=$gid url=${source.url.take(60)}")
                while (true) {
                    if (d.isCanceled(source.key)) { Aria2Rpc.remove(gid); aria2Gid.remove(source.key); break }
                    // 暂停：通知 aria2 暂停并记录，恢复时 unpause
                    val stopped = d.isStopped(source.key)
                    if (stopped && !toldPause) { Aria2Rpc.pause(gid); toldPause = true }
                    if (!stopped && toldPause) { Aria2Rpc.unpause(gid); toldPause = false }
                    if (stopped) { Thread.sleep(600); continue }
                    Thread.sleep(1000)
                    val st = Aria2Rpc.tellStatus(gid) ?: break
                    val status = st.optString("status", "")
                    val doneBytes = st.optString("completedLength", "0").toLongOrNull() ?: 0L
                    val totalBytes = st.optString("totalLength", "0").toLongOrNull() ?: 0L
                    val speed = st.optString("downloadSpeed", "0").toLongOrNull() ?: 0L
                    // aria2 知道真实总大小（含 m3u8 内的分片总量）：直接回填。
                    // 过渡期（paused→active）totalLength 可能为 0，不覆盖已有总量
                    val curTotal = d.taskOf(source.key)?.totalBytes ?: 0L
                    if (totalBytes > 0) {
                        d.updateExternalProgress(source.key, totalBytes, doneBytes, speed)
                    } else if (curTotal > 0) {
                        // 保留旧 total，只刷进度
                        d.updateExternalProgress(source.key, doneBytes)
                    } else if (doneBytes > 0) {
                        d.updateExternalProgress(source.key, doneBytes)
                    }
                    when (status) {
                        "complete" -> {
                            d.markExternalDone(source.key, doneBytes)
                            return
                        }
                        "error" -> {
                            val errCode = st.optString("errorCode", "")
                            d.markExternalFailed(source.key, "aria2 error $errCode")
                            return
                        }
                        "paused", "removed" -> {
                            // 只有用户确实点了暂停时才退出轮询并标记暂停。
                            // 恢复后 aria2 状态从 paused 到 active 是异步的，
                            // 此时若直接 break，进度会永远停在原地不动。
                            if (d.isStopped(source.key)) {
                                d.markExternalPaused(source.key)
                                break
                            }
                            // 继续等待 aria2 状态变化，下一轮重新查询
                        }
                    }
                }
            }
            d.run(source.key)
        }
    }

    private suspend fun downloadHls(d: SegmentedDownloader, task: DownloadTask, hls: HlsDownloader) {
        val dir = d.taskDir(task.key)
        dir.mkdirs()
        d.beginExternal(task.key)
        val out = File(dir, task.fileName)
        val tmp = File(dir, task.fileName + ".tmp")
        try {
            com.github.avbox.osc.util.DiagLog.i("CACHE", "hls parse start ${task.episodeName}")
            val playlist = hls.parse(task.url)
            // 视频总大小：分片采样 + 时长码率估算，开始下载前就显示总量
            val estimate = hls.probeVideoTotalBytes(playlist)
            if (estimate > 0) d.setExternalTotal(task.key, estimate)
            com.github.avbox.osc.util.DiagLog.i("CACHE", "hls segments=${playlist.segments.size} total=$estimate")
            hls.download(
                playlist,
                tmp,
                onProgress = { written -> d.updateExternalProgress(task.key, written) },
                isCanceled = { d.isCanceled(task.key) || d.isStopped(task.key) },
            )
            if (d.isCanceled(task.key)) return
            if (d.isStopped(task.key)) {
                d.markExternalPaused(task.key)
                return
            }
            if (tmp.exists() && tmp.length() > 0) {
                if (out.exists()) out.delete()
                tmp.renameTo(out)
                d.markExternalDone(task.key, out.length())
            }
        } catch (t: Throwable) {
            AppLog.e("OfflineStore", t)
            com.github.avbox.osc.util.DiagLog.e("CACHE", "hls fail ${task.episodeName}", t)
            val msg = t.message ?: t.javaClass.simpleName
            if (d.isStopped(task.key)) {
                d.markExternalPaused(task.key)
            } else if (msg.contains("not a playlist") || msg.contains("empty playlist")) {
                // 不是播放列表：可能本身就是直链视频，按普通文件再试一次
                com.github.avbox.osc.util.DiagLog.i("CACHE", "retry as direct ${task.episodeName}")
                runCatching { d.run(task.key) }.onFailure {
                    com.github.avbox.osc.util.DiagLog.e("CACHE", "direct fail ${task.episodeName}", it)
                }
            } else d.markExternalFailed(task.key, msg)
        } finally {
            d.endExternal(task.key)
        }
    }

    fun stateOf(key: String): TaskState =
        requireDownloader().taskOf(key)?.state ?: TaskState.CANCELED

    fun isRunning(key: String): Boolean =
        requireDownloader().taskOf(key)?.state == TaskState.RUNNING

    fun pause(key: String) = requireDownloader().pause(key)

    fun resume(key: String) {
        val d = requireDownloader()
        val task = d.taskOf(key) ?: return
        if (task.state == TaskState.DONE) return
        d.markQueued(key)
        appContext?.let { ctx ->
            runCatching { /* 通知由状态流统一刷新 */ }
        }
        pump()
    }

    /** 彻底删除：任务、目录、索引三处同时清掉。 */
    fun deleteOffline(key: String) {
        aria2Gid.remove(key)
        requireDownloader().cancel(key)
        _episodes.value = _episodes.value.filterNot { it.key == key }
        writeIndex(_episodes.value)
        persistTasks()
    }

    fun cancel(key: String) = deleteOffline(key)

    fun pauseAll() {
        requireDownloader().snapshot()
            .filter { it.state == TaskState.RUNNING || it.state == TaskState.QUEUED }
            .forEach { pause(it.key) }
    }

    fun resumeAll() {
        val d = requireDownloader()
        d.snapshot().filter { it.state == TaskState.PAUSED }.forEach { d.markQueued(it.key) }
        appContext?.let { ctx ->
            runCatching { /* 通知由状态流统一刷新 */ }
        }
        pump()
    }

    fun offlineFor(vodName: String): List<OfflineEpisode> =
        _episodes.value.filter { it.vodName == vodName }

    fun isOffline(vodName: String, episodeName: String): Boolean =
        findLocal(vodName, episodeName) != null

    fun episodesOf(vod: VodInfo): List<Pair<String, String>> {
        val map = vod.seriesMap ?: return emptyList()
        val flag = vod.playFlag ?: map.keys.firstOrNull() ?: return emptyList()
        val list = map[flag] ?: return emptyList()
        return list.mapNotNull { s ->
            val name = s.name ?: return@mapNotNull null
            val url = s.url ?: return@mapNotNull null
            name to url
        }
    }
}
