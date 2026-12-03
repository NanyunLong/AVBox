@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.github.avbox.osc.ui.page

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.provider.MediaStore
import android.util.Base64
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Send
import androidx.compose.material.icons.filled.PhotoCamera
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import com.github.avbox.osc.R
import com.github.avbox.osc.ai.AiAssistant
import com.github.avbox.osc.ai.AiClient
import com.github.avbox.osc.util.KV
import com.github.avbox.osc.util.KVKeys
import com.github.avbox.osc.util.DiagLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream

private data class ChatItem(val fromUser: Boolean, val text: String)

/**
 * AI 使用助手：回答软件用法问题，支持截图识别、思考等级。
 */
@Composable
fun AiAssistantPage(contentPadding: androidx.compose.foundation.layout.PaddingValues) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val listState = rememberLazyListState()
    val items = remember { mutableStateListOf<ChatItem>() }
    var input by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var pendingImage by remember { mutableStateOf<Uri?>(null) }
    var attachOpen by remember { mutableStateOf(false) }
    var thinking by remember { mutableIntStateOf(KV.get(KVKeys.AI_THINKING_LEVEL, 1).coerceIn(0, 2)) }
    val ready = remember { AiClient.isReady() }

    val pickFile = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri -> if (uri != null) pendingImage = uri }

    val pickImage = rememberLauncherForActivityResult(
        ActivityResultContracts.GetContent(),
    ) { uri -> if (uri != null) pendingImage = uri }

    val takePhoto = rememberLauncherForActivityResult(
        ActivityResultContracts.TakePicturePreview(),
    ) { bmp ->
        if (bmp != null) {
            val bytes = ByteArrayOutputStream().use { out ->
                bmp.compress(Bitmap.CompressFormat.JPEG, 85, out)
                out.toByteArray()
            }
            pendingImage = runCatching {
                val file = java.io.File(context.cacheDir, "ai_photo_${System.currentTimeMillis()}.jpg")
                file.writeBytes(bytes)
                Uri.fromFile(file)
            }.getOrNull()
        }
    }

    LaunchedEffect(Unit) {
        if (items.isEmpty()) {
            items.add(
                ChatItem(
                    false,
                    if (ready) {
                        "我是 TaoBox 使用助手，可以问我软件怎么用。也可以发一张截图，我帮你看看该怎么操作。"
                    } else {
                        "还没有配置 AI。请先到「设置 → AI 辅助」填写接口地址、API Key 和模型名。"
                    },
                ),
            )
        }
    }

    LaunchedEffect(items.size) {
        if (items.isNotEmpty()) listState.animateScrollToItem(items.size - 1)
    }

    fun sendQuestion() {
        val q = input.trim()
        if ((q.isEmpty() && pendingImage == null) || busy) return
        input = ""
        val imageUri = pendingImage
        pendingImage = null
        items.add(ChatItem(true, q.ifEmpty { "[图片]" } + if (imageUri != null) " 📷" else ""))
        busy = true
        scope.launch {
            val answer = try {
                if (imageUri != null) {
                    val base64 = withContext(Dispatchers.IO) {
                        runCatching {
                            context.contentResolver.openInputStream(imageUri)?.use { input ->
                                val bytes = input.readBytes()
                                android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP)
                            }
                        }.getOrNull()
                    }
                    if (base64 != null) {
                        runCatching { AiAssistant.askWithImage(context, q.ifEmpty { "这张截图里是什么界面？怎么操作？" }, base64) }.getOrNull()
                    } else null
                } else {
                    runCatching { AiAssistant.ask(context, q) }.getOrNull()
                }
            } finally {
                busy = false
            }
            val text = answer?.takeIf { it.isNotBlank() }
                ?: "AI 暂时不可用，请检查「设置 → AI 辅助」里的接口地址、Key 和模型是否支持。"
            items.add(ChatItem(false, text))
            // 注意：回复历史已在 AiAssistant.ask 内部 addAssistant，这里不再重复添加
        }
    }
    val send: () -> Unit = { sendQuestion() }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(
                androidx.compose.ui.graphics.Brush.verticalGradient(
                    listOf(
                        MaterialTheme.colorScheme.surface,
                        MaterialTheme.colorScheme.surfaceContainerLow,
                    ),
                ),
            )
            .padding(contentPadding)
            .imePadding(),
    ) {
        LazyColumn(
            state = listState,
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .pointerInput(Unit) {
                    detectTapGestures { if (attachOpen) attachOpen = false }
                },
            contentPadding = androidx.compose.foundation.layout.PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            items(items) { item ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = if (item.fromUser) Arrangement.End else Arrangement.Start,
                ) {
                    Box(
                        modifier = Modifier
                            .widthIn(max = 300.dp)
                            .background(
                                if (item.fromUser) MaterialTheme.colorScheme.primaryContainer
                                else MaterialTheme.colorScheme.surfaceContainerHigh,
                                RoundedCornerShape(
                                    topStart = 18.dp, topEnd = 18.dp,
                                    bottomStart = if (item.fromUser) 18.dp else 6.dp,
                                    bottomEnd = if (item.fromUser) 6.dp else 18.dp,
                                ),
                            )
                            .padding(horizontal = 14.dp, vertical = 10.dp),
                    ) {
                        Text(
                            text = item.text,
                            style = MaterialTheme.typography.bodyMedium,
                            color = if (item.fromUser) MaterialTheme.colorScheme.onPrimaryContainer
                            else MaterialTheme.colorScheme.onSurface,
                        )
                    }
                }
            }
            if (busy) {
                item {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.size(8.dp))
                        Text("思考中…", style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }

        if (pendingImage != null) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("已选择图片", style = MaterialTheme.typography.bodySmall)
                Spacer(Modifier.weight(1f))
                TextButton(onClick = { pendingImage = null }) { Text("移除") }
            }
        }

        // 附件抽屉：点击列表或页面其它区域自动收起
        if (attachOpen) {
            var diagEnabled by androidx.compose.runtime.remember {
                androidx.compose.runtime.mutableStateOf(DiagLog.isEnabled())
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 6.dp),
                horizontalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(8.dp),
            ) {
                listOf(
                        "思考：${when (thinking) { 0 -> "关"; 1 -> "低"; 2 -> "中"; else -> "高" }}" to {
                            thinking = (thinking + 1) % 4
                            KV.put(KVKeys.AI_THINKING_LEVEL, thinking)
                            Unit
                        },
                        "相册" to { attachOpen = false; pickImage.launch("image/*") },
                        "拍照" to { attachOpen = false; takePhoto.launch(null) },
                        "文件" to { attachOpen = false; pickFile.launch(arrayOf("*/*")) },
                        "日志：${if (diagEnabled) "开" else "关"}" to {
                            val next = !diagEnabled
                            DiagLog.setEnabled(next)
                            diagEnabled = next
                        },
                    ).forEachIndexed { i, (label, act) ->
                    androidx.compose.material3.FilledTonalButton(
                        onClick = act,
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(16.dp),
                        contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 8.dp, vertical = 6.dp),
                    ) { Text(label, style = MaterialTheme.typography.labelSmall, maxLines = 1) }
                }
            }
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // 加号抽屉
            IconButton(onClick = { attachOpen = !attachOpen }) {
                Icon(
                    if (attachOpen) Icons.Filled.Close else Icons.Filled.Add,
                    contentDescription = "添加附件",
                    tint = if (pendingImage != null) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            OutlinedTextField(
                value = input,
                onValueChange = { input = it },
                modifier = Modifier.weight(1f),
                placeholder = { Text("问点什么…") },
                shape = RoundedCornerShape(24.dp),
                maxLines = 4,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                keyboardActions = KeyboardActions(onSend = { send() }),
            )
            Spacer(Modifier.size(4.dp))
            Button(
                onClick = send,
                enabled = !busy && (input.isNotBlank() || pendingImage != null),
                shape = androidx.compose.foundation.shape.CircleShape,
                contentPadding = androidx.compose.foundation.layout.PaddingValues(12.dp),
            ) {
                Icon(Icons.Filled.Send, contentDescription = "发送", modifier = Modifier.size(18.dp))
            }
        }
    }
}
