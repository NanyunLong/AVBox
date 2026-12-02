@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.github.avbox.osc.ui.page

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.github.avbox.osc.download.DownloadTask
import com.github.avbox.osc.download.OfflineEpisode
import com.github.avbox.osc.download.OfflineStore
import com.github.avbox.osc.download.TaskState
import com.github.avbox.osc.util.KV
import java.io.File

@Composable
fun OfflinePage(contentPadding: PaddingValues, onPlay: (OfflineEpisode) -> Unit) {
    val episodes by OfflineStore.episodes.collectAsStateWithLifecycle()
    val tasks by OfflineStore.tasks.collectAsStateWithLifecycle()
    val active = tasks.filter {
        it.state == TaskState.RUNNING || it.state == TaskState.QUEUED ||
            it.state == TaskState.PAUSED || it.state == TaskState.FAILED
    }
    val grouped = episodes.groupBy { it.vodName }

    if (episodes.isEmpty() && active.isEmpty()) {
        EmptyOffline()
        return
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(
            start = 16.dp,
            end = 16.dp,
            top = contentPadding.calculateTopPadding() + 8.dp,
            bottom = contentPadding.calculateBottomPadding() + 24.dp,
        ),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        if (active.isNotEmpty()) {
            item { SectionTitle("正在下载 ${active.size}") }
            items(active, key = { it.key }) { task -> ActiveTaskRow(task) }
        }
        grouped.entries.sortedByDescending { it.value.size }.forEach { (vodName, list) ->
            item(key = "hdr-$vodName") {
                VodGroupHeader(
                    vodName = vodName,
                    count = list.size,
                    totalBytes = list.sumOf { it.totalBytes },
                    onPlayAll = { list.firstOrNull()?.let(onPlay) },
                )
            }
            items(list.sortedBy { it.episodeName }, key = { it.key }) { ep ->
                OfflineRow(ep, onPlay)
            }
        }
    }
}

