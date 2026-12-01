package com.github.avbox.osc.ui

import android.app.PictureInPictureParams
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.os.Build
import android.os.Bundle
import android.util.Rational
import android.view.WindowManager
import androidx.activity.compose.setContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material.icons.filled.Subtitles
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.ui.PlayerView
import com.github.avbox.osc.util.KV
import com.github.avbox.osc.download.OfflineStore
import com.github.avbox.osc.ui.base.BaseActivity
import com.github.avbox.osc.ui.theme.AVBoxTheme
import com.github.avbox.osc.util.AppLog
import java.io.File
import kotlinx.coroutines.delay

/**
 * 离线播放页：直接读本地文件，支持进度记忆、倍速、外挂字幕与画中画。
 */
@androidx.annotation.OptIn(UnstableApi::class)
class OfflinePlayActivity : BaseActivity() {

    private var exo: ExoPlayer? = null

    override fun init() {
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val path = intent.getStringExtra(EXTRA_PATH)
        val title = intent.getStringExtra(EXTRA_TITLE) ?: "离线播放"
        val subtitlePath = intent.getStringExtra(EXTRA_SUBTITLE)
        setContent {
            AVBoxTheme {
                OfflinePlayScreen(
                    path = path,
                    title = title,
                    subtitlePath = subtitlePath,
                    progressKey = progressKeyOf(path),
                    onPlayerReady = { exo = it },
                    onBack = { finish() },
                    onTogglePip = { enterPip() },
                )
            }
        }
    }

    private fun progressKeyOf(path: String?): String? =
        path?.let { "offline.progress." + File(it).name }

    private fun saveProgress(position: Long) {
        val key = progressKeyOf(intent.getStringExtra(EXTRA_PATH)) ?: return
        if (position > 3_000L) KV.put(key, position) else KV.put(key, 0L)
    }

    private fun enterPip() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        runCatching {
            setPictureInPictureParams(
                PictureInPictureParams.Builder()
                    .setAspectRatio(Rational(16, 9))
                    .build(),
            )
            enterPictureInPictureMode()
        }.onFailure { AppLog.e("OfflinePlay", it) }
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !isInPictureInPictureMode) {
            enterPip()
        }
    }

    override fun onStop() {
        super.onStop()
        exo?.let { saveProgress(it.currentPosition) }
    }

    override fun onPause() {
        super.onPause()
        exo?.let { saveProgress(it.currentPosition) }
    }

    override fun onDestroy() {
        exo?.release()
        exo = null
        super.onDestroy()
    }

    companion object {
        const val EXTRA_PATH = "taobox.offline.path"
        const val EXTRA_TITLE = "taobox.offline.title"
        const val EXTRA_SUBTITLE = "taobox.offline.subtitle"

        fun start(context: Context, path: String, title: String, subtitlePath: String? = null) {
            context.startActivity(
                Intent(context, OfflinePlayActivity::class.java)
                    .putExtra(EXTRA_PATH, path)
                    .putExtra(EXTRA_TITLE, title)
                    .putExtra(EXTRA_SUBTITLE, subtitlePath)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }
    }
}

@androidx.annotation.OptIn(UnstableApi::class)
@Composable
private fun OfflinePlayScreen(
    path: String?,
    title: String,
    subtitlePath: String?,
    progressKey: String?,
    onPlayerReady: (ExoPlayer) -> Unit,
    onBack: () -> Unit,
    onTogglePip: () -> Unit,
) {
    val context = LocalContext.current
    var error by remember { mutableStateOf<String?>(null) }
    var speed by remember { mutableStateOf(1.0f) }
    var speedMenu by remember { mutableStateOf(false) }
    var positionMs by remember { mutableLongStateOf(0L) }
    var durationMs by remember { mutableLongStateOf(0L) }

    val player = remember(path) {
        if (path == null) {
            error = "文件不存在"
            null
        } else {
            runCatching {
                val file = File(path)
                if (!file.exists()) error("文件不存在：$path")
                ExoPlayer.Builder(context).build().apply {
                    val factory = DefaultDataSource.Factory(context)
                    val source = ProgressiveMediaSource.Factory(factory)
                        .createMediaSource(MediaItem.fromUri(file.toURI().toString()))
                    setMediaSource(source)
                    prepare()
                    playWhenReady = true
                    repeatMode = Player.REPEAT_MODE_OFF
                }
            }.onFailure {
                AppLog.e("OfflinePlay", it)
                error = it.message
            }.getOrNull()
        }
    }

    LaunchedEffect(player) {
        if (player == null) return@LaunchedEffect
        onPlayerReady(player)
        // 续播：本地文件按文件名做进度键
        val saved = progressKey?.let { KV.get(it, 0L) } ?: 0L
        if (saved > 5_000L) player.seekTo(saved)
        var lastSave = 0L
        while (true) {
            positionMs = player.currentPosition
            durationMs = player.duration.coerceAtLeast(0L)
            val now = System.currentTimeMillis()
            if (now - lastSave > 10_000L) {
                lastSave = now
                progressKey?.let { k ->
                    if (positionMs > 3_000L) KV.put(k, positionMs)
                }
            }
            delay(500)
        }
    }

    DisposableEffect(player) {
        onDispose { runCatching { player?.release() } }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black),
    ) {
        if (player != null) {
            AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { ctx ->
                    PlayerView(ctx).apply {
                        this.player = player
                        useController = true
                        setShowBuffering(PlayerView.SHOW_BUFFERING_ALWAYS)
                    }
                },
            )
        } else {
            Text(
                text = error ?: "无法播放",
                color = Color.White,
                modifier = Modifier
                    .align(Alignment.Center)
                    .padding(24.dp),
            )
        }

        AnimatedVisibility(
            visible = true,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier.align(Alignment.TopStart),
        ) {
            Row(
                modifier = Modifier
                    .padding(12.dp)
                    .clip(RoundedCornerShape(50))
                    .background(Color.Black.copy(alpha = 0.45f))
                    .padding(horizontal = 6.dp, vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(onClick = onBack) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回", tint = Color.White)
                }
                Column {
                    Text(text = title, color = Color.White, style = MaterialTheme.typography.titleSmall)
                    Text(
                        text = "本地 · " + formatClock(positionMs) + " / " + formatClock(durationMs),
                        color = Color.White.copy(alpha = 0.7f),
                        style = MaterialTheme.typography.labelSmall,
                    )
                }
                Spacer(Modifier.width(8.dp))
                Box {
                    IconButton(onClick = { speedMenu = true }) {
                        Icon(Icons.Filled.Speed, contentDescription = "倍速", tint = Color.White)
                    }
                    DropdownMenu(expanded = speedMenu, onDismissRequest = { speedMenu = false }) {
                        listOf(0.75f, 1.0f, 1.25f, 1.5f, 2.0f, 3.0f).forEach { s ->
                            DropdownMenuItem(
                                text = { Text(if (s == 1.0f) "正常" else "${s}X") },
                                onClick = {
                                    speed = s
                                    player?.setPlaybackSpeed(s)
                                    speedMenu = false
                                },
                            )
                        }
                    }
                }
            }
        }
    }
}

private fun formatClock(ms: Long): String {
    if (ms <= 0) return "00:00"
    val total = ms / 1000
    val h = total / 3600
    val m = (total % 3600) / 60
    val s = total % 60
    return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%02d:%02d".format(m, s)
}
