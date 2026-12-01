package com.github.avbox.osc.ui.player

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.github.avbox.osc.data.SkipMemory

/**
 * 片头跳过按钮：仅在开播前 [introMs] 内出现，点一次记住并跳到片头结束。
 */
@Composable
fun IntroSkipOverlay(
    positionMs: Long,
    durationMs: Long,
    title: String?,
    onSeekRelative: (Long) -> Unit,
) {
    val vodName = title?.trim()?.takeIf { it.isNotEmpty() } ?: return
    val remembered = remember(vodName) { SkipMemory.introMs(null, vodName) }
    var visible by remember(vodName) { mutableStateOf(false) }
    var dismissed by remember(vodName) { mutableStateOf(false) }
    val threshold = if (remembered > 0) remembered else DEFAULT_INTRO_MS
    LaunchedEffect(positionMs, durationMs) {
        if (dismissed) return@LaunchedEffect
        visible = durationMs > 0 &&
            positionMs in 1_000L until threshold &&
            durationMs > threshold + 30_000L
    }
    Box(
        modifier = Modifier
            .fillMaxSize()
            .padding(end = 16.dp, bottom = 96.dp),
        contentAlignment = Alignment.BottomEnd,
    ) {
    AnimatedVisibility(
        visible = visible,
        enter = fadeIn(tween(180)) + slideInHorizontally(tween(220)) { it / 2 },
        exit = fadeOut(tween(150)) + slideOutHorizontally(tween(180)) { it / 2 },
    ) {
        Row(
            modifier = Modifier
                .clip(RoundedCornerShape(50))
                .background(Color.Black.copy(alpha = 0.62f))
                .clickable {
                    dismissed = true
                    visible = false
                    if (remembered <= 0) SkipMemory.saveIntro(null, vodName, threshold)
                    onSeekRelative((threshold - positionMs).coerceAtLeast(1_000L))
                }
                .padding(horizontal = 14.dp, vertical = 9.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = Icons.Filled.SkipNext,
                contentDescription = null,
                tint = Color.White,
                modifier = Modifier.size(18.dp),
            )
            Box(Modifier.width(6.dp))
            Text(
                text = "跳过片头",
                color = Color.White,
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium,
            )
        }
    }
    }
}

private const val DEFAULT_INTRO_MS = 90_000L
