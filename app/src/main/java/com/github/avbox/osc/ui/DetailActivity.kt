package com.github.avbox.osc.ui

import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.net.Uri
import android.os.Looper
import android.app.PictureInPictureParams
import android.os.Build
import android.os.SystemClock
import android.util.Rational
import android.webkit.WebView
import android.widget.Toast
import androidx.activity.compose.setContent
import com.github.avbox.osc.ui.theme.enableTransparentEdgeToEdge
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModelProvider
import com.github.avbox.osc.R
import com.github.avbox.osc.ui.base.BaseActivity
import com.github.avbox.osc.bean.VodInfo
import com.github.avbox.osc.ui.components.SheetHostScaffold
import com.github.avbox.osc.player.PageHost
import com.github.avbox.osc.player.PlaybackController
import com.github.avbox.osc.player.PlaybackNotification
import com.github.avbox.osc.player.PlaybackService
import com.github.avbox.osc.player.engine.MediaSources
import com.github.avbox.osc.player.core.PlayState
import com.github.avbox.osc.ui.player.PlayContainer
import com.github.avbox.osc.ui.settings.UiSettingsState
import com.github.avbox.osc.ui.theme.AVBoxTheme
import com.github.avbox.osc.ui.theme.AppThemeState
import com.github.avbox.osc.util.AppLog
import com.github.avbox.osc.util.PermissionHelper
import com.github.avbox.osc.util.SpiderStorageNotice
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.launch

private const val SYSBAR_APPEARANCE_REASSERT_DELAY_MS = 400L

class DetailActivity : BaseActivity(), PageHost {
    companion object {
        var lastVodInfo: com.github.avbox.osc.bean.VodInfo? = null
            private set
        private val webViewPreheated = AtomicBoolean(false)
    }


    private val vm: DetailViewModel by lazy {
        ViewModelProvider(this)[DetailViewModel::class.java]
    }

    var playContainer: PlayContainer? by mutableStateOf<PlayContainer?>(null)

    /** home→PiP 发起时刻：onStop 用它区分「进 PiP 过渡期」与「叉掉小窗」。 */
    private var pipEnterAtMs: Long = 0L
        private set
    private var appliedFullscreen = false
    private var pendingEpisodeSync = false
    private var videoSizeWatchArmed = false

