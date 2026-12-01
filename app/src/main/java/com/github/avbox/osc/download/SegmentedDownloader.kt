package com.github.avbox.osc.download

import com.github.avbox.osc.util.AppLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.min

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

class SegmentedDownloader(
    private val rootDir: File,
    private val threadCount: Int = 4,
) {

    private val tasks = ConcurrentHashMap<String, DownloadTask>()
    private val controls = ConcurrentHashMap<String, AtomicBoolean>()
    private val mutex = Mutex()

    private val _state = MutableStateFlow<List<DownloadTask>>(emptyList())
    val state: StateFlow<List<DownloadTask>> = _state.asStateFlow()

    fun taskDir(key: String): File = File(rootDir, key)

    fun isDownloaded(key: String): Boolean =
        File(rootDir, "$key/$COMPLETE_FLAG").exists()

    private fun publish() {
        _state.value = tasks.values.sortedByDescending { it.createdAt }
    }

    private fun mutate(key: String, block: (DownloadTask) -> DownloadTask) {
        tasks.computeIfPresent(key) { _, old -> block(old).also { publish() } }
    }

    fun snapshot(): List<DownloadTask> = tasks.values.sortedByDescending { it.createdAt }

    fun enqueue(task: DownloadTask) {
        tasks[task.key] = task.copy(state = TaskState.QUEUED)
        publish()
    }

    suspend fun run(key: String) = withContext(Dispatchers.IO) {
        val task = tasks[key] ?: return@withContext
        if (task.state == TaskState.DONE || task.state == TaskState.RUNNING) return@withContext
        val cancel = AtomicBoolean(false)
        controls[key] = cancel
        mutate(key) { it.copy(state = TaskState.RUNNING, error = null) }
        try {
            download(key, task, cancel)
            mutate(key) { it.copy(state = TaskState.DONE, doneBytes = it.totalBytes) }
            File(taskDir(key), COMPLETE_FLAG).writeText(task.url)
        } catch (t: Throwable) {
            if (cancel.get()) {
                mutate(key) { it.copy(state = TaskState.CANCELED) }
            } else {
                AppLog.e("Downloader", t)
                mutate(key) { it.copy(state = TaskState.FAILED, error = t.message ?: t.javaClass.simpleName) }
            }
        } finally {
            controls.remove(key)
        }
    }

    fun pause(key: String) {
        controls[key]?.set(true)
        mutate(key) { it.copy(state = TaskState.PAUSED) }
    }

    fun markQueued(key: String) {
        mutate(key) { it.copy(state = TaskState.QUEUED, error = null) }
    }

    fun isCanceled(key: String): Boolean = controls[key]?.get() == true

    fun beginExternal(key: String) {
        controls[key] = AtomicBoolean(false)
    }

    fun endExternal(key: String) {
        controls.remove(key)
    }

    fun updateExternalProgress(key: String, done: Long) {
        mutate(key) { it.copy(doneBytes = done, totalBytes = if (it.totalBytes > 0) it.totalBytes else done) }
    }

    fun markExternalDone(key: String, size: Long) {
        mutate(key) { it.copy(state = TaskState.DONE, totalBytes = size, doneBytes = size) }
    }

    fun markExternalFailed(key: String, msg: String) {
        mutate(key) { it.copy(state = TaskState.FAILED, error = msg) }
    }

    fun cancel(key: String) {
        controls[key]?.set(true)
        mutate(key) { it.copy(state = TaskState.CANCELED) }
        taskDir(key).deleteRecursively()
        publish()
    }

    fun remove(key: String) {
        controls[key]?.set(true)
        tasks.remove(key)
        taskDir(key).deleteRecursively()
        publish()
    }

    private suspend fun download(key: String, task: DownloadTask, cancel: AtomicBoolean) {
        val dir = taskDir(key)
        dir.mkdirs()
        val total = probeTotalBytes(task)
        mutate(key) { it.copy(totalBytes = total) }
        val dataFile = File(dir, DATA_NAME)
        val segments = planSegments(total)
        val raf = RandomAccessFile(dataFile, "rw")
        val stateFile = File(dir, PROGRESS_NAME)
        val doneMap = loadProgress(stateFile, segments.size)
        val lock = Any()
        var baseDone = doneMap.values.sum()

        try {
            if (total > 0) raf.setLength(total)
            val jobs = segments.mapIndexed { idx, seg ->
                val already = doneMap[idx] ?: 0L
                if (already >= seg.end - seg.start + 1) null
                else Thread {
                    try {
                        fetchSegment(task, seg, already, raf, cancel) { delta ->
                            synchronized(lock) {
                                baseDone += delta
                                mutate(key) { it.copy(doneBytes = baseDone) }
                            }
                        }
                        synchronized(lock) {
                            doneMap[idx] = seg.end - seg.start + 1
                            saveProgress(stateFile, doneMap)
                        }
                    } catch (t: Throwable) {
                        if (!cancel.get()) throw t
                    }
                }
            }.filterNotNull()
            jobs.forEach { it.start() }
            var lastBytes = baseDone
            var lastTs = System.currentTimeMillis()
            while (jobs.any { it.isAlive }) {
                Thread.sleep(500)
                val now = System.currentTimeMillis()
                val cur = synchronized(lock) { baseDone }
                if (now - lastTs >= 1000) {
                    val bps = ((cur - lastBytes) * 1000.0 / (now - lastTs)).toLong()
                    mutate(key) { it.copy(speedBps = bps) }
                    lastBytes = cur
                    lastTs = now
                }
                if (cancel.get()) {
                    jobs.forEach { it.interrupt() }
                    break
                }
            }
            jobs.forEach { it.join(3000) }
            if (cancel.get()) return
            if (total > 0 && dataFile.length() != total) {
                throw IllegalStateException("size mismatch ${dataFile.length()} != $total")
            }
            renameToFinal(dir, task)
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
        val conn = openConnection(task, true)
        return try {
            val len = conn.contentLengthLong
            if (len > 0) return len
            val range = conn.getHeaderField("Content-Range")
            range?.substringAfter('/')?.toLongOrNull() ?: -1L
        } finally {
            runCatching { conn.disconnect() }
        }
    }

    private fun openConnection(task: DownloadTask, head: Boolean): HttpURLConnection {
        val conn = URL(task.url).openConnection() as HttpURLConnection
        conn.connectTimeout = 15000
        conn.readTimeout = 30000
        conn.instanceFollowRedirects = true
        conn.requestMethod = if (head) "HEAD" else "GET"
        task.headers.forEach { (k, v) -> runCatching { conn.setRequestProperty(k, v) } }
        conn.setRequestProperty("Accept-Encoding", "identity")
        return conn
    }

    private fun fetchSegment(
        task: DownloadTask,
        seg: SegmentRange,
        already: Long,
        raf: RandomAccessFile,
        cancel: AtomicBoolean,
        onDelta: (Long) -> Unit,
    ) {
        if (seg.end == Long.MAX_VALUE) {
            fetchWhole(task, raf, cancel, onDelta)
            return
        }
        val from = seg.start + already
        if (from > seg.end) return
        val conn = openConnection(task, false)
        conn.setRequestProperty("Range", "bytes=$from-${seg.end}")
        try {
            val code = conn.responseCode
            if (code != 206 && code != 200) error("http $code")
            conn.inputStream.use { input ->
                val buf = ByteArray(BUFFER)
                var pos = from
                while (true) {
                    if (cancel.get()) return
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
        } finally {
            runCatching { conn.disconnect() }
        }
    }

    private fun fetchWhole(task: DownloadTask, raf: RandomAccessFile, cancel: AtomicBoolean, onDelta: (Long) -> Unit) {
        val conn = openConnection(task, false)
        try {
            conn.inputStream.use { input ->
                val buf = ByteArray(BUFFER)
                var pos = 0L
                while (true) {
                    if (cancel.get()) return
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
        } finally {
            runCatching { conn.disconnect() }
        }
    }

    private fun loadProgress(file: File, size: Int): MutableMap<Int, Long> {
        val map = mutableMapOf<Int, Long>()
        if (!file.exists()) return map
        runCatching {
            file.readLines().forEach { line ->
                val parts = line.split(':')
                if (parts.size == 2) {
                    val idx = parts[0].toIntOrNull() ?: return@forEach
                    val v = parts[1].toLongOrNull() ?: return@forEach
                    if (idx in 0 until size) map[idx] = v
                }
            }
        }
        return map
    }

    private fun saveProgress(file: File, map: Map<Int, Long>) {
        runCatching { file.writeText(map.entries.joinToString("\n") { "${it.key}:${it.value}" }) }
    }

    companion object {
        private const val DATA_NAME = "data.part"
        private const val PROGRESS_NAME = "progress.txt"
        private const val COMPLETE_FLAG = ".complete"
        private const val BUFFER = 64 * 1024
    }
}
