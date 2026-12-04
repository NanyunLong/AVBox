package com.github.avbox.osc.ui.player

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.IntSize
import com.github.avbox.osc.player.gesture.GestureVerdict
import com.github.avbox.osc.player.gesture.VERBOSE_GESTURE_LOG
import com.github.avbox.osc.player.gesture.VideoGestureHandler
import com.github.avbox.osc.player.gesture.VideoGestureSession
import com.github.avbox.osc.util.AppLog
import kotlinx.coroutines.withTimeoutOrNull

fun Modifier.videoGestureLayer(
    handler: VideoGestureHandler,
    sessionProvider: (IntSize, downY: Float) -> VideoGestureSession?,
    onTapPending: () -> Unit = {},
): Modifier = composed {
    this
        .pointerInput(handler) {
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = true)
                // 直接用 PointerInputScope.size（实时布局尺寸）。此前用 composed 局部
                // var + onSizeChanged 缓存：重组后 onSizeChanged 更新的是新变量，而
                // pointerInput（key=handler 未变不重启）闭包仍捕获旧变量——PiP 扩大
                // 回全屏后尺寸停留在小窗值（598x336），edge 判定 downY>=h-band 恒真，
                // 手势全被静默 IGNORE。实时 size 根治。
                val snapshot = sessionProvider(size, down.position.y) ?: return@awaitEachGesture
                if (handler.beginSession(snapshot, down.position.x, down.position.y) ==
                    GestureVerdict.IGNORE
                ) {
                    return@awaitEachGesture
                }

                var firstUp = false
                var sawMove = false
                var lastMoveAt = 0L
                val longPressWon = withTimeoutOrNull(handler.longPressTimeoutMs) {
                    while (true) {
                        val e = awaitPointerEvent(PointerEventPass.Final)
                        val c = e.changes.firstOrNull { it.id == down.id } ?: continue
                        if (!c.pressed) {
                            firstUp = true
                            return@withTimeoutOrNull false
                        }
                        sawMove = true
                        lastMoveAt = System.currentTimeMillis()
                        if (!c.isConsumed) handler.onMove(c.position.x, c.position.y, 8f)
                        if (handler.hasMoved) return@withTimeoutOrNull false
                    }
                    @Suppress("UNREACHABLE_CODE") true
                }

                if (longPressWon == null && !firstUp) {
                    handler.maybeLongPress()
                }

                if (!firstUp) {
                    while (true) {
                        val e = awaitPointerEvent(PointerEventPass.Final)
                        val c = e.changes.firstOrNull { it.id == down.id } ?: continue
                        if (!c.pressed) break
                        sawMove = true
                        lastMoveAt = System.currentTimeMillis()
                        if (!c.isConsumed) {
                            if (handler.onMove(c.position.x, c.position.y, 8f)) c.consume()
                        }
                    }
                }

                val quietMs = System.currentTimeMillis() - lastMoveAt
                val cancelled = !handler.isLongPressing && (!sawMove || quietMs > CANCEL_QUIET_MS)
                if (VERBOSE_GESTURE_LOG) {
                    AppLog.i(
                        "echo-gesture: sawMove=" + sawMove + " quietMs=" + quietMs +
                            " mode=" + handler.currentMode + " cancelled=" + cancelled +
                            " fromTopBand=" + snapshot.fromTopBand,
                    )
                }

                val result = handler.endSession(cancelled, System.currentTimeMillis())

                if (result == VideoGestureHandler.EndResult.TAP_PENDING) {
                    onTapPending()
                }
            }
        }
}

private const val CANCEL_QUIET_MS = 50L
