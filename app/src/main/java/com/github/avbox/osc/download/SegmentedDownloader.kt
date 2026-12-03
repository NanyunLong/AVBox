package com.github.avbox.osc.download

import com.github.avbox.osc.util.AppLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

enum class TaskState { QUEUED, RUNNING, PAUSED, DONE, FAILED, CANCELED }

data class SegmentRange(val start: Long, val end: Long)

data class DownloadTask(
    val key: String,
    val vodName: String,
    val episodeName: String,
    val url: String,
    val headers: Map<String, String>,
    val fileName: String,
    val totalBytes: Long = -1L,
    val doneBytes: Long = 0L,
    val state: TaskState = TaskState.QUEUED,
    val error: String? = null,
    val speedBps: Long = 0L,
    val createdAt: Long = System.currentTimeMillis(),
) {
    val progress: Float
        get() = if (totalBytes <= 0L) 0f else (doneBytes.toDouble() / totalBytes).toFloat().coerceIn(0f, 1f)
}

/**
 * 分片下载器。暂停语义：设置 stop 标志后线程把已完成进度落盘并退出，
 * 状态保持 PAUSED；只有 [cancel] 才会真正作废任务。
 */
class SegmentedDownloader(
    private val rootDir: File,
    private val threadCount: Int = 4,
) {

    private val tasks = ConcurrentHashMap<String, DownloadTask>()
    private val stops = ConcurrentHashMap<String, AtomicBoolean>()
    private val cancels = ConcurrentHashMap<String, AtomicBoolean>()

    private val _state = MutableStateFlow<List<DownloadTask>>(emptyList())
    val state: StateFlow<List<DownloadTask>> = _state.asStateFlow()

    fun taskDir(key: String): File = File(rootDir, key)

    fun isDownloaded(key: String): Boolean = File(rootDir, "$key/$COMPLETE_FLAG").exists()

    private fun publish() {
        _state.value = tasks.values.sortedByDescending { it.createdAt }
    }

    private fun mutate(key: String, block: (DownloadTask) -> DownloadTask) {
        val old = tasks[key] ?: return
        tasks[key] = block(old)
        publish()
    }

    fun snapshot(): List<DownloadTask> = tasks.values.sortedByDescending { it.createdAt }

    fun taskOf(key: String): DownloadTask? = tasks[key]

    fun put(task: DownloadTask) {
        tasks[task.key] = task
        publish()
    }

    suspend fun run(key: String) = withContext(Dispatchers.IO) {
        val task = tasks[key] ?: return@withContext
        if (task.state == TaskState.DONE || task.state == TaskState.RUNNING) return@withContext
        val stop = AtomicBoolean(false)
        val cancel = AtomicBoolean(false)
        stops[key] = stop
        cancels[key] = cancel
        mutate(key) { it.copy(state = TaskState.RUNNING, error = null) }
        try {
            download(key, task, stop, cancel)
            if (cancel.get()) {
                mutate(key) { it.copy(state = TaskState.CANCELED) }
            } else if (stop.get()) {
                mutate(key) { it.copy(state = TaskState.PAUSED, speedBps = 0) }
            } else {
                mutate(key) { it.copy(state = TaskState.DONE, doneBytes = it.totalBytes) }
            }
        } catch (t: Throwable) {
            if (cancel.get()) {
                mutate(key) { it.copy(state = TaskState.CANCELED) }
            } else if (stop.get()) {
                mutate(key) { it.copy(state = TaskState.PAUSED, speedBps = 0) }
            } else {
                AppLog.e("Downloader", t)
                mutate(key) { it.copy(state = TaskState.FAILED, error = t.message ?: t.javaClass.simpleName) }
            }
        } finally {
            stops.remove(key)
            cancels.remove(key)
        }
    }

    fun pause(key: String) {
        // 任务可能还没开始（stops 里没有），先确保有标志再置位
        stops.getOrPut(key) { AtomicBoolean(false) }.set(true)
        mutate(key) { it.copy(state = TaskState.PAUSED, speedBps = 0) }
    }

    fun isStopped(key: String): Boolean = stops[key]?.get() == true

    fun isCanceled(key: String): Boolean = cancels[key]?.get() == true

    fun markExternalRunning(key: String) {
        mutate(key) { it.copy(state = TaskState.RUNNING, error = null) }
    }

    fun setExternalTotalPreserveDone(key: String, total: Long) {
        if (total > 0) mutate(key) { it.copy(totalBytes = total) }
    }

    fun markQueued(key: String) {
        // 清除旧的暂停标志，否则 resume 后线程立刻又停住
        stops[key]?.set(false)
        mutate(key) { it.copy(state = TaskState.QUEUED, error = null, speedBps = 0) }
    }

    fun beginExternal(key: String) {
        stops[key] = AtomicBoolean(false)
        cancels[key] = AtomicBoolean(false)
    }

    fun endExternal(key: String) {
        stops.remove(key)
        cancels.remove(key)
    }

    fun updateExternalProgress(key: String, total: Long, done: Long, speed: Long) {
        mutate(key) {
            it.copy(totalBytes = total, doneBytes = done, speedBps = speed)
        }
    }

    fun updateExternalProgress(key: String, done: Long) {
        mutate(key) { it.copy(doneBytes = done) }
    }

    /** HLS 先算出总字节数，UI 才能显示百分比。 */
    fun setExternalTotal(key: String, total: Long) {
        // 只在拿到更可信的估值时更新，且绝不清空已下载量
        if (total > 0) mutate(key) {
            if (it.totalBytes <= 0 || total > it.totalBytes) {
                it.copy(totalBytes = total)
            } else {
                it
            }
        }
    }

    fun markExternalDone(key: String, size: Long) {
        mutate(key) { it.copy(state = TaskState.DONE, totalBytes = size, doneBytes = size, speedBps = 0) }
    }

    fun markExternalFailed(key: String, msg: String) {
        mutate(key) { it.copy(state = TaskState.FAILED, error = msg, speedBps = 0) }
    }

    fun markExternalPaused(key: String) {
        mutate(key) { it.copy(state = TaskState.PAUSED, speedBps = 0) }
    }

    /** 取消：中断线程、彻底移除任务与目录，不再参与恢复。 */
    fun cancel(key: String) {
        cancels[key]?.set(true)
        stops[key]?.set(true)
        tasks.remove(key)
        publish()
        runCatching { taskDir(key).deleteRecursively() }
    }

    fun remove(key: String) = cancel(key)

    private suspend fun download(key: String, task: DownloadTask, stop: AtomicBoolean, cancel: AtomicBoolean) {
        val dir = taskDir(key)
        dir.mkdirs()
        val dataFile = File(dir, DATA_NAME)
        val stateFile = File(dir, PROGRESS_NAME)
        // 断点续传：从上次已下载位置继续（progress.txt 单值 "0:已下载字节"）
        val already = loadProgress(stateFile)
        var done = already
        mutate(key) { it.copy(doneBytes = already) }
        val raf = RandomAccessFile(dataFile, "rw")
        try {
            // 用 Range: bytes=already- 直接发起下载（不做 HEAD/GET 主动探测，兼容性最好）。
            // 服务器返回 206 → 支持 Range，Content-Range 的总值=总大小，从 already 续传；
            // 返回 200 → 不支持 Range，从 0 全量下载（清空进度）。
            HttpFetch.range(task.url, already, null, task.headers).use { resp ->
                if (!resp.isSuccessful) error("http ${resp.code}")
                val supportsRange = resp.code == 206
                var start = already
                var total = -1L
                val cr = resp.header("Content-Range")
                if (cr != null) {
                    // 形如 "bytes 1048576-2097151/4194304"
                    val totalPart = cr.substringAfter('/', "").trim()
                    if (totalPart.isNotEmpty() && totalPart != "*") total = totalPart.toLongOrNull() ?: -1L
                }
                if (total <= 0) total = resp.header("Content-Length")?.toLongOrNull() ?: -1L
                if (!supportsRange && already > 0) {
                    start = 0; done = 0; total = resp.header("Content-Length")?.toLongOrNull() ?: -1L
                    mutate(key) { it.copy(totalBytes = total, doneBytes = 0) }
                } else if (total > 0) {
                    mutate(key) { it.copy(totalBytes = total) }
                }
                if (total > 0) raf.setLength(total)
                val body = resp.body ?: error("empty body")
                val input = body.byteStream()
                val buf = ByteArray(BUFFER)
                var pos = start
                input.use { ins ->
                    while (true) {
                        if (stop.get() || cancel.get()) return
                        val n = ins.read(buf)
                        if (n <= 0) break
                        synchronized(raf) { raf.seek(pos); raf.write(buf, 0, n) }
                        pos += n
                        done += n
                        mutate(key) { it.copy(doneBytes = done) }
                    }
                }
                if (stop.get() || cancel.get()) return
                saveProgress(stateFile, done)
                if (total > 0 && dataFile.length() != total) {
                    throw IllegalStateException("size mismatch ${dataFile.length()} != $total")
                }
                renameToFinal(dir, task)
            }
        } finally {
            runCatching { raf.close() }
        }
    }

    private fun renameToFinal(dir: File, task: DownloadTask) {
        val dataFile = File(dir, DATA_NAME)
        val finalFile = File(dir, task.fileName)
        if (finalFile.exists()) finalFile.delete()
        if (!dataFile.renameTo(finalFile)) {
            dataFile.copyTo(finalFile, overwrite = true)
            dataFile.delete()
        }
        File(dir, PROGRESS_NAME).delete()
        File(dir, COMPLETE_FLAG).writeText(task.url)
    }

    private fun planSegments(total: Long): List<SegmentRange> {
        if (total <= 0L) return listOf(SegmentRange(0L, Long.MAX_VALUE))
        val count = threadCount.coerceAtLeast(1)
        val chunk = total / count
        return (0 until count).map { i ->
            val start = i * chunk
            val end = if (i == count - 1) total - 1 else (start + chunk - 1)
            SegmentRange(start, end)
        }
    }

    private fun probeTotalBytes(task: DownloadTask): Long {
        var total = HttpFetch.contentLength(task.url, task.headers)
        if (total <= 0) total = HttpFetch.contentLengthByGet(task.url, task.headers)
        return total
    }

    private fun fetchSegment(
        task: DownloadTask,
        seg: SegmentRange,
        already: Long,
        raf: RandomAccessFile,
        stop: AtomicBoolean,
        cancel: AtomicBoolean,
        onDelta: (Long) -> Unit,
    ) {
        if (seg.end == Long.MAX_VALUE) {
            fetchWhole(task, already, raf, stop, cancel, onDelta)
            return
        }
        val from = seg.start + already
        if (from > seg.end) return
        HttpFetch.range(task.url, from, seg.end, task.headers).use { resp ->
            if (resp.code != 206 && resp.code != 200) error("http ${resp.code}")
            // 服务器不支持 Range（返回 200 而非 206）且 already > 0：无法续传，报错。
            // 继续写会导致数据错乱（从 0 读数据写到 from 位置）。
            if (resp.code == 200 && already > 0) error("server not support range resume")
            val startPos = if (resp.code == 206) from else seg.start
            resp.body?.byteStream()?.use { input ->
                val buf = ByteArray(BUFFER)
                var pos = startPos
                while (true) {
                    if (stop.get() || cancel.get()) return
                    val n = input.read(buf)
                    if (n <= 0) break
                    synchronized(raf) {
                        raf.seek(pos)
                        raf.write(buf, 0, n)
                    }
                    pos += n
                    onDelta(n.toLong())
                }
            }
        }
    }

    private fun fetchWhole(
        task: DownloadTask,
        already: Long,
        raf: RandomAccessFile,
        stop: AtomicBoolean,
        cancel: AtomicBoolean,
        onDelta: (Long) -> Unit,
    ) {
        // 从 already 位置续传：Range: bytes=already- （end=null 表示到文件末尾）
        HttpFetch.range(task.url, already, null, task.headers).use { resp ->
            if (!resp.isSuccessful) error("http ${resp.code}")
            // 服务器不支持 Range（返回 200 而非 206）且 already > 0：无法续传，报错让用户重新下载。
            // 如果继续写会导致数据错乱（从 0 读数据写到 already 位置）。
            if (resp.code != 206 && already > 0) error("server not support range resume")
            val startPos = if (resp.code == 206) already else 0L
            resp.body?.byteStream()?.use { input ->
                val buf = ByteArray(BUFFER)
                var pos = startPos
                while (true) {
                    if (stop.get() || cancel.get()) return
                    val n = input.read(buf)
                    if (n <= 0) break
                    synchronized(raf) {
                        raf.seek(pos)
                        raf.write(buf, 0, n)
                    }
                    pos += n
                    onDelta(n.toLong())
                }
            }
        }
    }

    /** 读已下载字节数（单值进度："0:已下载字节"）。 */
    private fun loadProgress(file: File): Long {
        if (!file.exists()) return 0L
        return runCatching {
            file.readLines().firstOrNull()?.substringAfter(':')?.toLongOrNull() ?: 0L
        }.getOrDefault(0L)
    }

    private fun saveProgress(file: File, done: Long) {
        runCatching { file.writeText("0:$done") }
    }

    companion object {
        private const val DATA_NAME = "data.part"
        private const val PROGRESS_NAME = "progress.txt"
        private const val COMPLETE_FLAG = ".complete"
        private const val BUFFER = 64 * 1024
    }
}
