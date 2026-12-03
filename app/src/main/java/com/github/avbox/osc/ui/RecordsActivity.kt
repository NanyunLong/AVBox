package com.github.avbox.osc.ui

import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.github.avbox.osc.api.AppBootstrap
import com.github.avbox.osc.ui.base.BaseActivity
import com.github.avbox.osc.ui.page.RecordsPage
import com.github.avbox.osc.ui.theme.AVBoxTheme
import com.github.avbox.osc.ui.theme.enableTransparentEdgeToEdge

/**
 * 独立的历史记录页：主页右上角「记录」入口启动。
 * 作为主页的下一层页面（独立 Activity），不与底部导航同层，
 * 返回键自然回主页，底部导航不出现。
 */
class RecordsActivity : BaseActivity() {

    override fun shouldRefreshAutoSize(): Boolean = true

    override fun init() {
        enableTransparentEdgeToEdge()
        findViewById<androidx.compose.ui.platform.ComposeView>(com.github.avbox.osc.R.id.compose_view).setContent {
            AVBoxTheme {
                // 确保订阅/历史数据源已初始化（HistoryViewModel 依赖 Boot.Ready）
                LaunchedEffect(Unit) { AppBootstrap.start() }
                Box(modifier = Modifier.fillMaxSize()) {
                    RecordsPage(contentPadding = PaddingValues(0.dp))
                }
            }
        }
    }
}
