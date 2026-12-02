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
    var thinking by remember { mutableIntStateOf(KV.get(KVKeys.AI_THINKING_LEVEL, 1).coerceIn(0, 2)) }
    val ready = remember { AiClient.isReady() }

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
            val answer = if (imageUri != null) {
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
            busy = false
            val text = answer?.takeIf { it.isNotBlank() }
                ?: "AI 暂时不可用，请检查「设置 → AI 辅助」里的接口地址、Key 和模型是否支持。"
            items.add(ChatItem(false, text))
            if (answer != null) AiAssistant.addAssistant(text)
        }
    }
    val send: () -> Unit = { sendQuestion() }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(contentPadding)
            .imePadding(),
    ) {
        // 思考等级
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("思考：", style = MaterialTheme.typography.labelMedium)
            listOf("快速" to 0, "标准" to 1, "深度" to 2).forEach { (label, level) ->
                FilterChip(
                    selected = thinking == level,
                    onClick = {
                        thinking = level
                        KV.put(KVKeys.AI_THINKING_LEVEL, level)
                    },
                    label = { Text(label) },
                    modifier = Modifier.padding(end = 6.dp),
                )
            }
        }

        LazyColumn(
            state = listState,
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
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
                                RoundedCornerShape(16.dp),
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

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = { pickImage.launch("image/*") }) {
                Icon(painterResource(R.drawable.ic_pref_ai), contentDescription = "选择图片")
            }
            IconButton(onClick = { takePhoto.launch(null) }) {
                Icon(painterResource(R.drawable.ic_battery_1), contentDescription = "拍照")
            }
            OutlinedTextField(
                value = input,
                onValueChange = { input = it },
                modifier = Modifier.weight(1f),
                placeholder = { Text("问点什么…") },
                maxLines = 4,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                keyboardActions = KeyboardActions(onSend = { send() }),
            )
            Spacer(Modifier.size(4.dp))
            Button(onClick = send, enabled = !busy && (input.isNotBlank() || pendingImage != null)) {
                Text("发送")
            }
        }
        TextButton(
            onClick = {
                items.clear()
                AiAssistant.reset()
            },
            modifier = Modifier.padding(start = 12.dp, bottom = 8.dp),
        ) {
            Text("清空对话", style = MaterialTheme.typography.labelSmall)
        }
    }
}
