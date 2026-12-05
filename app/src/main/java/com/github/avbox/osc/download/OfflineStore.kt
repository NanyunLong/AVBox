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
    // 线程安全：pump 在调用方线程 add、任务协程 finally 在 IO 线程 remove
    private val running = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /** 上次落盘的任务状态签名（key:state 拼接），进度发射时跳过持久化。 */
    @Volatile
    private var lastPersistedSig: String? = null

    private var appContext: Context? = null
    private var downloader: SegmentedDownloader? = null

    private val _episodes = MutableStateFlow<List<OfflineEpisode>>(emptyList())
    val episodes: StateFlow<List<OfflineEpisode>> = _episodes.asStateFlow()

    private val _tasks = MutableStateFlow<List<DownloadTask>>(emptyList())
    val tasks: StateFlow<List<DownloadTask>> = _tasks.asStateFlow()

    private val maxConcurrent: Int
        // 上限 6，与设置页滑块 range 1..6 一致（原来 coerceIn(1,5)，第 6 档选了无效）
        get() = com.github.avbox.osc.util.KV.get(com.github.avbox.osc.util.KVKeys.OFFLINE_CONCURRENCY, 4).coerceIn(1, 6)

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
                // 持久化按状态变更节流：进度每 500ms 发射一次，若每次都全量写 tasks.json
                // = 下载中每秒 2 次 JSON 落盘（写放大+强杀时写一半损坏风险）。
                // 状态签名（key:state）变了才写；Aria2Rpc.start/stop 是死路径
                //（APK 内无 aria2c 二进制，exec 必失败且每次发射都重试）一并移除。
                val stateSig = list.joinToString("|") { it.key + ":" + it.state }
                if (stateSig != lastPersistedSig) {
                    lastPersistedSig = stateSig
                    persistTasks()
                }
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
                    } else {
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
            atomicWrite(File(root, TASKS_FILE), gson.toJson(_tasks.value))
        }
    }

    /** 原子写：写 .tmp 后 rename 替换。强杀进程不会留下写一半的损坏 JSON（旧实现直接 writeText）。 */
    private fun atomicWrite(file: File, content: String) {
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeText(content)
        if (!tmp.renameTo(file)) {
            // rename 失败（跨设备等）退回直接写
            file.writeText(content)
            tmp.delete()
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
            atomicWrite(File(root, INDEX_FILE), gson.toJson(list))
        }
    }

    fun localPathOf(key: String): String? {
        val ep = _episodes.value.firstOrNull { it.key == key } ?: return null
        val f = File(File(rootDir(), ep.key), ep.fileName)
        return if (f.exists()) f.absolutePath else null
    }

    fun findLocal(vodName: String, episodeName: String, url: String? = null): String? {
        val ep = _episodes.value.firstOrNull { it.vodName == vodName && it.episodeName == episodeName }
            ?: return null
        // 清晰度/线路切换防护：同名同集但 URL 不同（不同清晰度 path 不同）时不能命中旧缓存，
        // 否则切清晰度实际还在播本地旧文件。URL 比较用稳定键（忽略 token/query 差异）。
        if (url != null && ep.url.isNotBlank() && taskKeyOf(vodName, episodeName, url) != ep.key) {
            return null
        }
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
        val d = requireDownloader()
        // 已有同 key 任务时的处理：
        // - 文件还在 → 不重复下载（返回 key，UI 显示已缓存）
        // - 文件没了（被清理/删过）→ 重置任务状态，重新入队下载
        //   否则会"点了缓存没反应"：key 忽略 query 所以永远命中旧任务。
        val existing = d.taskOf(key)
        // 进行中/已暂停的同 key 任务直接复用：旧逻辑会 put 全新任务把状态打回 QUEUED，
        // RUNNING 任务进度清零、PAUSED 任务被自动开下（覆盖用户暂停意图）。
        if (existing != null &&
            (existing.state == TaskState.RUNNING || existing.state == TaskState.QUEUED ||
                existing.state == TaskState.PAUSED)
        ) return key
        if (existing != null && existing.state != TaskState.FAILED && existing.state != TaskState.CANCELED) {
            val doneFile = File(d.taskDir(key), existing.fileName)
            if (doneFile.exists() && doneFile.length() > 0) return key
            // 文件缺失：重置成 QUEUED 让它重新下载
            d.put(
                DownloadTask(
                    key = key,
                    vodName = vodName,
                    episodeName = episodeName,
                    url = url,
                    headers = headers,
                    fileName = existing.fileName,
                ),
            )
            _tasks.value = d.snapshot()
            persistTasks()
            pump()
            return key
        }
        // 已缓存索引里有但文件已丢：清掉索引让 UI 状态一致
        if (_episodes.value.any { it.key == key }) {
            val ep = _episodes.value.first { it.key == key }
            val cached = File(d.taskDir(key), ep.fileName)
            if (!cached.exists() || cached.length() <= 0) {
                _episodes.value = _episodes.value.filterNot { it.key == key }
                writeIndex(_episodes.value)
            } else {
                return key
            }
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
        // running.size = 当前同时在下的任务数：多任务并行会分摊总带宽，
        // 单任务"45M"4 个任务并行时每个只有 11M 左右——不是限速是分流
        com.github.avbox.osc.util.DiagLog.i(
            "CACHE",
            "runTask ${source.episodeName} running=${running.size}+1 concurrency=$maxConcurrent url=${source.url.take(80)}",
        )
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
            // 直链：直接走分片下载器（支持 Range 多连接 + 断点续传）。
            // 旧的 aria2 路径已移除：APK 内没有 aria2c 二进制，Aria2Rpc.start 必然失败，
            // addUri 永远返回 null，那段轮询/暂停/恢复逻辑从未生效还干扰状态。
            d.run(source.key)
        }
    }

    private suspend fun downloadHls(d: SegmentedDownloader, task: DownloadTask, hls: HlsDownloader) {
        val dir = d.taskDir(task.key)
        dir.mkdirs()
        d.beginExternal(task.key)
        val out = File(dir, task.fileName)
        val tmp = File(dir, task.fileName + ".tmp")
        var hlsSkipped = 0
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
                // 断点续传：暂停/中断后从已连续完成的分片继续（tmp 保留不删）
                resumeState = File(dir, task.fileName + ".resume"),
            ).let { skipped -> hlsSkipped = skipped.coerceAtLeast(0) }
            if (d.isCanceled(task.key)) return
            if (d.isStopped(task.key)) {
                d.markExternalPaused(task.key)
                return
            }
            if (tmp.exists() && tmp.length() > 0) {
                if (out.exists()) out.delete()
                tmp.renameTo(out)
                d.markExternalDone(
                    task.key,
                    out.length(),
                    note = if (hlsSkipped > 0) "缺 $hlsSkipped 片（重试 5 次仍失败），播放可能花屏" else null,
                )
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
        // 切后台线程：通知栏删除按钮在 BroadcastReceiver 主线程触发，
        // 目录含 GB 级视频+16 分片时递归删除数秒会 ANR
        scope.launch(kotlinx.coroutines.Dispatchers.IO) {
            deleteOfflineSync(key)
        }
    }

    private fun deleteOfflineSync(key: String) {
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
