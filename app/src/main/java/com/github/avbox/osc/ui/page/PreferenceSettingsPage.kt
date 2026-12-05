package com.github.avbox.osc.ui.page

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.github.avbox.osc.R
import com.github.avbox.osc.player.state.PlaybackSettingsState
import com.github.avbox.osc.ui.components.AVBoxAlertDialog
import com.github.avbox.osc.ui.components.AppTopBarScaffold
import com.github.avbox.osc.ui.components.LocalSheetDismiss
import com.github.avbox.osc.ui.components.LocalSheetDismissThen
import com.github.avbox.osc.ui.components.SettingsCard
import com.github.avbox.osc.ui.components.SettingsCardPosition
import com.github.avbox.osc.ui.components.SettingsGroup
import com.github.avbox.osc.ui.components.SettingsOptionMenuRow
import com.github.avbox.osc.ui.components.SettingsRow
import com.github.avbox.osc.ui.components.SettingsSliderRow
import com.github.avbox.osc.ui.components.SettingsSwitchRow
import com.github.avbox.osc.ui.components.TopBarActionBox
import com.github.avbox.osc.ui.settings.UiSettingsState
import com.github.avbox.osc.event.UiChange
import com.github.avbox.osc.event.UiEvents
import com.github.avbox.osc.util.AppLanguage
import com.github.avbox.osc.util.DanmuSettingsState
import com.github.avbox.osc.util.LanguageManager
import com.github.avbox.osc.util.SearchSettingsState
import com.github.avbox.osc.util.restartApp
import kotlin.math.roundToInt

/** 把存储值吸附到滑块档位（min..max 步长 step），避免出现非档位的额外位置。 */
private fun snapToStep(value: Int, min: Int, max: Int, step: Int): Int {
    val v = value.coerceIn(min, max)
    val snapped = min + ((v - min + step / 2) / step) * step
    return snapped.coerceIn(min, max)
}

