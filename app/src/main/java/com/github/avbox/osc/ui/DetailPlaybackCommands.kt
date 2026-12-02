package com.github.avbox.osc.ui

sealed interface PlaybackCommand {

    data object StopForContentSwitch : PlaybackCommand

    data class StopForSourceSwitch(val tip: String) : PlaybackCommand

    data object ClearSourceSwitchTip : PlaybackCommand

    data class SetEpisodeSheetOpen(val open: Boolean) : PlaybackCommand

    data class SelectQuality(val position: Int) : PlaybackCommand
}

data class DetailPlaybackFacts(
    val landscape: Boolean,
)

internal object DetailPlaybackCommands {

    fun exitFullScreenState(facts: DetailPlaybackFacts): Pair<Boolean, Boolean> = false to facts.landscape
}

internal object DetailFullScreenFrame {

    fun fullBox(rotating: Boolean, fullScreen: Boolean, landscapeNow: Boolean): Boolean =
        if (rotating) landscapeNow else fullScreen

    /**
     * 播放器是否处于全屏。
     * 原实现在竖屏时返回 !fullScreen，导致竖屏全屏被当成详情页小窗，
     * 控件点不出来、亮度/音量/倍速/快进退手势全部失效。
     */
    fun playerFullScreen(rotating: Boolean, fullScreen: Boolean, landscapeNow: Boolean): Boolean =
        if (rotating) fullScreen else fullScreen
}

internal data class DetailFullScreenSlideState(
    val fullScreen: Boolean = false,
    val entering: Boolean = false,
    val exiting: Boolean = false,
)

internal object DetailFullScreenSlide {

    fun enter(state: DetailFullScreenSlideState): DetailFullScreenSlideState? =
        if (state.fullScreen || state.entering) null
        else state.copy(entering = true, exiting = false)

    fun exit(state: DetailFullScreenSlideState): DetailFullScreenSlideState? =
        if (state.exiting || (!state.fullScreen && !state.entering)) null
        else state.copy(fullScreen = false, entering = false, exiting = true)

    fun cancelEntry(state: DetailFullScreenSlideState): DetailFullScreenSlideState? =
        if (state.exiting || !state.entering) null
        else state.copy(entering = false, exiting = true)

    fun entryFinished(state: DetailFullScreenSlideState): DetailFullScreenSlideState? =
        if (!state.entering) null
        else state.copy(entering = false, fullScreen = !state.exiting)

    fun exitFinished(state: DetailFullScreenSlideState): DetailFullScreenSlideState =
        state.copy(exiting = false)
}
