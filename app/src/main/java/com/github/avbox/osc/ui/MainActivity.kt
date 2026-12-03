package com.github.avbox.osc.ui

import android.content.res.Configuration
import android.os.Build
import androidx.compose.foundation.layout.Box
import androidx.compose.ui.Modifier
import androidx.compose.foundation.layout.fillMaxSize
import com.github.avbox.osc.ui.theme.enableTransparentEdgeToEdge
import androidx.compose.ui.platform.ComposeView
import androidx.core.view.WindowCompat
import com.github.avbox.osc.R
import com.github.avbox.osc.ui.base.BaseActivity
import com.github.avbox.osc.player.PlaybackService
import com.github.avbox.osc.ui.page.MainScreen
import androidx.compose.runtime.remember
import com.github.avbox.osc.ui.theme.AVBoxTheme
import com.github.avbox.osc.ui.theme.AppThemeState
import com.github.avbox.osc.util.PermissionHelper

private const val PREWARM_ON_RESUME_DELAY_MS = 2000L

class MainActivity : BaseActivity() {

    override fun shouldRefreshAutoSize(): Boolean = true

    override fun hideSysBar() {
    }

    private fun applyStatusBarAppearance() {
        val night = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        val light = !AppThemeState.isDark(night)
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = light
            isAppearanceLightNavigationBars = light
        }
    }

    override fun onResume() {
        super.onResume()
        applyStatusBarAppearance()
        intent?.getStringExtra("target")?.let { target ->
            if (target == "play") {
                // 画中画通知点击：直接进播放页
                val vod: com.github.avbox.osc.bean.VodInfo? = com.github.avbox.osc.ui.DetailActivity.lastVodInfo
                if (vod != null) {
                    val intent = android.content.Intent(this, com.github.avbox.osc.ui.DetailActivity::class.java)
                    intent.putExtra("id", vod.id)
                    intent.putExtra("sourceKey", vod.sourceKey)
                    intent.putExtra("title", vod.name)
                    startActivity(intent)
                }
            } else {
                com.github.avbox.osc.ui.page.MainNavRequest.navigate(target)
            }
            intent?.removeExtra("target")
        }
        PlaybackService.prewarm(this, PREWARM_ON_RESUME_DELAY_MS)
    }

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        this.intent = intent
        intent.getStringExtra("target")?.let { target ->
            if (target == "play") {
                // 画中画通知点击：直接进播放页（与 onResume 相同逻辑）
                val vod: com.github.avbox.osc.bean.VodInfo? = com.github.avbox.osc.ui.DetailActivity.lastVodInfo
                if (vod != null) {
                    val playIntent = android.content.Intent(this, com.github.avbox.osc.ui.DetailActivity::class.java)
                    playIntent.putExtra("id", vod.id)
                    playIntent.putExtra("sourceKey", vod.sourceKey)
                    playIntent.putExtra("title", vod.name)
                    startActivity(playIntent)
                }
            } else {
                com.github.avbox.osc.ui.page.MainNavRequest.navigate(target)
            }
            intent.removeExtra("target")
        }
    }

    override fun init() {
        enableTransparentEdgeToEdge()
        applyStatusBarAppearance()
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R && !PermissionHelper.isStorageGranted(this)) {
            PermissionHelper.requestStorage(this) { _, _ -> }
        }
        PermissionHelper.requestNotificationIfNeeded(this)
        findViewById<ComposeView>(R.id.compose_view).setContent {
            AVBoxTheme {
                Box(modifier = Modifier.fillMaxSize()) {
                    MainScreen()
                    // 自定义启动画面：未启用时立即结束，不显示任何内容
                    // （系统启动图已移除，此画面是唯一的启动图，不会再叠加出两张）
                    com.github.avbox.osc.ui.SplashOverlay(onFinished = {})
                }
            }
        }
    }
}
