package com.github.avbox.osc.download

import android.content.Context
import com.github.catvod.net.OkHttp
import com.github.avbox.osc.util.AppLog
import com.github.avbox.osc.util.DiagLog
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * aria2 RPC 封装：起一个后台 aria2c 进程，通过 JSON-RPC 控制下载。
 * 多连接分片下载（默认 16 连接），自动重试、断点续传。
 */
object Aria2Rpc {

    private const val RPC_PORT = 16800
    private const val RPC_URL = "http://127.0.0.1:$RPC_PORT/jsonrpc"
    private var process: Process? = null
    private var started = false

    /** 启动 aria2c 进程（幂等）。 */
    fun start(context: Context) {
        if (started) return
        try {
            val dir = File(context.cacheDir, "aria2").apply { mkdirs() }
            val conf = File(dir, "aria2.conf").apply {
                writeText("""
                    enable-rpc=true
                    rpc-listen-all=false
                    rpc-listen-port=$RPC_PORT
                    rpc-secret=taobox
                    dir=$dir
                    max-concurrent-downloads=5
                    split=16
                    max-connection-per-server=16
                    min-split-size=1M
                    continue=true
                    retry-wait=2
                    timeout=30
                    connect-timeout=15
                    file-allocation=none
                    allow-overwrite=true
                    auto-file-renaming=false
                    log=$dir/aria2.log
                    log-level=warn
                """.trimIndent())
            }
            val cmd = arrayOf(
                "aria2c",
                "--conf-path=${conf.absolutePath}",
                "--daemon=true",
            )
            process = Runtime.getRuntime().exec(cmd)
            started = true
            Thread.sleep(1500)
            DiagLog.i("ARIA2", "started")
        } catch (e: Exception) {
            AppLog.e("Aria2Rpc", e)
        }
    }

    /** 停止进程。 */
    fun stop() {
        process?.destroy()
        process = null
        started = false
    }

    /** 添加下载任务。返回 GID。 */
    fun addUri(url: String, headers: Map<String, String>, dir: String, filename: String): String? {
        val params = JSONArray().apply {
            put("taobox")
            put(JSONArray().apply { put(url) })
            put(JSONObject().apply {
                put("dir", dir)
                put("out", filename)
                put("split", "16")
                put("max-connection-per-server", "16")
                put("min-split-size", "1M")
                put("continue", "true")
                // 断点续传关键三件套：
                // allow-overwrite：文件已存在时允许复用而不是改名新文件
                // auto-file-renaming=false：绝不自动改名（改名=从头下载）
                // file-allocation=none：不预分配（否则重复续传时清空内容）
                put("allow-overwrite", "true")
                put("auto-file-renaming", "false")
                put("file-allocation", "none")
                put("retry-wait", "2")
                put("timeout", "30")
                val hdr = JSONObject()
                headers.forEach { (k, v) -> hdr.put(k, v) }
                if (hdr.length() > 0) put("header", hdr.toString())
            })
        }
        return call("aria2.addUri", params)?.optString("result")
    }

    /** 查询任务状态。 */
    fun tellStatus(gid: String): JSONObject? {
        val params = JSONArray().apply {
            put("taobox")
            put(gid)
        }
        return call("aria2.tellStatus", params)?.optJSONObject("result")
    }

    /** 暂停任务。 */
    fun pause(gid: String): Boolean {
        return call("aria2.pause", JSONArray().apply {
            put("taobox")
            put(gid)
        }) != null
    }

    /** 恢复任务。 */
    fun unpause(gid: String): Boolean {
        return call("aria2.unpause", JSONArray().apply {
            put("taobox")
            put(gid)
        }) != null
    }

    /** 删除任务。 */
    fun remove(gid: String): Boolean {
        return call("aria2.remove", JSONArray().apply {
            put("taobox")
            put(gid)
        }) != null
    }

    /** 强制关闭。 */
    fun shutdown() {
        call("aria2.shutdown", JSONArray().apply { put("taobox") })
        stop()
    }

    private fun call(method: String, params: JSONArray): JSONObject? {
        val body = JSONObject().apply {
            put("jsonrpc", "2.0")
            put("id", "taobox")
            put("method", method)
            put("params", params)
        }
        val req = Request.Builder()
            .url(RPC_URL)
            .post(body.toString().toRequestBody("application/json".toMediaType()))
            .build()
        return try {
            OkHttp.client(10).newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                JSONObject(resp.body?.string().orEmpty())
            }
        } catch (e: Exception) {
            AppLog.e("Aria2Rpc", e)
            null
        }
    }
}
