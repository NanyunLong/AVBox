package com.github.avbox.osc.ui

import android.net.Uri
import android.media.MediaPlayer
import android.widget.VideoView
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.viewinterop.AndroidView
import com.github.avbox.osc.util.KV
import com.github.avbox.osc.util.KVKeys
import kotlinx.coroutines.delay

/**
 * 自定义启动画面：支持图片与视频，等比缩放铺满全屏。
 * 期间任意点击可跳过；视频播完自动结束；图片按配置时长展示。
 */
@Composable
fun SplashOverlay(onFinished: () -> Unit) {
    val context = LocalContext.current
    val enabled = remember { mutableStateOf(KV.get(KVKeys.SPLASH_CUSTOM_ENABLED, false)) }
    // 配置变更（如设置里改了启动图）要能重新读取
    androidx.compose.runtime.LaunchedEffect(Unit) {
        enabled.value = KV.get(KVKeys.SPLASH_CUSTOM_ENABLED, false)
    }
    if (!enabled.value) {
        androidx.compose.runtime.LaunchedEffect(Unit) { onFinished() }
        return
    }

    val uriStr = remember { mutableStateOf(KV.get(KVKeys.SPLASH_CUSTOM_URI, "")) }
    val isVideo = remember { mutableStateOf(KV.get(KVKeys.SPLASH_CUSTOM_IS_VIDEO, false)) }
    val durationMs = remember { mutableStateOf(KV.get(KVKeys.SPLASH_CUSTOM_DURATION_MS, 2500)) }
    androidx.compose.runtime.LaunchedEffect(Unit) {
        uriStr.value = KV.get(KVKeys.SPLASH_CUSTOM_URI, "")
        isVideo.value = KV.get(KVKeys.SPLASH_CUSTOM_IS_VIDEO, false)
        durationMs.value = KV.get(KVKeys.SPLASH_CUSTOM_DURATION_MS, 2500)
    }
    if (uriStr.value.isBlank()) {
        androidx.compose.runtime.LaunchedEffect(Unit) { onFinished() }
        return
    }

    val uri = remember { Uri.parse(uriStr.value) }
    val visible = remember { mutableStateOf(true) }
    val finish = { visible.value = false; onFinished() }

    if (!visible.value) return

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
            .clickableNoRipple { finish() },
        contentAlignment = Alignment.Center,
    ) {
        if (isVideo.value) {
            AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { ctx ->
                    VideoView(ctx).apply {
                        setVideoURI(uri)
                        setOnCompletionListener { finish() }
                        // 等比放大铺满：按视频宽高比缩放 view
                        setOnPreparedListener { mp ->
                            val vw = mp.videoWidth.toFloat()
                            val vh = mp.videoHeight.toFloat()
                            if (vw > 0 && vh > 0) {
                                post {
                                    val parent = parent as? android.view.ViewGroup ?: return@post
                                    val screenW = parent.width.toFloat()
                                    val screenH = parent.height.toFloat()
                                    if (screenW <= 0 || screenH <= 0) return@post
                                    // cover 铺满：取较大缩放比（视频铺满，多余部分裁掉）
                                    val scale = maxOf(screenW / vw, screenH / vh)
                                    layoutParams = layoutParams.apply {
                                        width = (vw * scale).toInt()
                                        height = (vh * scale).toInt()
                                    }
                                    // FrameLayout 中居中显示（默认 gravity top-left，会偏）
                                    (layoutParams as? android.widget.FrameLayout.LayoutParams)?.gravity =
                                        android.view.Gravity.CENTER
                                    requestLayout()
                                }
                            }
                            start()
                        }
                    }
                },
            )
        } else {
            val painter = remember(uri) {
                val src = android.graphics.BitmapFactory.decodeStream(
                    context.contentResolver.openInputStream(uri),
                )
                src.asImageBitmap()
            }
            Image(
                painter = androidx.compose.ui.graphics.painter.BitmapPainter(painter),
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        }

        var remain by remember { mutableStateOf(if (isVideo.value) -1 else durationMs.value / 1000) }
        if (!isVideo.value) {
            LaunchedEffect(Unit) {
                while (remain > 0) {
                    delay(1000)
                    remain--
                }
                finish()
            }
        }
        Text(
            text = if (remain > 0) "${remain}s · 点击跳过" else "点击跳过",
            color = Color.White.copy(alpha = 0.75f),
            style = androidx.compose.material3.MaterialTheme.typography.labelSmall,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(bottom = 28.dp),
        )
    }
}

private fun Modifier.clickableNoRipple(onClick: () -> Unit): Modifier =
    this.then(
        pointerInput(Unit) {
            detectTapGestures { onClick() }
        },
    )
