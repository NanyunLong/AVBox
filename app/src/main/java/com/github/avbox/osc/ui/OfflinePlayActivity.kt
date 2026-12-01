package com.github.avbox.osc.ui

import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import com.github.avbox.osc.ui.base.BaseActivity
import com.github.avbox.osc.ui.theme.AVBoxTheme
import com.github.avbox.osc.util.AppLog
import java.io.File

/**
 * 离线播放页：不依赖任何数据源，直接把本地文件交给 ExoPlayer。
 */
class OfflinePlayActivity : BaseActivity() {

    override fun init() {
        val path = intent.getStringExtra(EXTRA_PATH)
        val title = intent.getStringExtra(EXTRA_TITLE) ?: "离线播放"
        setContent {
            AVBoxTheme {
                OfflinePlayScreen(path, title)
            }
        }
    }

    companion object {
        const val EXTRA_PATH = "taobox.offline.path"
        const val EXTRA_TITLE = "taobox.offline.title"

        fun start(context: android.content.Context, path: String, title: String) {
            context.startActivity(
                android.content.Intent(context, OfflinePlayActivity::class.java)
                    .putExtra(EXTRA_PATH, path)
                    .putExtra(EXTRA_TITLE, title)
                    .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }
    }
}

@Composable
private fun OfflinePlayScreen(path: String?, title: String) {
    var error by remember { mutableStateOf<String?>(null) }
    val context = androidx.compose.ui.platform.LocalContext.current
    val player = remember {
        if (path == null) null
        else runCatching {
            ExoPlayer.Builder(context).build().apply {
                val f = File(path)
                if (!f.exists()) error("文件不存在：$path")
                setMediaItem(MediaItem.fromUri(f.toURI().toString()))
                prepare()
                playWhenReady = true
                repeatMode = Player.REPEAT_MODE_OFF
            }
        }.onFailure { error = it.message }.getOrNull()
    }
    DisposableEffect(Unit) {
        onDispose { runCatching { player?.release() } }
    }
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black),
        contentAlignment = Alignment.Center,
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
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.padding(24.dp),
            )
        }
        if (error != null) {
            AppLog.i("OfflinePlayActivity error=$error")
        }
    }
}
