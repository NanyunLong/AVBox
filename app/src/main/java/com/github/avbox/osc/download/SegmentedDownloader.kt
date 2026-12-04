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
    private val threadCount: Int = 8,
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
        if (task.state == TaskState.DONE) return@withContext
        // RUNNING 但 stops 里没有活跃标志 = 状态残留（上次进程被杀/异常没复位），
        // 不是真在下载，放行重跑。只有真活跃（stops 有 key）才挡重复启动。
        val active = stops.containsKey(key)
        if (task.state == TaskState.RUNNING && active) return@withContext
        com.github.avbox.osc.util.DiagLog.i("CACHE", "run enter ${task.episodeName} state=${task.state} active=$active")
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

    fun markExternalDone(key: String, size: Long, note: String? = null) {
        mutate(key) {
            it.copy(
                state = TaskState.DONE,
                totalBytes = size,
                doneBytes = size,
                speedBps = 0,
                error = note,
            )
        }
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
        // 直链下载整份委托给 FongMi 的 FmDownload（久经考验：探测合并进首个请求、并发分片、
        // If-Range/ETag 校验、断点续传、Range 不支持时降级顺序下载）。速度与探测准度对齐 EasyBox。
        com.github.avbox.osc.util.DiagLog.i("CACHE", "fm download enter ${task.episodeName}")
        mutate(key) { it.copy(state = TaskState.RUNNING, error = null) }
        val dir = taskDir(key)
        dir.mkdirs()
        val target = File(dir, task.fileName)
        val signal = android.os.CancellationSignal()
        // 监视 stop/cancel：置位即取消 FmDownload（它会保存分片元数据，下次续传）。
        // 用普通 Thread 而非 launch：这里没有 CoroutineScope，裸 launch 编译不过。
        // done 标志让 watcher 在正常完成后自行退出，不留悬挂线程。
        val done = java.util.concurrent.atomic.AtomicBoolean(false)
        val watcher = Thread {
            while (!done.get() && !stop.get() && !cancel.get()) {
                try {
                    Thread.sleep(200)
                } catch (_: InterruptedException) {
                    break
                }
            }
            if (stop.get() || cancel.get()) signal.cancel()
        }
        watcher.isDaemon = true
        watcher.start()
        com.github.avbox.osc.util.DiagLog.i("CACHE", "fm direct start url=${task.url.take(80)} threads=$threadCount")
        try {
            val dl = FmDownload(task.url, target)
            dl.threads(threadCount)
            dl.headers(task.headers)
            val ok: File? = withContext(Dispatchers.IO) {
                dl.get(signal, object : FmDownload.ProgressListener {
                    override fun onProgress(total: Long, bytes: Long, percent: Float) {
                        mutate(key) {
                            it.copy(
                                totalBytes = if (total > 0) total else it.totalBytes,
                                doneBytes = bytes,
                                speedBps = dl.getSpeed(),
                            )
                        }
                    }
                })
            }
            done.set(true)
            if (cancel.get()) {
                mutate(key) { it.copy(state = TaskState.CANCELED, speedBps = 0) }
            } else if (stop.get()) {
                mutate(key) { it.copy(state = TaskState.PAUSED, speedBps = 0) }
            } else if (ok != null && ok.exists()) {
                mutate(key) { it.copy(state = TaskState.DONE, doneBytes = ok.length(), totalBytes = ok.length(), speedBps = 0) }
                File(dir, COMPLETE_FLAG).writeText(task.url)
            } else {
                mutate(key) { it.copy(state = TaskState.FAILED, error = "download produced no file") }
            }
        } catch (t: Throwable) {
            AppLog.e("FmDownload", t)
            com.github.avbox.osc.util.DiagLog.e("CACHE", "fm direct error ${task.episodeName}", t)
            // 限并发的 CDN 会掐多连接（StreamReset/CANCEL/连接重置）：并发失败时
            // 降为 2 线程重试一次，还不行再降 1（单线程），保证"能下完"而不是整单失败。
            // 只对「真连接重置/超时」类网络错误重试降并发。用户主动停止/取消产生的
            // StreamReset CANCEL 不算——stop/cancel 标志已置位，且 message 含 CANCEL 的排除。
            val msg = t.message ?: ""
            val userStop = msg.contains("CANCEL", ignoreCase = true)
            val retryable = !cancel.get() && !stop.get() && !userStop && (
                msg.contains("reset", ignoreCase = true) || msg.contains("timeout", ignoreCase = true) ||
                    msg.contains("connect", ignoreCase = true) || msg.contains("unexpected", ignoreCase = true)
            )
            if (retryable && threadCount > 2) {
                com.github.avbox.osc.util.DiagLog.i("CACHE", "fm retry lower concurrency ${task.episodeName} threads=2")
                stop.set(false); cancel.set(false)
                downloadWithThreads(key, task, stop, cancel, 2)
                return
            }
            if (retryable && threadCount <= 2) {
                com.github.avbox.osc.util.DiagLog.i("CACHE", "fm retry single ${task.episodeName} threads=1")
                stop.set(false); cancel.set(false)
                downloadWithThreads(key, task, stop, cancel, 1)
                return
            }
            if (cancel.get()) {
                mutate(key) { it.copy(state = TaskState.CANCELED, speedBps = 0) }
            } else if (stop.get()) {
                mutate(key) { it.copy(state = TaskState.PAUSED, speedBps = 0) }
            } else {
                mutate(key) { it.copy(state = TaskState.FAILED, error = t.message ?: t.javaClass.simpleName) }
            }
        }
    }

    /** 指定线程数执行一次 FmDownload（供并发被掐后降级重试）。 */
    private suspend fun downloadWithThreads(
        key: String,
        task: DownloadTask,
        stop: AtomicBoolean,
        cancel: AtomicBoolean,
        threads: Int,
    ) {
        val dir = taskDir(key)
        dir.mkdirs()
        val target = File(dir, task.fileName)
        val signal = android.os.CancellationSignal()
        val done = java.util.concurrent.atomic.AtomicBoolean(false)
        val watcher = Thread {
            while (!done.get() && !stop.get() && !cancel.get()) {
                try { Thread.sleep(200) } catch (_: InterruptedException) { break }
            }
            if (stop.get() || cancel.get()) signal.cancel()
        }
        watcher.isDaemon = true
        watcher.start()
        try {
            val dl = FmDownload(task.url, target)
            dl.threads(threads)
            dl.headers(task.headers)
            val ok: File? = withContext(Dispatchers.IO) {
                dl.get(signal, object : FmDownload.ProgressListener {
                    override fun onProgress(total: Long, bytes: Long, percent: Float) {
                        mutate(key) {
                            it.copy(
                                totalBytes = if (total > 0) total else it.totalBytes,
                                doneBytes = bytes,
                                speedBps = dl.getSpeed(),
                            )
                        }
                    }
                })
            }
            done.set(true)
            if (cancel.get()) {
                mutate(key) { it.copy(state = TaskState.CANCELED, speedBps = 0) }
            } else if (stop.get()) {
                mutate(key) { it.copy(state = TaskState.PAUSED, speedBps = 0) }
            } else if (ok != null && ok.exists()) {
                mutate(key) { it.copy(state = TaskState.DONE, doneBytes = ok.length(), totalBytes = ok.length(), speedBps = 0) }
                File(dir, COMPLETE_FLAG).writeText(task.url)
            } else {
                mutate(key) { it.copy(state = TaskState.FAILED, error = "download produced no file") }
            }
        } catch (t: Throwable) {
            AppLog.e("FmDownload", t)
            com.github.avbox.osc.util.DiagLog.e("CACHE", "fm retry error ${task.episodeName} threads=$threads", t)
            if (cancel.get()) {
                mutate(key) { it.copy(state = TaskState.CANCELED, speedBps = 0) }
            } else if (stop.get()) {
                mutate(key) { it.copy(state = TaskState.PAUSED, speedBps = 0) }
            } else {
                mutate(key) { it.copy(state = TaskState.FAILED, error = t.message ?: t.javaClass.simpleName) }
            }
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

    /**
     * 探测总大小（多级 fallback，尽量探到以显示百分比）：
     * 1) GET + Range: bytes=0-0 → 206 时 Content-Range 斜杠后是真实总大小（最准）
     * 2) 同一响应若是 200 且带 Content-Length → 那就是全量大小
     * 3) HEAD → Content-Length 兜底
     * 全失败才返回 -1（此时 download 走固定块多线程，只显示下载量+网速）。
     */
    private fun probeServer(task: DownloadTask): Pair<Long, Boolean> {
        // 1) Range 首字节探测：206 带 Content-Range 最准
        runCatching {
            HttpFetch.range(task.url, 0L, 0L, task.headers).use { resp ->
                val cr = resp.header("Content-Range")?.substringAfter('/')?.trim()?.toLongOrNull()
                if (resp.code == 206 && cr != null && cr > 0) return Pair(cr, true)
                // 有的服务器忽略 Range 返回 200，但 Content-Length 是全量
                if (resp.code == 200) {
                    val cl = resp.header("Content-Length")?.toLongOrNull()
                    if (cl != null && cl > 0) return Pair(cl, false)
                }
            }
        }
        // 2) HEAD 兜底
        runCatching {
            HttpFetch.probe(task.url, task.headers).let { p ->
                if (p.ok && p.length > 0) return Pair(p.length, false)
            }
        }
        return Pair(-1L, false)
    }

    /**
     * total 未知的下载路径：固定块（8MB）+ 多线程动态认领，不依赖总大小。
     * 每个线程循环认领下一个未下载块、Range 下载、追加到 data.part 并记进度。
     * 只记「已下载字节」，不显示百分比（没有可信 total）。速度靠多线程块并发保证。
     */
    private suspend fun downloadUnknownTotal(
        key: String,
        task: DownloadTask,
        dataFile: File,
        stateFile: File,
        stop: AtomicBoolean,
        cancel: AtomicBoolean,
    ) {
        com.github.avbox.osc.util.DiagLog.i("CACHE", "downloadUnknownTotal ${task.episodeName} blocks=${UNKNOWN_BLOCK_SIZE / 1024}KB threads=$threadCount url=${task.url.take(70)}")
        mutate(key) { it.copy(totalBytes = -1L, doneBytes = 0L) }
        val lock = Any()
        val nextBlock = java.util.concurrent.atomic.AtomicLong(0L)
        var done = loadUnknownProgress(stateFile)
        // 块边界固定（8MB），进度文件只记已下载总字节 done；恢复时用 done/blockBytes 推出已完整块数
        val blockBytes = UNKNOWN_BLOCK_SIZE
        val initialBlocks = if (blockBytes > 0) done / blockBytes else 0L
        nextBlock.set(initialBlocks)
        var lastPublish = done
        var lastPublishTs = 0L
        mutate(key) { it.copy(doneBytes = done) }

        val threads = (0 until threadCount.coerceAtLeast(1)).map {
            Thread {
                runCatching {
                    val raf = RandomAccessFile(dataFile, "rw")
                    try {
                        var exhausted = false
                        while (!stop.get() && !cancel.get() && !exhausted) {
                            val idx = nextBlock.getAndIncrement()
                            val from = idx * blockBytes
                            var blockDone = 0L
                            HttpFetch.range(task.url, from, from + blockBytes - 1, task.headers).use { resp ->
                                if (!resp.isSuccessful && resp.code != 206) error("http ${resp.code}")
                                resp.body?.byteStream()?.use { input ->
                                    val buf = ByteArray(BUFFER)
                                    var pos = from
                                    while (true) {
                                        if (stop.get() || cancel.get()) return@use
                                        val n = input.read(buf)
                                        if (n <= 0) break
                                        synchronized(raf) {
                                            raf.seek(pos)
                                            raf.write(buf, 0, n)
                                        }
                                        pos += n
                                        blockDone += n
                                        var publishNow = false
                                        synchronized(lock) {
                                            done += n
                                            unknownDone = done
                                            val now = System.currentTimeMillis()
                                            if (done - lastPublish > 1_048_576L || now - lastPublishTs > 500) {
                                                lastPublish = done
                                                lastPublishTs = now
                                                publishNow = true
                                            }
                                        }
                                        if (publishNow) {
                                            mutate(key) { it.copy(doneBytes = done) }
                                            saveUnknownProgress(stateFile, done)
                                        }
                                    }
                                }
                            }
                            if (blockDone == 0L) exhausted = true // 空块：到文件末尾，无更多数据
                        }
                    } finally {
                        runCatching { raf.close() }
                    }
                }.onFailure { if (!stop.get() && !cancel.get()) throw it }
            }.apply { isDaemon = true }
        }
        threads.forEach { it.start() }
        var lastBytes = done
        var lastTs = System.currentTimeMillis()
        while (threads.any { it.isAlive }) {
            Thread.sleep(400)
            val now = System.currentTimeMillis()
            val cur = synchronized(lock) { done }
            if (now - lastTs >= 1000) {
                val bps = ((cur - lastBytes) * 1000.0 / (now - lastTs)).toLong()
                mutate(key) { it.copy(speedBps = bps) }
                lastBytes = cur
                lastTs = now
            }
            if (stop.get() || cancel.get()) {
                threads.forEach { it.interrupt() }
                break
            }
        }
        threads.forEach { it.join(3000) }
        synchronized(lock) { saveUnknownProgress(stateFile, done) }
        mutate(key) { it.copy(doneBytes = done) }
        if (stop.get() || cancel.get()) return
        if (done <= 0) error("empty download")
        renameToFinal(taskDir(key), task)
    }

    @Volatile
    private var unknownDone: Long = 0L

    private fun loadUnknownProgress(file: File): Long {
        if (!file.exists()) return 0L
        return runCatching {
            val text = file.readText().trim()
            if (text.isEmpty()) 0L
            else text.toLongOrNull() ?: 0L
        }.getOrDefault(0L)
    }

    private fun saveUnknownProgress(file: File, done: Long) {
        runCatching { file.writeText(done.toString()) }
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
            // 从真实下载连接的响应头回填总大小（比单独探测准）
            val realTotal = resp.header("Content-Range")?.substringAfter('/')?.trim()?.toLongOrNull()
                ?: resp.header("Content-Length")?.toLongOrNull()?.let { if (resp.code == 206) it + from else it }
            if (realTotal != null && realTotal > 0L) {
                mutate(task.key) { t -> if (realTotal > t.totalBytes) t.copy(totalBytes = realTotal) else t }
            }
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
            // 从真实下载连接的响应头回填总大小（比单独探测准）：
            // 206 → Content-Range 斜杠后是文件总大小；200 → Content-Length 是全量大小。
            val realTotal = resp.header("Content-Range")?.substringAfter('/')?.trim()?.toLongOrNull()
                ?: resp.header("Content-Length")?.toLongOrNull()?.let { if (resp.code == 206) it + already else it }
            if (realTotal != null && realTotal > 0L) {
                mutate(task.key) { t -> if (realTotal > t.totalBytes) t.copy(totalBytes = realTotal) else t }
            }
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
        private const val UNKNOWN_BLOCK_SIZE = 8L * 1024 * 1024
    }
}