@Composable
fun PreferenceSettingsScreen(onNavigateBack: () -> Unit) {
    val uiConfig = UiSettingsState.config
    val playbackConfig = PlaybackSettingsState.config
    val danmuConfig = DanmuSettingsState.config
    val searchConfig = SearchSettingsState.config
    var sliderSpeed by remember(uiConfig.longPressSpeed) { mutableStateOf(uiConfig.longPressSpeed) }
    var sliderBuffer by remember(playbackConfig.bufferTimes) { mutableStateOf(playbackConfig.bufferTimes) }
    var sliderThreads by remember(searchConfig.searchThreads) { mutableStateOf(searchConfig.searchThreads) }
    var sliderOfflineConcurrency by remember {
        mutableStateOf(
            com.github.avbox.osc.util.KV.get(
                com.github.avbox.osc.util.KVKeys.OFFLINE_CONCURRENCY,
                com.github.avbox.osc.util.KVKeys.OFFLINE_CONCURRENCY_DEFAULT,
            ),
        )
    }
    // 线程设置组：下载任务数 / 单任务线程 / 加载并发
    // 存储值必须吸附到滑块档位上：存了非档位值（如 11）会让 Compose Slider
    // 多出一个额外位置，UI 上出现"多一档"。
    var sliderDownloadThreads by remember {
        mutableStateOf(
            snapToStep(
                com.github.avbox.osc.util.KV.get(com.github.avbox.osc.util.KVKeys.DOWNLOAD_THREADS, com.github.avbox.osc.util.KVKeys.DOWNLOAD_THREADS_DEFAULT),
                4, 16, 2,
            ),
        )
    }
    var sliderPlayConnections by remember {
        mutableStateOf(
            snapToStep(
                com.github.avbox.osc.util.KV.get(com.github.avbox.osc.util.KVKeys.PLAY_CONNECTIONS, com.github.avbox.osc.util.KVKeys.PLAY_CONNECTIONS_DEFAULT),
                16, 32, 4,
            ),
        )
    }
    var danmuApiDialog by remember { mutableStateOf(false) }
    var ddpAppIdDialog by remember { mutableStateOf(false) }
    var ddpSecretDialog by remember { mutableStateOf(false) }
    var subtitleApiDialog by remember { mutableStateOf(false) }
    var aiBaseDialog by remember { mutableStateOf(false) }
    var aiKeyDialog by remember { mutableStateOf(false) }
    var aiModelDialog by remember { mutableStateOf(false) }
    var aiEnabled by remember { mutableStateOf(com.github.avbox.osc.util.KV.get(com.github.avbox.osc.util.KVKeys.AI_ENABLED, false)) }
    var aiJudge by remember { mutableStateOf(com.github.avbox.osc.util.KV.get(com.github.avbox.osc.util.KVKeys.AI_JUDGE_SOURCE, true)) }
    var aiBase by remember { mutableStateOf(com.github.avbox.osc.util.KV.get(com.github.avbox.osc.util.KVKeys.AI_BASE_URL, "https://api.deepseek.com")) }
    var aiModel by remember { mutableStateOf(com.github.avbox.osc.util.KV.get(com.github.avbox.osc.util.KVKeys.AI_MODEL, "deepseek-chat")) }
    var aiHasKey by remember { mutableStateOf(com.github.avbox.osc.util.KV.get(com.github.avbox.osc.util.KVKeys.AI_API_KEY, "").isNotEmpty()) }
    // 必须用 Compose 状态，否则 KV 改了界面不刷新，开关看起来「点不动」
    var splashEnabled by remember {
        mutableStateOf(com.github.avbox.osc.util.KV.get(com.github.avbox.osc.util.KVKeys.SPLASH_CUSTOM_ENABLED, false))
    }
    var splashDialog by remember { mutableStateOf(false) }
    var pipOnLeave by remember {
        mutableStateOf(com.github.avbox.osc.util.KV.get(com.github.avbox.osc.util.KVKeys.PIP_ON_LEAVE, false))
    }
    // 悬浮窗权限实时状态（回到页面/授权返回后刷新）
    val pipContext = LocalContext.current
    var overlayGranted by remember {
        mutableStateOf(android.provider.Settings.canDrawOverlays(pipContext))
    }
    val lifecycleOwner = androidx.compose.ui.platform.LocalLifecycleOwner.current
    androidx.compose.runtime.DisposableEffect(lifecycleOwner) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) {
                overlayGranted = android.provider.Settings.canDrawOverlays(pipContext)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val listState = rememberScrollState()
    AppTopBarScaffold(
        titleContent = {
            Text(
                text = stringResource(R.string.settings_preference_title),
                style = MaterialTheme.typography.headlineSmall,
                color = MaterialTheme.colorScheme.onSurface,
            )
        },
        navigationIcon = {
            TopBarActionBox(R.drawable.ic_arrow_left, stringResource(R.string.common_back), onClick = onNavigateBack)
        },
    ) { topPad, _ ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(listState)
                .padding(horizontal = 16.dp)
                .padding(bottom = 8.dp),
        ) {
            Spacer(Modifier.height(topPad + 8.dp))

            SettingsGroup(title = stringResource(R.string.settings_group_language_layout)) {
                SettingsCard(SettingsCardPosition.FIRST) {
                    LanguageRow()
                }
                SettingsCard(SettingsCardPosition.LAST) {
                    CollectColumnsRow(
                        columns = uiConfig.collectColumns,
                        onSelect = { columns -> UiSettingsState.collectColumns = columns },
                    )
                }
            }

            Spacer(Modifier.height(28.dp))

            SettingsGroup(title = stringResource(R.string.settings_group_privacy)) {
                SettingsCard(SettingsCardPosition.FIRST) {
                    SettingsSwitchRow(
                        title = stringResource(R.string.settings_history_merge),
                        leadingIconRes = R.drawable.ic_pref_history_merge,
                        checked = searchConfig.historyMerge,
                        onCheckedChange = {
                            SearchSettingsState.historyMerge = it
                            UiEvents.post(UiChange.HistoryChanged)
                        },
                    )
                }
                SettingsCard(SettingsCardPosition.MIDDLE) {
                    SettingsSwitchRow(
                        title = stringResource(R.string.settings_incognito),
                        leadingIconRes = R.drawable.ic_pref_incognito,
                        checked = uiConfig.incognito,
                        onCheckedChange = {
                            UiSettingsState.incognito = it
                            UiEvents.post(UiChange.HistoryChanged)
                        },
                    )
                }
                SettingsCard(SettingsCardPosition.MIDDLE) {
                    SettingsSwitchRow(
                        title = stringResource(R.string.settings_hide_status_bar),
                        leadingIconRes = R.drawable.ic_pref_hide_status_bar,
                        subtitle = stringResource(R.string.settings_hide_status_bar_subtitle),
                        checked = uiConfig.hideStatusBar,
                        onCheckedChange = { UiSettingsState.hideStatusBar = it },
                    )
                }
                SettingsCard(SettingsCardPosition.MIDDLE) {
                    SettingsSwitchRow(
                        title = stringResource(R.string.settings_gesture_disable),
                        leadingIconRes = R.drawable.ic_pref_gesture,
                        subtitle = stringResource(R.string.settings_gesture_disable_subtitle),
                        checked = uiConfig.gestureControlDisabled,
                        onCheckedChange = { UiSettingsState.gestureControlDisabled = it },
                    )
                }
                SettingsCard(SettingsCardPosition.MIDDLE) {
                    SettingsSwitchRow(
                        title = stringResource(R.string.settings_nav_animation_disable),
                        leadingIconRes = R.drawable.ic_pref_nav_animation,
                        checked = uiConfig.navAnimationDisabled,
                        onCheckedChange = { UiSettingsState.navAnimationDisabled = it },
                    )
                }
                SettingsCard(SettingsCardPosition.LAST) {
                    SettingsSwitchRow(
                        title = stringResource(R.string.settings_nav_live_hidden),
                        leadingIconRes = R.drawable.ic_pref_nav_live_hidden,
                        checked = uiConfig.navLiveHidden,
                        onCheckedChange = { UiSettingsState.navLiveHidden = it },
                    )
                }
            }

            Spacer(Modifier.height(28.dp))

            SettingsGroup(title = "AI 辅助") {
                SettingsCard(SettingsCardPosition.FIRST) {
                    SettingsSwitchRow(
                        title = "启用 AI 辅助",
                        leadingIconRes = R.drawable.ic_ai_robot,
                        subtitle = "OpenAI 兼容接口，如 DeepSeek / 硅基流动 / Ollama",
                        checked = aiEnabled,
                        onCheckedChange = { v ->
                            aiEnabled = v
                            com.github.avbox.osc.util.KV.put(com.github.avbox.osc.util.KVKeys.AI_ENABLED, v)
                        },
                    )
                }
                SettingsCard(SettingsCardPosition.MIDDLE) {
                    SettingsRow(
                        title = "接口地址",
                        leadingIconRes = R.drawable.ic_pref_ai_url,
                        valueText = aiBase.ifEmpty { "未设置" },
                        onClick = { aiBaseDialog = true },
                    )
                }
                SettingsCard(SettingsCardPosition.MIDDLE) {
                    SettingsRow(
                        title = "API Key",
                        leadingIconRes = R.drawable.ic_pref_ai_key,
                        valueText = if (aiHasKey) "已设置" else "未设置",
                        onClick = { aiKeyDialog = true },
                    )
                }
                SettingsCard(SettingsCardPosition.MIDDLE) {
                    SettingsRow(
                        title = "模型",
                        leadingIconRes = R.drawable.ic_pref_ai_model,
                        valueText = aiModel.ifEmpty { "未设置" },
                        onClick = { aiModelDialog = true },
                    )
                }
                SettingsCard(SettingsCardPosition.LAST) {
                    SettingsSwitchRow(
                        title = "AI 辅助换源",
                        leadingIconRes = R.drawable.ic_pref_ai_source,
                        subtitle = "规则匹配不到时，让 AI 判断哪些源是同一部剧",
                        checked = aiJudge,
                        onCheckedChange = { v ->
                            aiJudge = v
                            com.github.avbox.osc.util.KV.put(com.github.avbox.osc.util.KVKeys.AI_JUDGE_SOURCE, v)
                        },
                    )
                }
            }

            Spacer(Modifier.height(28.dp))

            SettingsGroup(title = stringResource(R.string.settings_group_play_search)) {
                SettingsCard(SettingsCardPosition.FIRST) {
                    SettingsSwitchRow(
                        title = stringResource(R.string.settings_auto_switch_line),
                        leadingIconRes = R.drawable.ic_pref_auto_switch_line,
                        checked = playbackConfig.autoSwitchLine,
                        onCheckedChange = { PlaybackSettingsState.autoSwitchLine = it },
                    )
                }
                SettingsCard(SettingsCardPosition.MIDDLE) {
                    SettingsSwitchRow(
                        title = stringResource(R.string.settings_m3u8_purify),
                        leadingIconRes = R.drawable.ic_pref_m3u8_purify,
                        checked = playbackConfig.m3u8Purify,
                        onCheckedChange = { PlaybackSettingsState.m3u8Purify = it },
                    )
                }
                SettingsCard(SettingsCardPosition.MIDDLE) {
                    SettingsSwitchRow(
                        title = stringResource(R.string.settings_danmu_switch),
                        leadingIconRes = R.drawable.ic_pref_danmu,
                        checked = danmuConfig.open,
                        onCheckedChange = { DanmuSettingsState.open = it },
                    )
                }
                SettingsCard(SettingsCardPosition.MIDDLE) {
                    // 副标题即权限状态，单行：未授权时"授权"二字下划线可点击跳授权页
                    SettingsSwitchRow(
                        title = "退出时画中画播放",
                        leadingIconRes = R.drawable.ic_pref_pip,
                        checked = pipOnLeave,
                        onCheckedChange = { v ->
                            pipOnLeave = v
                            com.github.avbox.osc.util.KV.put(com.github.avbox.osc.util.KVKeys.PIP_ON_LEAVE, v)
                        },
                        subtitleContent = if (!pipOnLeave) null else {
                            {
                                if (overlayGranted) {
                                    Text(
                                        text = "悬浮窗已授权",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                } else {
                                    val pipAnnotated = androidx.compose.ui.text.buildAnnotatedString {
                                        append("前往")
                                        pushStyle(
                                            androidx.compose.ui.text.SpanStyle(
                                                textDecoration = androidx.compose.ui.text.style.TextDecoration.Underline
                                            )
                                        )
                                        append("授权")
                                        pop()
                                    }
                                    Text(
                                        text = pipAnnotated,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.clickable {
                                            runCatching {
                                                pipContext.startActivity(
                                                    android.content.Intent(
                                                        android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                                        android.net.Uri.parse("package:" + pipContext.packageName)
                                                    ).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                                                )
                                            }
                                        },
                                    )
                                }
                            }
                        },
                    )
                }
                SettingsCard(SettingsCardPosition.MIDDLE) {
                    SettingsRow(
                        title = "自定义启动画面",
                        leadingIconRes = R.drawable.ic_taobox_gift,
                        valueText = if (splashEnabled) "已启用" else "关闭",
                        onClick = { splashDialog = true },
                    )
                }
                SettingsCard(SettingsCardPosition.MIDDLE) {
                    SettingsRow(
                        title = stringResource(R.string.settings_danmu_api),
                        leadingIconRes = R.drawable.ic_pref_danmu_api,
                        valueText = stringResource(if (danmuConfig.api.isEmpty()) R.string.common_not_set else R.string.common_set),
                        onClick = { danmuApiDialog = true },
                    )
                }
                SettingsCard(SettingsCardPosition.MIDDLE) {
                    SettingsRow(
                        title = "弹弹play AppId",
                        leadingIconRes = R.drawable.ic_pref_danmu_api,
                        valueText = if (danmuConfig.appId.isEmpty()) stringResource(R.string.common_not_set) else danmuConfig.appId,
                        onClick = { ddpAppIdDialog = true },
                    )
                }
                SettingsCard(SettingsCardPosition.MIDDLE) {
                    SettingsRow(
                        title = "弹弹play 密钥",
                        leadingIconRes = R.drawable.ic_pref_danmu_api,
                        valueText = if (danmuConfig.appSecret.isEmpty()) stringResource(R.string.common_not_set) else stringResource(R.string.common_set),
                        onClick = { ddpSecretDialog = true },
                    )
                }
                SettingsCard(SettingsCardPosition.MIDDLE) {
                    SettingsRow(
                        title = "在线字幕 API",
                        leadingIconRes = R.drawable.ic_pref_subtitle_api,
                        valueText = if (com.github.avbox.osc.util.KV
                                .get(com.github.avbox.osc.util.KVKeys.SUBTITLE_API, "").isEmpty()
                        ) "未设置" else "已设置",
                        onClick = { subtitleApiDialog = true },
                    )
                }
                SettingsCard(SettingsCardPosition.MIDDLE) {
                    SettingsSliderRow(
                        title = stringResource(R.string.settings_long_press_speed),
                        leadingIconRes = R.drawable.ic_pref_long_press_speed,
                        value = sliderSpeed.toFloat(),
                        valueText = "${sliderSpeed}x",
                        valueRange = 2f..10f,
                        steps = 7,
                        onValueChange = { sliderSpeed = (it - 2).roundToInt() + 2 },
                        onValueChangeFinished = {
                            if (sliderSpeed != uiConfig.longPressSpeed) {
                                UiSettingsState.longPressSpeed = sliderSpeed
                            }
                        },
                    )
                }
                SettingsCard(SettingsCardPosition.LAST) {
                    SettingsSliderRow(
                        title = stringResource(R.string.settings_buffer_time),
                        subtitle = "预加载缓冲倍率，越大越不易卡顿但起播稍慢",
                        leadingIconRes = R.drawable.ic_pref_buffer_time,
                        value = sliderBuffer.toFloat(),
                        valueText = "${sliderBuffer}倍",
                        valueRange = 1f..10f,
                        steps = 8,
                        onValueChange = { sliderBuffer = (it - 1).roundToInt() + 1 },
                        onValueChangeFinished = {
                            if (sliderBuffer != playbackConfig.bufferTimes) {
                                PlaybackSettingsState.bufferTimes = sliderBuffer
                            }
                        },
                    )
                }
            }

            Spacer(Modifier.height(28.dp))
            SettingsGroup(title = stringResource(R.string.settings_group_threads)) {
                SettingsCard(SettingsCardPosition.FIRST) {
                    SettingsSliderRow(
                        title = "离线下载并发",
                        subtitle = "同时进行的下载任务数量",
                        leadingIconRes = R.drawable.ic_pref_download_tasks,
                        value = sliderOfflineConcurrency.toFloat(),
                        valueText = "$sliderOfflineConcurrency",
                        // steps=4：间隔=(6-1)/(4+1)=1 → 1,2,3,4,5,6 六档整数
                        valueRange = 1f..6f,
                        steps = 4,
                        // 刻度间隔=1（steps=4），it 本身就是 1..6 的整数，直接取整即可
                        // （旧公式 (it-1) 少了 +1，最大只能设到 5，且显示值与滑块位置错一格）
                        onValueChange = { sliderOfflineConcurrency = it.roundToInt().coerceIn(1, 6) },
                        onValueChangeFinished = {
                            if (sliderOfflineConcurrency != com.github.avbox.osc.util.KV.get(
                                    com.github.avbox.osc.util.KVKeys.OFFLINE_CONCURRENCY,
                                    com.github.avbox.osc.util.KVKeys.OFFLINE_CONCURRENCY_DEFAULT,
                                )
                            ) {
                                com.github.avbox.osc.util.KV.put(
                                    com.github.avbox.osc.util.KVKeys.OFFLINE_CONCURRENCY,
                                    sliderOfflineConcurrency,
                                )
                            }
                        },
                    )
                }
                SettingsCard(SettingsCardPosition.MIDDLE) {
                    SettingsSliderRow(
                        title = stringResource(R.string.settings_search_threads),
                        leadingIconRes = R.drawable.ic_pref_search_threads,
                        value = sliderThreads.toFloat(),
                        valueText = "$sliderThreads",
                        valueRange = 16f..64f,
                        steps = 2,
                        onValueChange = { sliderThreads = ((it - 16) / 16).roundToInt() * 16 + 16 },
                        onValueChangeFinished = {
                            if (sliderThreads != searchConfig.searchThreads) {
                                SearchSettingsState.searchThreads = sliderThreads
                            }
                        },
                    )
                }
                SettingsCard(SettingsCardPosition.MIDDLE) {
                    SettingsSliderRow(
                        title = stringResource(R.string.settings_download_threads),
                        subtitle = stringResource(R.string.settings_download_threads_sub),
                        leadingIconRes = R.drawable.ic_pref_download_threads,
                        value = sliderDownloadThreads.toFloat(),
                        valueText = "$sliderDownloadThreads",
                        // Compose steps = 端点之间的刻度数：间隔=(16-4)/(steps+1)。
                        // steps=5 → 间隔2 → 刻度 6,8,10,12,14（加上端点 4,16 共7档）。
                        // 之前 steps=6 → 间隔1.714，刻度不在偶数上，取整后错位"多一档"。
                        valueRange = 4f..16f,
                        steps = 5,
                        onValueChange = { sliderDownloadThreads = ((it - 4) / 2).roundToInt() * 2 + 4 },
                        onValueChangeFinished = {
                            if (sliderDownloadThreads != com.github.avbox.osc.util.KV.get(com.github.avbox.osc.util.KVKeys.DOWNLOAD_THREADS, com.github.avbox.osc.util.KVKeys.DOWNLOAD_THREADS_DEFAULT)) {
                                com.github.avbox.osc.util.KV.put(com.github.avbox.osc.util.KVKeys.DOWNLOAD_THREADS, sliderDownloadThreads)
                            }
                        },
                    )
                }
                SettingsCard(SettingsCardPosition.LAST) {
                    SettingsSliderRow(
                        title = stringResource(R.string.settings_play_connections),
                        subtitle = stringResource(R.string.settings_play_connections_sub),
                        leadingIconRes = R.drawable.ic_pref_play_connections,
                        value = sliderPlayConnections.toFloat(),
                        valueText = "$sliderPlayConnections",
                        // steps=3 → 间隔4 → 刻度 20,24,28（加端点 16,32 共5档）
                        valueRange = 16f..32f,
                        steps = 3,
                        onValueChange = { sliderPlayConnections = ((it - 16) / 4).roundToInt() * 4 + 16 },
                        onValueChangeFinished = {
                            if (sliderPlayConnections != com.github.avbox.osc.util.KV.get(com.github.avbox.osc.util.KVKeys.PLAY_CONNECTIONS, com.github.avbox.osc.util.KVKeys.PLAY_CONNECTIONS_DEFAULT)) {
                                com.github.avbox.osc.util.KV.put(com.github.avbox.osc.util.KVKeys.PLAY_CONNECTIONS, sliderPlayConnections)
                                // 即时生效：重建 client 让新 per-host 立刻起作用（原来要重启 App）
                                runCatching { com.github.avbox.osc.net.HttpClients.rebuildForConnections() }
                            }
                        },
                    )
                }
            }

            Spacer(Modifier.height(64.dp))
        }
    }

    if (aiBaseDialog) {
        TextEditDialog(
            title = "AI 接口地址",
            initialText = aiBase,
            onDismiss = { aiBaseDialog = false },
            onConfirm = { text ->
                aiBase = text.trim()
                com.github.avbox.osc.util.KV.put(com.github.avbox.osc.util.KVKeys.AI_BASE_URL, aiBase)
                aiBaseDialog = false
            },
        )
    }
    if (aiKeyDialog) {
        TextEditDialog(
            title = "AI API Key",
            initialText = com.github.avbox.osc.util.KV.get(com.github.avbox.osc.util.KVKeys.AI_API_KEY, ""),
            onDismiss = { aiKeyDialog = false },
            onConfirm = { text ->
                com.github.avbox.osc.util.KV.put(com.github.avbox.osc.util.KVKeys.AI_API_KEY, text.trim())
                aiHasKey = text.trim().isNotEmpty()
                aiKeyDialog = false
            },
        )
    }
    if (aiModelDialog) {
        TextEditDialog(
            title = "AI 模型名",
            initialText = aiModel,
            onDismiss = { aiModelDialog = false },
            onConfirm = { text ->
                aiModel = text.trim()
                com.github.avbox.osc.util.KV.put(com.github.avbox.osc.util.KVKeys.AI_MODEL, aiModel)
                aiModelDialog = false
            },
        )
    }

    if (subtitleApiDialog) {
        TextEditDialog(
            title = "在线字幕 API",
            initialText = com.github.avbox.osc.util.KV
                .get(com.github.avbox.osc.util.KVKeys.SUBTITLE_API, ""),
            onDismiss = { subtitleApiDialog = false },
            onConfirm = { text ->
                com.github.avbox.osc.util.KV.put(
                    com.github.avbox.osc.util.KVKeys.SUBTITLE_API, text.trim(),
                )
                subtitleApiDialog = false
            },
        )
    }

    if (splashDialog) {
        val ctx = LocalContext.current
        val pickImg = androidx.activity.compose.rememberLauncherForActivityResult(
            androidx.activity.result.contract.ActivityResultContracts.GetContent(),
        ) { uri ->
            if (uri != null) {
                runCatching {
                    ctx.contentResolver.takePersistableUriPermission(uri, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                com.github.avbox.osc.util.KV.put(com.github.avbox.osc.util.KVKeys.SPLASH_CUSTOM_URI, uri.toString())
                com.github.avbox.osc.util.KV.put(com.github.avbox.osc.util.KVKeys.SPLASH_CUSTOM_IS_VIDEO, false)
                com.github.avbox.osc.util.KV.put(com.github.avbox.osc.util.KVKeys.SPLASH_CUSTOM_ENABLED, true)
                splashEnabled = true
                splashDialog = false
            }
        }
        val pickVideo = androidx.activity.compose.rememberLauncherForActivityResult(
            androidx.activity.result.contract.ActivityResultContracts.GetContent(),
        ) { uri ->
            if (uri != null) {
                runCatching {
                    ctx.contentResolver.takePersistableUriPermission(uri, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                com.github.avbox.osc.util.KV.put(com.github.avbox.osc.util.KVKeys.SPLASH_CUSTOM_URI, uri.toString())
                com.github.avbox.osc.util.KV.put(com.github.avbox.osc.util.KVKeys.SPLASH_CUSTOM_IS_VIDEO, true)
                com.github.avbox.osc.util.KV.put(com.github.avbox.osc.util.KVKeys.SPLASH_CUSTOM_ENABLED, true)
                splashEnabled = true
                splashDialog = false
            }
        }
        AVBoxAlertDialog(
            onDismissRequest = { splashDialog = false },
            title = { Text("自定义启动画面") },
            text = {
                Column {
                    Text("图片或视频会等比放大铺满全屏，点击可跳过。", style = MaterialTheme.typography.bodySmall)
                    Spacer(Modifier.height(10.dp))
                    Row(horizontalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(10.dp)) {
                        TextButton(onClick = { pickImg.launch("image/*") }) { Text("选图片") }
                        TextButton(onClick = { pickVideo.launch("video/*") }) { Text("选视频") }
                    }
                    if (splashEnabled) {
                        Spacer(Modifier.height(4.dp))
                        TextButton(onClick = {
                            com.github.avbox.osc.util.KV.put(com.github.avbox.osc.util.KVKeys.SPLASH_CUSTOM_ENABLED, false)
                            splashEnabled = false
                            splashDialog = false
                        }) { Text("恢复默认启动画面") }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { splashDialog = false }) { Text("完成") }
            },
        )
    }

    if (danmuApiDialog) {
        TextEditDialog(
            title = stringResource(R.string.settings_danmu_api),
            initialText = danmuConfig.api,
            onDismiss = { danmuApiDialog = false },
            onConfirm = { text ->
                DanmuSettingsState.api = text
                danmuApiDialog = false
            },
        )
    }
    if (ddpAppIdDialog) {
        TextEditDialog(
            title = "弹弹play AppId",
            initialText = danmuConfig.appId,
            placeholder = "请输入弹弹play AppId",
            onDismiss = { ddpAppIdDialog = false },
            onConfirm = { text ->
                DanmuSettingsState.appId = text.trim()
                ddpAppIdDialog = false
            },
        )
    }
    if (ddpSecretDialog) {
        TextEditDialog(
            title = "弹弹play 密钥",
            initialText = danmuConfig.appSecret,
            placeholder = "请输入弹弹play 应用密钥",
            onDismiss = { ddpSecretDialog = false },
            onConfirm = { text ->
                DanmuSettingsState.appSecret = text.trim()
                ddpSecretDialog = false
            },
        )
    }
}

@Composable
private fun CollectColumnsRow(columns: Int, onSelect: (Int) -> Unit) {
    val options = listOf(
        stringResource(R.string.settings_collect_columns_three),
        stringResource(R.string.settings_collect_columns_two),
    )
    val selectedIndex = if (columns == 3) 0 else 1
    SettingsOptionMenuRow(
        title = stringResource(R.string.settings_collect_columns),
        leadingIconRes = R.drawable.ic_pref_collect_columns,
        valueText = options[selectedIndex],
        options = options,
        selectedIndex = selectedIndex,
        onSelect = { idx -> onSelect(if (idx == 0) 3 else 2) },
    )
}

@Composable
private fun LanguageRow() {
    val available = LanguageManager.available()
    val current = LanguageManager.current()
    val context = LocalContext.current
    var pending by remember { mutableStateOf<AppLanguage?>(null) }
    var rollback by remember { mutableStateOf(AppLanguage.System) }
    var restarting by remember { mutableStateOf(false) }
    SettingsOptionMenuRow(
        title = stringResource(R.string.settings_language),
        leadingIconRes = R.drawable.ic_pref_language,
        valueText = stringResource(languageLabelRes(current)),
        options = available.map { stringResource(languageLabelRes(it)) },
        selectedIndex = available.indexOf(current),
        onSelect = { idx ->
            val target = available.getOrNull(idx)
            if (target != null && target != current) {
                rollback = current
                LanguageManager.set(target)
                pending = target
            }
        },
    )
    val cancel = {
        LanguageManager.set(rollback)
        pending = null
    }
    pending?.let {
        AVBoxAlertDialog(
            onDismissRequest = cancel,
            text = { Text(stringResource(R.string.settings_language_restart_message)) },
            dismissButton = {
                val dismissAnimated = LocalSheetDismiss.current
                TextButton(onClick = { dismissAnimated() }) { Text(stringResource(R.string.common_cancel)) }
            },
            confirmButton = {
                val dismissThen = LocalSheetDismissThen.current
                TextButton(onClick = {
                    dismissThen {
                        pending = null
                        restarting = true
                    }
                }) { Text(stringResource(R.string.common_confirm)) }
            },
        )
    }
    if (restarting) {
        LaunchedEffect(Unit) {
            withFrameNanos { }
            withFrameNanos { }
            restartApp(context.applicationContext)
        }
    }
}

private fun languageLabelRes(lang: AppLanguage): Int = when (lang) {
    AppLanguage.System -> R.string.settings_language_system
    AppLanguage.SimplifiedChinese -> R.string.settings_language_zh_hans
    AppLanguage.English -> R.string.settings_language_en
    AppLanguage.TraditionalTW -> R.string.settings_language_zh_hant_tw
    AppLanguage.TraditionalHK -> R.string.settings_language_zh_hant_hk
}