@Composable
private fun EmptyOffline() {
    Box(
        modifier = Modifier.fillMaxSize(),
        contentAlignment = Alignment.Center,
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Icon(
                imageVector = Icons.Filled.Download,
                contentDescription = null,
                modifier = Modifier.size(56.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(12.dp))
            Text(
                text = "暂无离线缓存",
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(6.dp))
            Text(
                text = "在详情页点「缓存」或长按选集即可下载到本地",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun SectionTitle(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.titleSmall,
        fontWeight = FontWeight.SemiBold,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(top = 8.dp, bottom = 2.dp),
    )
}

@Composable
private fun VodGroupHeader(
    vodName: String,
    count: Int,
    totalBytes: Long,
    onPlayAll: () -> Unit,
) {
    var expanded by remember(vodName) { mutableStateOf(true) }
    val rotation by animateFloatAsState(if (expanded) 0f else -90f, label = "chev")
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = Icons.Filled.ExpandMore,
            contentDescription = null,
            modifier = Modifier
                .size(20.dp)
                .rotate(rotation)
                .clickable { expanded = !expanded },
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.size(6.dp))
        Column(Modifier.weight(1f)) {
            Text(
                text = vodName,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = "$count 集 · ${formatBytes(totalBytes)}",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        IconButton(onClick = onPlayAll) {
            Icon(Icons.Filled.PlayArrow, contentDescription = "播放", tint = MaterialTheme.colorScheme.primary)
        }
        IconButton(onClick = {
            OfflineStore.episodes.value.filter { it.vodName == vodName }.forEach {
                OfflineStore.deleteOffline(it.key)
            }
        }) {
            Icon(Icons.Filled.Delete, contentDescription = "删除该剧缓存")
        }
    }
    AnimatedVisibility(visible = expanded) { Spacer(Modifier.height(2.dp)) }
}

@Composable
private fun ActiveTaskRow(task: DownloadTask) {
    // QUEUED 也视为进行中（pump 已接管），点它就暂停
    val running = task.state == TaskState.RUNNING || task.state == TaskState.QUEUED
    val failed = task.state == TaskState.FAILED
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(MaterialTheme.colorScheme.surfaceContainerHigh)
            .padding(horizontal = 14.dp, vertical = 12.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(
                    text = task.episodeName,
                    style = MaterialTheme.typography.bodyMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = buildString {
                        append(task.vodName)
                        if (task.state == TaskState.PAUSED) append(" · 已暂停")
                        if (task.state == TaskState.QUEUED) {
                            if (task.doneBytes > 0) append(" · 下载中")
                            else append(" · 排队中")
                        }
                        if (task.state == TaskState.RUNNING && task.doneBytes > 0) {
                            append(" · ").append(formatBytes(task.doneBytes))
                            if (task.totalBytes > 0) {
                                append("/").append(formatBytes(task.totalBytes))
                                append(" (").append((task.progress * 100).toInt()).append("%)")
                            }
                        }
                        if (task.state == TaskState.FAILED) {
                            append(" · 失败")
                            task.error?.takeIf { it.isNotBlank() }?.let { append("：").append(it) }
                        }
                        if (task.speedBps > 0) append(" · ").append(formatSpeed(task.speedBps))
                        if (task.totalBytes > 0) {
                            append(" · ").append(formatBytes(task.doneBytes))
                                .append("/").append(formatBytes(task.totalBytes))
                        }
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            IconButton(onClick = {
                if (running) OfflineStore.pause(task.key) else OfflineStore.resume(task.key)
            }) {
                Icon(
                    if (running) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                    contentDescription = when {
                        running -> "暂停"
                        failed -> "重试"
                        else -> "继续"
                    },
                )
            }
            IconButton(onClick = { OfflineStore.cancel(task.key) }) {
                Icon(Icons.Filled.Delete, contentDescription = "取消")
            }
        }
        Spacer(Modifier.height(8.dp))
        if (task.totalBytes > 0) {
            LinearProgressIndicator(
                progress = { task.progress },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(4.dp)
                    .clip(RoundedCornerShape(2.dp)),
            )
        } else {
            LinearProgressIndicator(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(4.dp)
                    .clip(RoundedCornerShape(2.dp)),
            )
        }
    }
}

@Composable
private fun OfflineRow(ep: OfflineEpisode, onPlay: (OfflineEpisode) -> Unit) {
    val savedPos = remember(ep.key) { readPosition(ep) }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(MaterialTheme.colorScheme.surfaceContainer)
            .clickable { onPlay(ep) }
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = Icons.Filled.PlayArrow,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
        )
        Spacer(Modifier.size(12.dp))
        Column(Modifier.weight(1f)) {
            Text(
                text = ep.episodeName,
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = if (savedPos > 0L) {
                    "${formatBytes(ep.totalBytes)} · 已看到 ${formatClock(savedPos)}"
                } else {
                    formatBytes(ep.totalBytes)
                },
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        IconButton(onClick = { OfflineStore.deleteOffline(ep.key) }) {
            Icon(Icons.Filled.Delete, contentDescription = "删除")
        }
    }
}

private fun readPosition(ep: OfflineEpisode): Long {
    val key = "offline.progress." + File(ep.fileName).name
    return KV.get(key, 0L)
}

internal fun formatClock(ms: Long): String {
    if (ms <= 0) return "00:00"
    val total = ms / 1000
    val h = total / 3600
    val m = (total % 3600) / 60
    val sec = total % 60
    return if (h > 0) "%d:%02d:%02d".format(h, m, sec) else "%02d:%02d".format(m, sec)
}

internal fun formatBytes(bytes: Long): String {
    if (bytes <= 0) return "0 B"
    val units = arrayOf("B", "KB", "MB", "GB")
    var v = bytes.toDouble()
    var i = 0
    while (v >= 1024 && i < units.lastIndex) {
        v /= 1024
        i++
    }
    return String.format("%.1f %s", v, units[i])
}

internal fun formatSpeed(bps: Long): String = formatBytes(bps) + "/s"
