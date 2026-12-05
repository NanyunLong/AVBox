package com.github.avbox.osc.download

import com.github.avbox.osc.util.AppLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

enum class TaskState { QUEUED, RUNNING, PAUSED, DONE, FAILED, CANCELED }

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
) {
    // 直链分片并发 = 并发连接数。每次读设置，改完立即生效（不用重启）。
    // 默认 8 对齐 515edad（实测最快那版）。
    private val threadCount: Int
        get() = com.github.avbox.osc.util.KV.get(
            com.github.avbox.osc.util.KVKeys.DOWNLOAD_THREADS,
            com.github.avbox.osc.util.KVKeys.DOWNLOAD_THREADS_DEFAULT,
        ).coerceIn(2, 16)  // 上限 16 与 FmDownload.MAX_PARTS 一致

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
        com.github.avbox.osc.util.DiagLog.i("CACHE", "run enter ${task.episodeName} state=${task.state} active=$active (resume/pump)")
        // 继承已有的 stop/cancel 标志：入队后立刻点暂停时，pause() 先置了 stops=true，
        // 旧实现用全新 false 标志覆盖导致暂停被无视、自动开下。
        val stop = stops[key] ?: AtomicBoolean(false)
        val cancel = cancels[key] ?: AtomicBoolean(false)
        stops[key] = stop
        cancels[key] = cancel
        mutate(key) { it.copy(state = TaskState.RUNNING, error = null) }
        try {
            // download() 吞掉一切异常并自行置 FAILED 后正常返回（旧实现 run 收尾
            // 只看标志位，把 FAILED 覆盖成 DONE → 文件不存在却显示已完成）。
            // 现在按返回的终态判定：FAILED 分支不覆盖（error 已由 download 写入）。
            when (download(key, task, stop, cancel)) {
                TaskState.CANCELED -> mutate(key) { it.copy(state = TaskState.CANCELED) }
                TaskState.PAUSED -> mutate(key) { it.copy(state = TaskState.PAUSED, speedBps = 0) }
                TaskState.DONE -> mutate(key) { it.copy(state = TaskState.DONE, doneBytes = it.totalBytes) }
                else -> { /* FAILED 已由 download 内部置位（含 error），不覆盖 */ }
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
        com.github.avbox.osc.util.DiagLog.i("CACHE", "pause $key")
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
        com.github.avbox.osc.util.DiagLog.i("CACHE", "cancel $key")
        cancels[key]?.set(true)
        stops[key]?.set(true)
        tasks.remove(key)
        publish()
        runCatching { taskDir(key).deleteRecursively() }
    }

    fun remove(key: String) = cancel(key)

    /** 直链下载：返回最终任务状态（SUCCESS 之外所有路径都自行置位含 error 的状态）。 */
    private suspend fun download(key: String, task: DownloadTask, stop: AtomicBoolean, cancel: AtomicBoolean): TaskState {
        // 直链下载整份委托给 FongMi 的 FmDownload（久经考验：探测合并进首个请求、并发分片、
        // If-Range/ETag 校验、断点续传、Range 不支持时降级顺序下载）。速度与探测准度对齐 EasyBox。
        com.github.avbox.osc.util.DiagLog.i("CACHE", "fm download enter ${task.episodeName}")
        mutate(key) { it.copy(state = TaskState.RUNNING, error = null) }
        val dir = taskDir(key)
        dir.mkdirs()
        // （守卫已在 run() 处理，此处不会再有 RUNNING 残留路径）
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
            if (stop.get() || cancel.get()) {
                // 区分本地取消与服务器 RST_STREAM(CANCEL)：这条日志出现=本机置位了 stop/cancel
                com.github.avbox.osc.util.DiagLog.i(
                    "CACHE",
                    "watcher local-stop ${task.episodeName} stop=${stop.get()} cancel=${cancel.get()}",
                )
                signal.cancel()
            }
        }
        watcher.isDaemon = true
        watcher.start()
        com.github.avbox.osc.util.DiagLog.i("CACHE", "fm direct start url=${task.url.take(80)} threads=$threadCount")
        try {
            // finally done.set(true)：失败/重试路径也退出 watcher（旧实现泄漏轮询线程）
            val dl = FmDownload(task.url, target)
            dl.threads(threadCount)
            dl.headers(task.headers)
            val ok: File? = withContext(Dispatchers.IO) {
                dl.get(signal, object : FmDownload.ProgressListener {
                    var lastLogTs = 0L
                    override fun onProgress(total: Long, bytes: Long, percent: Float) {
                        val now = System.currentTimeMillis()
                        // 每 2s 记一次速度+并发任务数：确认"达不到巅峰"是限速还是多任务分流
                        if (now - lastLogTs > 2000) {
                            lastLogTs = now
                            com.github.avbox.osc.util.DiagLog.i(
                                "CACHE",
                                "fm progress ${task.episodeName} done=${bytes / 1e6}MB speed=${dl.getSpeed() / 1e6}MB/s threads=$threadCount",
                            )
                        }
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
            if (cancel.get()) {
                mutate(key) { it.copy(state = TaskState.CANCELED, speedBps = 0) }
                return TaskState.CANCELED
            } else if (stop.get()) {
                mutate(key) { it.copy(state = TaskState.PAUSED, speedBps = 0) }
                return TaskState.PAUSED
            } else if (ok != null && ok.exists()) {
                mutate(key) { it.copy(state = TaskState.DONE, doneBytes = ok.length(), totalBytes = ok.length(), speedBps = 0) }
                File(dir, COMPLETE_FLAG).writeText(task.url)
                return TaskState.DONE
            } else {
                mutate(key) { it.copy(state = TaskState.FAILED, error = "download produced no file") }
                return TaskState.FAILED
            }
        } catch (t: Throwable) {
            AppLog.e("FmDownload", t)
            com.github.avbox.osc.util.DiagLog.i(
                "CACHE",
                "fm direct error ${task.episodeName} stop=${stop.get()} cancel=${cancel.get()} done=${done.get()} msg=${t.message?.take(60)}",
            )
            com.github.avbox.osc.util.DiagLog.e("CACHE", "fm direct error ${task.episodeName}", t)
            // 限并发的 CDN 会掐多连接（StreamReset/CANCEL/连接重置）：并发失败时
            // 降为 2 线程重试一次，还不行再降 1（单线程），保证"能下完"而不是整单失败。
            // 用户主动停止/取消由 stop/cancel 标志判断，不看异常 message——
            // StreamResetException 的 "CANCEL" 是 HTTP/2 的 RST_STREAM 错误码（服务器行为），
            // 不是用户取消。515edad 版本正是靠这个逻辑在被掐后降线程仍然下完。
            val msg = t.message ?: ""
            // "stream was reset: CANCEL" 是 HTTP/2 服务器 RST_STREAM（CDN 掐并发），必须降线程重试，
            // 即使 stop/cancel 标志被误设也要救回来——用户真取消时 message 是 "Canceled" 而非 stream reset。
            // 重试判定（对齐 515edad）：只有 stop/cancel 都未置位才是"网络失败"，
            // 可降线程重试。StreamResetException: CANCEL 是 watcher 检测到用户停止后
            // 取消 CancellationSignal 导致的，属于用户主动停，不是真失败——不重试，
            // 否则会把用户停掉的下载又拉起来。
            val retryable = !cancel.get() && !stop.get() && (
                msg.contains("reset", ignoreCase = true) || msg.contains("timeout", ignoreCase = true) ||
                    msg.contains("connect", ignoreCase = true) || msg.contains("unexpected", ignoreCase = true) ||
                    msg.contains("unable to resolve", ignoreCase = true) || msg.contains("failed to connect", ignoreCase = true)
            )
            // 两类可重试失败要分开处理：
            // ① stream was reset / RST_STREAM = HTTP/2 服务器掐流（CDN 限并发）→ 降线程重试有效
            // ② Connection reset / connect failed / timeout = 断网或网络闪断 →
            //    降线程是错的（实测断网 10s 重连后一直 2 线程慢速下载）：
            //    等待网络恢复后用【原线程数】继续，并清 DNS 缓存（重连后 IP 可能已变）
            val isCdnThrottle = msg.contains("stream was reset", ignoreCase = true) ||
                msg.contains("RST_STREAM", ignoreCase = true)
            if (retryable && isCdnThrottle && threadCount > 2) {
                com.github.avbox.osc.util.DiagLog.i("CACHE", "fm retry lower concurrency ${task.episodeName} threads=2 (cdn throttle)")
                stop.set(false); cancel.set(false)
                return downloadWithThreads(key, task, stop, cancel, 2)
            }
            if (retryable && isCdnThrottle && threadCount <= 2) {
                com.github.avbox.osc.util.DiagLog.i("CACHE", "fm retry single ${task.episodeName} threads=1 (cdn throttle)")
                stop.set(false); cancel.set(false)
                return downloadWithThreads(key, task, stop, cancel, 1)
            }
            if (retryable && !isCdnThrottle) {
                // 断网/闪断：3s×最多 4 次等网络恢复，原线程数继续（用户确认断网重连自动续下是对的）
                com.github.avbox.osc.util.DiagLog.i(
                    "CACHE",
                    "fm network-flap retry ${task.episodeName} threads=$threadCount msg=${msg.take(50)}",
                )
                var st = TaskState.FAILED
                var attempt = 0
                while (attempt < 4 && !stop.get() && !cancel.get()) {
                    kotlinx.coroutines.delay(3000)
                    if (stop.get() || cancel.get()) break
                    runCatching { com.github.avbox.osc.net.CachingDns.clear() }  // 重连后 DNS 可能已变
                    stop.set(false); cancel.set(false)
                    st = downloadWithThreads(key, task, stop, cancel, threadCount)
                    if (st != TaskState.FAILED) return st
                    attempt++
                }
                return st
            }
            if (cancel.get()) {
                mutate(key) { it.copy(state = TaskState.CANCELED, speedBps = 0) }
                return TaskState.CANCELED
            } else if (stop.get()) {
                mutate(key) { it.copy(state = TaskState.PAUSED, speedBps = 0) }
                return TaskState.PAUSED
            } else {
                mutate(key) { it.copy(state = TaskState.FAILED, error = t.message ?: t.javaClass.simpleName) }
                return TaskState.FAILED
            }
        } finally {
            done.set(true)
        }
    }

    /** 指定线程数执行一次 FmDownload（供并发被掐后降级重试）。 */
    private suspend fun downloadWithThreads(
        key: String,
        task: DownloadTask,
        stop: AtomicBoolean,
        cancel: AtomicBoolean,
        threads: Int,
    ): TaskState {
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
                    var lastLogTs = 0L
                    override fun onProgress(total: Long, bytes: Long, percent: Float) {
                        val now = System.currentTimeMillis()
                        // 每 2s 记一次速度+并发任务数：确认"达不到巅峰"是限速还是多任务分流
                        if (now - lastLogTs > 2000) {
                            lastLogTs = now
                            com.github.avbox.osc.util.DiagLog.i(
                                "CACHE",
                                "fm progress ${task.episodeName} done=${bytes / 1e6}MB speed=${dl.getSpeed() / 1e6}MB/s threads=$threadCount",
                            )
                        }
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
            if (cancel.get()) {
                mutate(key) { it.copy(state = TaskState.CANCELED, speedBps = 0) }
                return TaskState.CANCELED
            } else if (stop.get()) {
                mutate(key) { it.copy(state = TaskState.PAUSED, speedBps = 0) }
                return TaskState.PAUSED
            } else if (ok != null && ok.exists()) {
                mutate(key) { it.copy(state = TaskState.DONE, doneBytes = ok.length(), totalBytes = ok.length(), speedBps = 0) }
                File(dir, COMPLETE_FLAG).writeText(task.url)
                return TaskState.DONE
            } else {
                mutate(key) { it.copy(state = TaskState.FAILED, error = "download produced no file") }
                return TaskState.FAILED
            }
        } catch (t: Throwable) {
            AppLog.e("FmDownload", t)
            com.github.avbox.osc.util.DiagLog.e("CACHE", "fm retry error ${task.episodeName} threads=$threads", t)
            if (cancel.get()) {
                mutate(key) { it.copy(state = TaskState.CANCELED, speedBps = 0) }
                return TaskState.CANCELED
            } else if (stop.get()) {
                mutate(key) { it.copy(state = TaskState.PAUSED, speedBps = 0) }
                return TaskState.PAUSED
            } else {
                mutate(key) { it.copy(state = TaskState.FAILED, error = t.message ?: t.javaClass.simpleName) }
                return TaskState.FAILED
            }
        } finally {
            done.set(true)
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

    companion object {
        private const val DATA_NAME = "data.part"
        private const val PROGRESS_NAME = "progress.txt"
        private const val COMPLETE_FLAG = ".complete"
        private const val BUFFER = 64 * 1024
    }
}