    private val localSubtitlePicker = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) playContainer?.onLocalSubtitlePicked(uri)
    }

    override fun launchLocalSubtitlePicker() {
        try {
            SpiderStorageNotice.suppress()
            localSubtitlePicker.launch(arrayOf("*/*"))
        } catch (e: Exception) {
            Toast.makeText(this, getString(R.string.toast_file_picker_unavailable), Toast.LENGTH_SHORT).show()
        }
    }

    override fun shouldRefreshAutoSize(): Boolean = true

    override fun hideSysBar() {
        if (vm.fullScreen.value) super.hideSysBar()
    }

    override fun keepStatusBarHidden(): Boolean = vm.fullScreen.value

    private var statusBarIconsLight = false

    fun setStatusBarIconsLight(light: Boolean) {
        if (statusBarIconsLight == light) return
        statusBarIconsLight = light
        applyStatusBarAppearance()
    }

    private fun applyStatusBarAppearance() {
        val systemDark = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = statusBarIconsLight
            isAppearanceLightNavigationBars = !AppThemeState.isDark(systemDark)
        }
    }

    override fun init() {
        enableTransparentEdgeToEdge()
        applyStatusBarAppearance()
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                val container = playContainer
                if (vm.enteringFullscreen.value) {
                    vm.cancelEntrySlide()
                    container?.stopForExitFullscreen()
                    return
                }
                if (vm.exitingFullscreen.value) return
                if (vm.fullScreen.value) {
                    if (container != null && container.onBackPressed()) return
                    if (DetailPlaybackPolicy.plan(DetailPlaybackEntry.ExitFullscreen).stopPlayback) {
                        container?.stopForExitFullscreen()
                    }
                    vm.onFullScreenToggleRequested(false, playbackFacts())
                    container?.hideTipOnUiThread()
                } else {
                    if (vm.backToPreviousTarget()) {
                        pendingEpisodeSync = false
                        return
                    }
                    container?.setPlayTitle(false)
                    container?.setExitingPreview(true)
                    finish()
                }
            }
        })
        vm.initFromIntent(intent)
        findViewById<androidx.compose.ui.platform.ComposeView>(R.id.compose_view).setContent {
            AVBoxTheme(manageStatusBarIcons = false) {
                SheetHostScaffold {
                    DetailScreen(activity = this, vm = vm)
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        // 悬浮窗单击扩大回来：保持全屏续播，不退出全屏
        if (intent.getBooleanExtra("pip_expand", false)) {
            com.github.avbox.osc.util.DiagLog.i("PIP", "onNewIntent pip_expand: keep fullscreen")
            return
        }
        pendingEpisodeSync = false
        vm.onFullScreenToggleRequested(false, playbackFacts())
        vm.dismissEpisodeSheet()
        playContainer?.cancelCastWait()
        playContainer?.endCastPrepare()
        playContainer?.uiState()?.clearOverlays()
        playContainer?.hideTipOnUiThread()
        vm.pushTargetFromIntent(intent)
    }

    fun ensurePlayContainer(): PlayContainer {
        if (playContainer == null) {
            playContainer = PlayContainer(this).also {
                it.pageHostRef = this
                it.setPreviewMode(true)
                it.qualitySelectedListener = PlayContainer.OnQualitySelectedListener { position -> vm.onQualitySelectionAccepted(position) }
            }
        }
        return requireNotNull(playContainer) { "play container not created" }
    }

    fun preheatWebView() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            runOnUiThread { preheatWebView() }
            return
        }
        if (!webViewPreheated.compareAndSet(false, true)) return
        val startedAt = System.nanoTime()
        try {
            WebView(this).destroy()
            AppLog.i("echo-webview-prewarm: " + (System.nanoTime() - startedAt) / 1_000_000L + "ms")
        } catch (th: Throwable) {
            AppLog.e("DetailActivity", th)
        }
    }

    fun playbackFacts(): DetailPlaybackFacts = DetailPlaybackFacts(
        landscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE,
    )

    private fun releasePlayContainer() {
        playContainer?.hostDestroy()
        playContainer = null
    }

    override fun context(): Context = this

    override fun isPageAlive(): Boolean = !isFinishing && !isDestroyed

    override fun runOnUi(action: Runnable) {
        if (isPageAlive()) runOnUiThread(action)
    }

    override fun toast(text: CharSequence) {
        Toast.makeText(this, text, Toast.LENGTH_SHORT).show()
    }

    override fun requestNotificationPermission() {
        PermissionHelper.requestNotificationIfNeeded(this)
    }

    override fun onPlaybackLinesExhausted(): Boolean = startDetailFallbackAfterLinesExhausted()

    override fun showEpisodeSheet() {
        if (vm.vodInfo != null) vm.showEpisodeSheet()
    }

    fun playCurrent() {
        val container = ensurePlayContainer()
        container.cancelCastWait()
        container.endCastPrepare()
        container.clearCastAbort()
        val session = vm.preparePlaySession()
        if (session == null) {
            container.clearSourceSwitchTip()
            return
        }
        container.setData(session)
    }

    fun ensurePlaying(): PlayContainer {
        val container = ensurePlayContainer()
        if (!engineOwnsDetailContent()) {
            playCurrent()
        } else {
            container.ensurePlaybackActive()
        }
        return container
    }

    /**
     * 引擎里已经装着内容、但装的是别的影片时（典型场景：在影片 A 的音乐页返回首页，
     * 再打开全新影片 B），不能直接复用，否则音乐页拿到的是 A 的海报与内容。
     */
    private fun engineOwnsDetailContent(): Boolean {
        val playing = PlaybackService.peek()?.controller()?.vod() ?: return false
        val info = vm.vodInfo ?: return false
        return contentMatches(playing, info)
    }

    private fun contentMatches(playing: VodInfo, info: VodInfo): Boolean {
        if (playing.id != info.id) return false
        // 首页复用同一播放器实例时 controller 的 sourceKey 可能取自上次会话，
        // 因此只在本页确实用过该源时才要求源一致，避免把同一影片误判成新内容。
        val expectedSource = vm.firstsourceKey
        return expectedSource.isEmpty()
            || playing.sourceKey == expectedSource
            || vm.sourceKey == expectedSource
    }

    fun openCast() {
        val container = ensurePlayContainer()
        container.cancelCastWait()
        container.beginCastPrepare()
        val session = vm.preparePlaySession()
        if (session == null) {
            container.endCastPrepare()
            Toast.makeText(this, getString(R.string.toast_no_cast_url), Toast.LENGTH_SHORT).show()
            return
        }
        container.setData(session)
        container.beginCastWait()
    }

    fun musicPlaybackDetected(): Boolean {
        if (!UiSettingsState.config.musicAutoOpenPage) return false
        val container = playContainer ?: return false
        val engine = PlaybackService.peek() ?: return false
        if (engine.isReleased() || engine.attachedPage() !== container) return false
        val state = engine.player().playState
        val accepted = state == PlayState.PREPARING ||
            state == PlayState.PREPARED ||
            state == PlayState.BUFFERING ||
            state == PlayState.BUFFERED ||
            state == PlayState.PLAYING
        return accepted && isAudioContent()
    }

    fun isAudioContent(): Boolean {
        val controller = PlaybackService.peek()?.controller() ?: return false
        val url = controller.webPlayUrl() ?: return false
        return PlaybackController.looksLikeAudioUrl(url) || controller.isAudioOnlyContent()
    }

    fun openMusicPlayer() {
        if (vm.vodInfo == null) {
            Toast.makeText(this, getString(R.string.detail_content_not_ready), Toast.LENGTH_SHORT).show()
            return
        }
        if (isIsoPlayback()) {
            Toast.makeText(this, getString(R.string.player_iso_music_unsupported), Toast.LENGTH_SHORT).show()
            return
        }
        // 先按纯音频启动，避免详情页这一帧就把视频解码器建起来（交接后无法回收）。
        prepareAudioOnlyForMusicPage()
        ensurePlaying()
        if (!handOffToMusicPlayer()) {
            Toast.makeText(this, getString(R.string.detail_no_playable_content), Toast.LENGTH_SHORT).show()
        }
    }

    private fun isIsoPlayback(): Boolean {
        val controller = PlaybackService.peek()?.controller() ?: return false
        if (!engineOwnsDetailContent()) return false
        return MediaSources.isoHeaders(controller.webHeaderMap()) || controller.isIsoEscalated()
    }

    private fun prepareAudioOnlyForMusicPage() {
        PlaybackService.peek()?.controller()?.setMusicAudioOnly(true)
    }

    private fun restoreVideoAfterMusicPage() {
        PlaybackService.peek()?.controller()?.setMusicAudioOnly(false)
    }

    fun handOffToMusicPlayer(): Boolean {
        val container = playContainer ?: run {
            restoreVideoAfterMusicPage()
            return false
        }
        val playing = PlaybackService.peek()?.controller()?.vod()
        if (playing == null) {
            restoreVideoAfterMusicPage()
            return false
        }
        // 引擎里若还装着别的影片，先切到本页内容，避免音乐页显示上一部影片。
        val info = vm.vodInfo
        if (info != null && !contentMatches(playing, info)) {
            AppLog.i("echo-music handoff switch content: " + playing.id + " -> " + info.id)
            restoreVideoAfterMusicPage()
            playCurrent()
        }
        prepareAudioOnlyForMusicPage()
        val keepDetailPage = !isAudioContent()
        container.setExitingPreview(true)
        container.handOverToNextPage()
        MusicPlayerActivity.start(this, vm.firstsourceKey)
        if (keepDetailPage) pendingEpisodeSync = true else finish()
        return true
    }

    private fun syncEpisodeAfterMusicPage() {
        if (!pendingEpisodeSync) return
        pendingEpisodeSync = false
        vm.syncEpisodeAfterMusicReturn()
    }

    fun applyFullscreen(full: Boolean) {
        if (appliedFullscreen == full) return
        appliedFullscreen = full
        // 全屏时跟随手机方向：竖着就是竖屏，横着自动转横屏
        requestedOrientation = if (full) {
            ActivityInfo.SCREEN_ORIENTATION_FULL_SENSOR
        } else {
            orientationPolicyValue()
        }
        if (full) {
            hideSysBar()
        } else {
            videoSizeWatchArmed = false
            playContainer?.videoSizeReadyListener = null
            val controller = WindowCompat.getInsetsController(window, window.decorView)
            controller.show(WindowInsetsCompat.Type.navigationBars())
            applyHideStatusBarPref()
            applyStatusBarAppearance()
            window.decorView.postDelayed({
                if (!isFinishing && !isDestroyed) applyStatusBarAppearance()
            }, SYSBAR_APPEARANCE_REASSERT_DELAY_MS)
        }
        syncFullBoxSideEffects()
    }

    private fun armVideoSizeWatch() {
        val container = playContainer ?: return
        if (container.hasVideoSize()) {
            applyVideoOrientation(container.isPortraitVideo())
            return
        }
        if (videoSizeWatchArmed) return
        videoSizeWatchArmed = true
        container.videoSizeReadyListener = { portraitVideo -> onVideoSizeReady(portraitVideo) }
    }

    private fun onVideoSizeReady(portraitVideo: Boolean) {
        if (!videoSizeWatchArmed) return
        videoSizeWatchArmed = false
        playContainer?.videoSizeReadyListener = null
        applyVideoOrientation(portraitVideo)
    }

    private fun applyVideoOrientation(portraitVideo: Boolean) {
        // 视频尺寸不再强制横屏，方向完全交给传感器
    }

    /**
     * 按当前真实全屏状态刷新 previewMode。PiP 进出会连环触发
     * onConfigurationChanged + onPictureInPictureModeChanged，二者都调这里，但
     * setPreviewMode 已幂等——过渡期值没变就是 no-op，不会重建 surface。
     *
     * PiP 过渡期（inPipTransition=true）冻结切换：此时 vm.fullScreen/rotating 还没稳定，
     * 立即设会把布局切成 preview 模式 → verticalSlidingDisabled 置位 → 手势失效。
     * 退出 PiP 后延迟 350ms 到状态稳定再设一次（onPictureInPictureModeChanged 退出分支调度）。
     */
    @Volatile
    private var inPipTransition = false

    private fun applyPreviewModeForCurrentState() {
        if (inPipTransition) {
            com.github.avbox.osc.util.DiagLog.i("PIP", "applyPreviewMode frozen (transition) isFullBox=${isFullBox()}")
            return
        }
        playContainer?.setPreviewMode(!isFullBox())
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        settleRotationAfterExit()
        // 方向变化后无论来源（传感器/按钮），都按真实全屏状态刷新 previewMode，
        // 避免按钮切屏路径手势失效（vm.rotating 只覆盖传感器路径）。
        // setPreviewMode 已幂等：PiP 进出反复回调时值没变就是 no-op，不会重建 surface。
        applyPreviewModeForCurrentState()
        com.github.avbox.osc.util.DiagLog.i(
            "ROT",
            "onConfigChanged orient=${newConfig.orientation} fullScreen=${vm.fullScreen.value} rotating=${vm.rotating.value} isFullBox=${isFullBox()} touchBlocked=${playContainer?.touchBlocked} controlsVisible=${playContainer?.uiState()?.controlsVisible}",
        )
        playContainer?.uiState()?.updateIsPortrait(
            newConfig.orientation == Configuration.ORIENTATION_PORTRAIT,
        )
    }

    fun settleRotationAfterExit() {
        if (!vm.rotating.value) return
        vm.settleRotation()
        // 旋转落定后按真实全屏状态刷新 previewMode，避免手势层停留在错误状态
        applyPreviewModeForCurrentState()
        syncFullBoxSideEffects()
    }

    fun setPlayerTouchBlocked(blocked: Boolean) {
        playContainer?.touchBlocked = blocked
        // 画中画里同时隐藏控件层，避免把前台按钮带进去
        // 直接操作 UI 状态，隐藏控件层
        playContainer?.uiState()?.updateControlsVisible(!blocked)
    }

    fun isFullBox(): Boolean {
        val landNow = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        return DetailFullScreenFrame.playerFullScreen(vm.rotating.value, vm.fullScreen.value, landNow)
    }

    private fun syncFullBoxSideEffects() {
        applyPreviewModeForCurrentState()
    }

    fun startDetailFallbackAfterLinesExhausted(): Boolean = vm.startFallbackAfterLinesExhausted()

    /** 用户按 Home / 切走时自动进入画中画（需在设置里开启）。 */
    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        tryEnterPip()
    }

    // 画中画关窗判定改为读真实 lifecycle 状态（见 onPictureInPictureModeChanged），
    // 不再用 onResume 标记：进 PiP 后系统仍会 onResume，标记不可靠。

    private fun tryEnterPip() {
        pipEnterAtMs = SystemClock.elapsedRealtime()
        com.github.avbox.osc.util.DiagLog.i("PIP", "tryEnterPip: setting=${com.github.avbox.osc.util.KV.get(com.github.avbox.osc.util.KVKeys.PIP_ON_LEAVE, false)} state=${playContainer?.viewBridge()?.playState()} overlay=${android.provider.Settings.canDrawOverlays(this)}")
        if (!com.github.avbox.osc.util.KV.get(com.github.avbox.osc.util.KVKeys.PIP_ON_LEAVE, false)) return
        val container = playContainer ?: return
        // 只是暂停在详情页时不必进画中画
        if (container.viewBridge().playState() != com.github.avbox.osc.player.core.PlayState.PLAYING) return
        // 进小窗前先收起所有呼出的控件，避免残留
        runCatching {
            container.uiState().pipMode = true
            container.uiState().updateControlsVisible(false)
            container.uiState().updateTopLeftVisible(false)
            container.uiState().updateTopRightVisible(false)
            container.uiState().updateLockState(
                com.github.avbox.osc.player.state.LockVisibility.GONE,
            )
            container.danmuLoadController?.setOverlayHidden(true)
        }
        // 优先自绘悬浮小窗（纯 View reparent，无黑屏无重连）；无悬浮窗权限则回退系统 PiP
        if (enterPipFloat()) return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        if (isInPictureInPictureMode) return
        if (!isFullBox()) return
        runCatching {
            setPictureInPictureParams(
                PictureInPictureParams.Builder()
                    .setAspectRatio(Rational(16, 9))
                    .build(),
            )
            enterPictureInPictureMode()
            AppLog.i("echo-pip enter (system fallback)")
        }.onFailure { AppLog.e("DetailActivity", it) }
    }

    /** 自绘悬浮小窗：把渲染视图 reparent 进悬浮窗（纯 View 操作，surface 不销毁）。 */
    private fun enterPipFloat(): Boolean {
        if (com.github.avbox.osc.player.PiPFloatManager.isShowing) return true
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return false
        if (!android.provider.Settings.canDrawOverlays(this)) {
            com.github.avbox.osc.util.DiagLog.i("PIP", "float skip: no overlay permission")
            return false
        }
        val container = playContainer ?: return false
        val kernel = container.kernelView ?: return false
        val renderView = kernel.pipDetachRenderView()
        if (renderView == null) {
            com.github.avbox.osc.util.DiagLog.i("PIP", "float skip: renderView null")
            return false
        }
        val vs = kernel.videoSize
        val ok = com.github.avbox.osc.player.PiPFloatManager.show(this, renderView, vs[0], vs[1], floatListener) { hv ->
            // 延迟建窗失败（无权限等）：还回渲染视图，恢复 pipMode
            runCatching { kernel.pipAttachRenderView(hv) }
            runCatching { playContainer?.uiState()?.pipMode = false }
        }
        if (!ok) {
            kernel.pipAttachRenderView(renderView)
            com.github.avbox.osc.util.DiagLog.i("PIP", "float show failed")
            return false
        }
        com.github.avbox.osc.util.DiagLog.i("PIP", "float enter (reparent)")
        return true
    }

    /** 收起悬浮小窗：渲染视图挂回 playerFrame。 */
    private fun collapsePipFloat() {
        if (!com.github.avbox.osc.player.PiPFloatManager.isShowing) return
        val kernel = playContainer?.kernelView
        // 带过渡动画收起：小窗放大淡出 → 挂回 playerFrame（画面连续无割裂）
        com.github.avbox.osc.player.PiPFloatManager.hideWithExpandAnimation { view ->
            runCatching { kernel?.pipAttachRenderView(view) }
        }
        runCatching {
            val c = playContainer
            c?.uiState()?.pipMode = false
            c?.danmuLoadController?.setOverlayHidden(false)
        }
        // 关键：标记 fromPip，hostResume 跳过 rebuildRenderViewAfterBackground（否则重连）
        playContainer?.resumeFromPip = true
        // 按当前真实全屏状态恢复 previewMode（否则卡在 preview 模式，画面缩到角落/手势失效）
        playContainer?.setPreviewMode(!isFullBox())
        com.github.avbox.osc.util.DiagLog.i("PIP", "float collapsed")
    }

    private val floatListener = object : com.github.avbox.osc.player.OnPiPActionListener,
        com.github.avbox.osc.player.PiPStateProvider {
        override fun isFloatPlaying(): Boolean = playContainer?.kernelView?.isPlaying == true

        override fun onPauseToggle() {
            val kernel = playContainer?.kernelView ?: return
            val wasPlaying = kernel.isPlaying
            if (wasPlaying) kernel.pause() else kernel.resume()
            // 用操作前的状态取反：pause/resume 后 isPlaying 可能还没异步更新
            com.github.avbox.osc.player.PiPFloatManager.syncPauseIcon(wasPlaying)
        }

        override fun onSeek(seconds: Int) {
            val kernel = playContainer?.kernelView ?: return
            kernel.seekTo((kernel.currentPosition + seconds * 1000L).coerceAtLeast(0L))
        }

        override fun onPrevEpisode() {
            val info = vm.vodInfo ?: return
            val idx = (info.playIndex ?: 0) - 1
            if (idx >= 0) vm.onEpisodeClick(idx)
        }

        override fun onNextEpisode() {
            val info = vm.vodInfo ?: return
            val list = info.seriesMap?.get(info.playFlag) ?: return
            val idx = (info.playIndex ?: 0) + 1
            if (idx < list.size) vm.onEpisodeClick(idx)
        }

        override fun onExpand() {
            // 控件条"返回播放页"：收起小窗并回到播放页（保持全屏状态，不触发退出全屏）
            // 方向跟随传感器（applyFullscreen 已设 FULL_SENSOR），不额外锁定
            collapsePipFloat()
            val intent = Intent(this@DetailActivity, DetailActivity::class.java)
            intent.addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            intent.putExtra("pip_expand", true)
            startActivity(intent)
        }

        override fun onClose() {
            // 叉掉小窗：停引擎 + 关播放页，后台无声
            com.github.avbox.osc.player.PiPFloatManager.hide { view ->
                runCatching { playContainer?.kernelView?.pipAttachRenderView(view) }
            }
            com.github.avbox.osc.util.DiagLog.i("PIP", "float closed by user: stop playback")
            stopPlaybackForPipClosed()
            finish()
        }
    }

    override fun onPictureInPictureModeChanged(
        isInPip: Boolean,
        newConfig: Configuration,
    ) {
        super.onPictureInPictureModeChanged(isInPip, newConfig)
        com.github.avbox.osc.util.DiagLog.i("PIP", "onPipChanged isInPip=$isInPip fullScreen=${vm.fullScreen.value} rotating=${vm.rotating.value} transition=$inPipTransition")
        if (isInPip) {
            inPipTransition = true
            // 进入 PiP：清空所有前台控件（顶栏/底栏/侧栏），小窗只保留纯净画面
            playContainer?.uiState()?.pipMode = true
            playContainer?.uiState()?.updateControlsVisible(false)
            playContainer?.uiState()?.updateTopLeftVisible(false)
            playContainer?.uiState()?.updateTopRightVisible(false)
            // 不拦触摸：小窗单击要能立刻隐藏控件，手势由 pipMode 在 gestureSession 里屏蔽
            playContainer?.touchBlocked = false
        } else {
            playContainer?.uiState()?.pipMode = false
            // 扩大回前台：只做 UI 恢复，**不在这里停止播放**。
            // 系统生命周期：扩大窗口时先回调 onPictureInPictureModeChanged(false) 再 onResume，
            // 此时 Activity 还没到 RESUMED 状态。如果在这里判断 lifecycle 状态会误判为「叉掉」，
            // 导致停引擎+finish，表现为：黑屏、无法返回、手势失效、再次进播放页也黑屏。
            // 叉掉窗口的判定改到 onStop：关窗时 Activity 不可见触发 onStop，扩大时不触发 onStop。
            // 标记本轮 resume 来自 PiP 扩大：hostResume 跳过渲染视图重建，避免闪屏/换源重连。
            playContainer?.resumeFromPip = true

            // 恢复触摸/手势/竖横切换
            playContainer?.touchBlocked = false
            // 按当前真实全屏状态恢复 previewMode。退出 PiP 时 vm.fullScreen
            // 仍为 true（全屏播放中），此时不能置回 preview 模式，否则竖屏手势全部失效。
            // 直接设一次并立即解冻：解冻后紧随的 onConfigurationChanged 才能按新状态刷新。
            // 若保持冻结到延迟结束，期间方向变化导致 isFullBox() 变了却没被应用，
            // previewMode 停留在错误值 → 手势判定读旧状态 → 扩大回来手势失效。
            playContainer?.setPreviewMode(!isFullBox())
            inPipTransition = false
            playContainer?.uiState()?.updateControlsVisible(false)
            playContainer?.uiState()?.updateTopLeftVisible(true)
            playContainer?.uiState()?.updateTopRightVisible(true)
            // 恢复弹幕显示（进 PiP 时被隐藏）
            playContainer?.danmuLoadController?.setOverlayHidden(false)
            // 清除画中画通知，不再重建，避免通知残留
            runCatching { com.github.avbox.osc.player.PlaybackNotification.clear(this) }
            return
        }
        // 仅画中画期间同步播放状态到系统媒体通知（由 PlaybackService 统一展示，
        // 不再使用独立的 PlaybackNotification，避免两个通知叠加）
    }

    override fun onResume() {
        super.onResume()
        // 用户主动回播放页：自动收起悬浮小窗（渲染视图挂回，续播无重连）
        if (com.github.avbox.osc.player.PiPFloatManager.isShowing) {
            collapsePipFloat()
        }
        lastVodInfo = vm.vodInfo
        applyStatusBarAppearance()
        playContainer?.hostResume()
        syncEpisodeAfterMusicPage()
        val container = playContainer ?: return
        com.github.avbox.osc.util.DiagLog.i("PIP", "onResume claimed=${container.hasClaimedPlayback()} owns=${container.ownsEngineContent()} active=${container.isPlaybackActive()} inPip=$isInPictureInPictureMode transition=$inPipTransition")
        // PiP 扩大回前台：引擎状态可能还没稳定，立即判定 resumable 会误判 → 走重新解析 → 重连。
        // 延迟 350ms 等引擎稳定再判定。上轮误改回立即判定导致重连回潮，此延迟是实测有效的修复，保留。
        window.decorView.postDelayed({
            if (!isFinishing && !isDestroyed) {
                vm.applyPlaybackEntry(
                    DetailPlaybackEntry.MusicReturn,
                    resumable = container.hasClaimedPlayback() && !container.ownsEngineContent() && container.isPlaybackActive(),
                )
            }
        }, 350)
    }

    override fun onPause() {
        // 自绘悬浮窗在播时不暂停（hostPause 内部 pipMode 判定也会跳过，这里双保险）
        if (!com.github.avbox.osc.player.PiPFloatManager.isShowing) {
            playContainer?.hostPause()
        }
        super.onPause()
    }

    override fun onStop() {
        // 自绘悬浮窗模式：Activity 进后台但小窗在播，绝不能杀引擎。
        // 系统 PiP 模式：区分过渡期与叉掉（原逻辑）。
        if (com.github.avbox.osc.player.PiPFloatManager.isShowing) {
            com.github.avbox.osc.util.DiagLog.i("PIP", "onStop: float showing, keep engine")
            super.onStop()
            return
        }
        val pip = playContainer?.uiState()?.pipMode == true
        val inPipMode = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && isInPictureInPictureMode
        val justEntered = SystemClock.elapsedRealtime() - pipEnterAtMs < PIP_ENTER_GRACE_MS
        if (pip && inPipMode && !justEntered) {
            com.github.avbox.osc.util.DiagLog.i("PIP", "pip closed via onStop: release engine (grace=${SystemClock.elapsedRealtime() - pipEnterAtMs}ms)")
            AppLog.i("echo-pip closed via onStop: stop playback")
            stopPlaybackForPipClosed()
            finish()
        }
        super.onStop()
    }

    /** 叉掉画中画：无条件释放引擎 + 清通知。幂等，扩大回前台不会走到这（pipMode 已置 false）。 */
    private fun stopPlaybackForPipClosed() {
        runCatching { com.github.avbox.osc.player.PlaybackService.releaseEngineNow() }
        runCatching { playContainer?.stopForExitFullscreen() }
        runCatching { com.github.avbox.osc.player.PlaybackNotification.clear(this) }
    }

    override fun onDestroy() {
        // 悬浮小窗兜底清理：播放页销毁时移除悬浮窗（引擎释放由下方 pipMode 逻辑覆盖）
        if (com.github.avbox.osc.player.PiPFloatManager.isShowing) {
            com.github.avbox.osc.player.PiPFloatManager.hide { }
            com.github.avbox.osc.util.DiagLog.i("PIP", "float removed on destroy")
        }
        // 叉掉画中画兜底：正常扩大回前台不会销毁 Activity（onPictureInPictureModeChanged(false)
        // 已把 pipMode 置 false），只有叉掉 PiP 才会带着 pipMode=true 走到 onDestroy。
        // 无条件 releaseEngineNow() 直接释放真正的播放器内核，杜绝后台出声。
        if (playContainer?.uiState()?.pipMode == true) {
            com.github.avbox.osc.util.DiagLog.i("PIP", "pip closed via onDestroy: release engine")
            AppLog.i("echo-pip closed via onDestroy: stop playback")
            stopPlaybackForPipClosed()
        }
        // 关闭播放页时清掉 PiP/播放通知，避免通知残留
        runCatching { com.github.avbox.osc.player.PlaybackNotification.clear(this) }
        playContainer?.cancelCastWait()
        releasePlayContainer()
        vm.destroyEngine()
        super.onDestroy()
    }
    // companion object 已合并
}

/** home→PiP 过渡期宽限：此窗口内的 onStop 视为进入过渡，不杀引擎。 */
private const val PIP_ENTER_GRACE_MS = 2000L
