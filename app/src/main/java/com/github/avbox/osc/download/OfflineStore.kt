package com.github.avbox.osc.download

import android.content.Context
import com.github.avbox.osc.bean.VodInfo
import com.github.avbox.osc.util.AppLog
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.File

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
    private val maxConcurrent: Int
        get() = com.github.avbox.osc.util.KV.get(com.github.avbox.osc.util.KVKeys.OFFLINE_CONCURRENCY, 2).coerceIn(1, 5)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val gson = Gson()
    private val running = mutableSetOf<String>()

    private var appContext: Context? = null
    private var downloader: SegmentedDownloader? = null

    private val _episodes = MutableStateFlow<List<OfflineEpisode>>(emptyList())
    val episodes: StateFlow<List<OfflineEpisode>> = _episodes.asStateFlow()

    private val _tasks = MutableStateFlow<List<DownloadTask>>(emptyList())
    val tasks: StateFlow<List<DownloadTask>> = _tasks.asStateFlow()

    fun init(context: Context) {
        if (appContext != null) return
        val ctx = context.applicationContext
        appContext = ctx
        val root = File(ctx.getExternalFilesDir(null) ?: ctx.filesDir, ROOT)
        root.mkdirs()
        downloader = SegmentedDownloader(root)
        _episodes.value = readIndex(root)
        restoreTasks(root)
        scope.launch { observeTasks() }
    }

    private fun restoreTasks(root: File) {
        val d = downloader ?: return
        val file = File(root, TASKS_FILE)
        if (!file.exists()) return
        runCatching {
            val type = object : TypeToken<List<DownloadTask>>() {}.type
            val list: List<DownloadTask> = gson.fromJson<List<DownloadTask>>(file.readText(), type).orEmpty()
            list.forEach { task ->
                val normalized = when (task.state) {
                    TaskState.RUNNING, TaskState.QUEUED -> task.copy(state = TaskState.PAUSED, speedBps = 0)
                    TaskState.DONE -> task
                    else -> task.copy(state = TaskState.PAUSED, speedBps = 0)
                }
                if (normalized.state != TaskState.DONE) d.enqueue(normalized.copy(state = TaskState.PAUSED))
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
        downloader ?: error("DownloadManager not initialized")

    private fun rootDir(): File {
        val ctx = appContext ?: error("not initialized")
        return File(ctx.getExternalFilesDir(null) ?: ctx.filesDir, ROOT)
    }

    private suspend fun observeTasks() {
        val d = downloader ?: return
        d.state.collect { list ->
            _tasks.value = list
            persistTasks()
            list.filter { it.state == TaskState.DONE }.forEach { done ->
                if (_episodes.value.none { it.key == done.key }) {
                    addEpisode(
                        OfflineEpisode(
                            key = done.key,
                            vodName = done.vodName,
                            episodeName = done.episodeName,
                            fileName = done.fileName,
                            url = done.url,
                            headers = done.headers,
                            totalBytes = done.totalBytes,
                        ),
                    )
                }
            }
        }
    }

    private fun readIndex(root: File): List<OfflineEpisode> {
        val file = File(root, INDEX_FILE)
        if (!file.exists()) return emptyList()
        return runCatching {
            val type = object : TypeToken<List<OfflineEpisode>>() {}.type
            gson.fromJson<List<OfflineEpisode>>(file.readText(), type).orEmpty()
        }.getOrElse { emptyList() }
    }

    private fun writeIndex(list: List<OfflineEpisode>) {
        runCatching {
            val root = rootDir()
            root.mkdirs()
            File(root, INDEX_FILE).writeText(gson.toJson(list))
        }
    }

    private fun addEpisode(ep: OfflineEpisode) {
        _episodes.value = _episodes.value + ep
        writeIndex(_episodes.value)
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
        val raw = "$vodName|$episodeName|$url"
        return HlsDownloader.fingerprint(raw).take(24)
    }

    /**
     * 单集入队。HLS 走分片合并，直链走多线程分片。
     */
    fun enqueue(
        vodName: String,
        episodeName: String,
        url: String,
        headers: Map<String, String>,
    ): String {
        val key = taskKeyOf(vodName, episodeName, url)
        if (_episodes.value.any { it.key == key }) return key
        val d = requireDownloader()
        val existing = d.snapshot().firstOrNull { it.key == key }
        if (existing != null && existing.state != TaskState.FAILED && existing.state != TaskState.CANCELED) return key
        val hls = HlsDownloader(headers)
        val isHls = hls.isHls(url)
        val fileName = if (isHls) "$key.ts" else guessFileName(key, url)
        d.enqueue(
            DownloadTask(
                key = key,
                vodName = vodName,
                episodeName = episodeName,
                url = url,
                headers = headers,
                fileName = fileName,
            ),
        )
        pump()
        appContext?.let { DownloadService.start(it) }
        return key
    }

    private fun guessFileName(key: String, url: String): String {
        val ext = url.substringBefore('?').substringAfterLast('.', "mp4").lowercase()
        val safe = if (ext.length in 2..4 && ext.all { it.isLetterOrDigit() }) ext else "mp4"
        return "$key.$safe"
    }

    private fun pump() {
        val d = requireDownloader()
        val pending = d.snapshot().filter { it.state == TaskState.QUEUED || it.state == TaskState.PAUSED }
        for (task in pending) {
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

    private suspend fun runTask(d: SegmentedDownloader, task: DownloadTask) {
        val hls = HlsDownloader(task.headers)
        if (hls.isHls(task.url)) {
            downloadHls(d, task, hls)
        } else {
            d.run(task.key)
        }
    }

    private suspend fun downloadHls(d: SegmentedDownloader, task: DownloadTask, hls: HlsDownloader) {
        val dir = d.taskDir(task.key)
        dir.mkdirs()
        d.beginExternal(task.key)
        val out = File(dir, task.fileName)
        val tmp = File(dir, task.fileName + ".tmp")
        try {
            val playlist = hls.parse(task.url)
            var total = 0L
            hls.download(
                playlist,
                tmp,
                onProgress = { written ->
                    total = written
                    d.updateExternalProgress(task.key, written)
                },
                isCanceled = { d.isCanceled(task.key) },
            )
            if (tmp.exists() && tmp.length() > 0) {
                if (out.exists()) out.delete()
                tmp.renameTo(out)
                d.markExternalDone(task.key, out.length())
            }
        } catch (t: Throwable) {
            AppLog.e("DownloadManager", t)
            d.markExternalFailed(task.key, t.message ?: t.javaClass.simpleName)
        } finally {
            d.endExternal(task.key)
        }
    }

    fun pause(key: String) = requireDownloader().pause(key)

    fun resume(key: String) {
        requireDownloader().markQueued(key)
        pump()
    }

    fun cancel(key: String) {
        requireDownloader().cancel(key)
        _episodes.value = _episodes.value.filterNot { it.key == key }
        writeIndex(_episodes.value)
    }

    fun deleteOffline(key: String) {
        cancel(key)
        requireDownloader().remove(key)
    }

    fun resumeAll() {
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
