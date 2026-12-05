package com.github.avbox.osc.player.host

interface TextureRenderHost {

    fun setOnSurfaceReadyListener(listener: Runnable?)

    fun setOutputSize(width: Int, height: Int)

    /** 重建输出面（尺寸/几何变化后必须换面，旧面延后一代 release）。 */
    fun refreshSurface(): Boolean
}
