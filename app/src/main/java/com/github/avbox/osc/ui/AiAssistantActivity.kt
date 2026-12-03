package com.github.avbox.osc.ui

import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.snapshotFlow
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.github.avbox.osc.ui.page.AiAssistantPage
import com.github.avbox.osc.ui.settings.UiSettingsState
import com.github.avbox.osc.ui.theme.AVBoxTheme
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

class AiAssistantActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 丝滑跳转：从右侧滑入，返回时滑出
        overridePendingTransition(android.R.anim.slide_in_left, android.R.anim.slide_out_right)
        // 状态栏显隐跟随「设置-隐藏状态栏」开关：本页不继承 BaseActivity，
        // 需自行读取 UiSettingsState 并在开关变化时刷新。
        applyHideStatusBarPref()
        observeHideStatusBar()
        setContent {
            AVBoxTheme {
                AiAssistantPage(androidx.compose.foundation.layout.PaddingValues())
            }
        }
    }

    private fun applyHideStatusBarPref() {
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        if (UiSettingsState.config.hideStatusBar) {
            controller.systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller.hide(WindowInsetsCompat.Type.statusBars())
        } else {
            controller.show(WindowInsetsCompat.Type.statusBars())
        }
    }

    private fun observeHideStatusBar() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                snapshotFlow { UiSettingsState.config.hideStatusBar }
                    .distinctUntilChanged()
                    .collect { applyHideStatusBarPref() }
            }
        }
    }

    override fun finish() {
        super.finish()
        overridePendingTransition(android.R.anim.slide_in_left, android.R.anim.slide_out_right)
    }

    companion object {
        fun start(context: Context) {
            context.startActivity(Intent(context, AiAssistantActivity::class.java))
        }
    }
}
