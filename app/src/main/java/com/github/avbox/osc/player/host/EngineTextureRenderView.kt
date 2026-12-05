package com.github.avbox.osc.player.host

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.SurfaceTexture
import android.view.Surface
import android.view.TextureView
import android.view.View
import com.github.avbox.osc.player.core.KernelPlayer
import com.github.avbox.osc.util.AppLog

@SuppressLint("ViewConstructor")
class EngineTextureRenderView(
    context: Context,
) : TextureView(context), PlayerRenderView, TextureView.SurfaceTextureListener, TextureRenderHost {

    private var mediaPlayer: KernelPlayer? = null

    private var texture: SurfaceTexture? = null

    private var surface: Surface? = null

    private var retiredSurface: Surface? = null

    private var surfaceReadyListener: Runnable? = null

    private var outputWidth = 0

    private var outputHeight = 0

    private var scaleType = RenderMeasure.SCALE_DEFAULT

    private var videoWidth = 0

    private var videoHeight = 0

    private var videoRotationDegree = 0

    init {
        surfaceTextureListener = this
        AppLog.i("echo-render-view: create TextureView")
    }

    override fun setOnSurfaceReadyListener(listener: Runnable?) {
        surfaceReadyListener = listener
    }

    override fun setOutputSize(width: Int, height: Int) {
        if (width <= 0 || height <= 0) return
        if (width == outputWidth && height == outputHeight) return
        outputWidth = width
        outputHeight = height
        applyOutputBufferSize()
        refreshSurface()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        applyOutputBufferSize()
    }

    private fun applyOutputBufferSize() {
        val surfaceTexture = texture ?: return
        if (outputWidth <= 0 || outputHeight <= 0) return
        surfaceTexture.setDefaultBufferSize(outputWidth, outputHeight)
        com.github.avbox.osc.util.DiagLog.i("KERNEL", "bufferSize ${outputWidth}x$outputHeight view=${width}x$height")
    }

    override fun refreshSurface(): Boolean {
        val surfaceTexture = texture ?: return false
        val player = mediaPlayer ?: return false
        releaseRetiredSurface()
        retiredSurface = surface
        val newSurface = Surface(surfaceTexture)
        surface = newSurface
        player.setSurface(newSurface)
        notifySurfaceReady()
        return true
    }

    private fun releaseRetiredSurface() {
        retiredSurface?.release()
        retiredSurface = null
    }

    override fun attachToPlayer(player: KernelPlayer) {
        mediaPlayer = player
        val current = surface
        if (current != null) {
            player.setSurface(current)
            notifySurfaceReady()
        }
    }

    override fun setVideoSize(videoWidth: Int, videoHeight: Int) {
        if (videoWidth > 0 && videoHeight > 0) {
            this.videoWidth = videoWidth
            this.videoHeight = videoHeight
            requestLayout()
        }
    }

    override fun setVideoRotation(degree: Int) {
        videoRotationDegree = degree
        rotation = degree.toFloat()
    }

    override fun setScaleType(scaleType: Int) {
        this.scaleType = scaleType
        requestLayout()
    }

    override fun getView(): View = this

    override fun doScreenShot(): Bitmap? = bitmap

    override fun release() {
        mediaPlayer?.detachVideoSurface()
        mediaPlayer = null
        releaseRetiredSurface()
        surface?.release()
        surface = null
        texture?.release()
        texture = null
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val measured = RenderMeasure.measure(
            widthMeasureSpec,
            heightMeasureSpec,
            View.MeasureSpec.getSize(widthMeasureSpec),
            View.MeasureSpec.getSize(heightMeasureSpec),
            scaleType,
            videoWidth,
            videoHeight,
            videoRotationDegree,
        )
        setMeasuredDimension(measured[0], measured[1])
    }

    override fun onSurfaceTextureAvailable(surfaceTexture: SurfaceTexture, width: Int, height: Int) {
        val existing = texture
        if (existing != null) {
            setSurfaceTexture(existing)
            // 复用旧 texture 时也要重设 buffer 尺寸：reparent 后 TextureView 建层
            // 会把 defaultBufferSize 改成新视图尺寸，不重设就按错误尺寸渲染（裁切）
            applyOutputBufferSize()
            refreshSurface()
            return
        }
        texture = surfaceTexture
        surface = Surface(surfaceTexture)
        applyOutputBufferSize()
        val player = mediaPlayer
        if (player != null) {
            player.setSurface(surface)
            notifySurfaceReady()
        }
    }

    private fun notifySurfaceReady() {
        surfaceReadyListener?.run()
    }

    override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {
        // 视图尺寸变化（reparent/缩放）后重设 buffer 为视频原生尺寸，
        // 否则 TextureView 按视图尺寸渲染 → 画面裁切
        applyOutputBufferSize()
    }

    override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean = false

    override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {
        // 兜底：TextureView 可能在建层/布局后异步把 defaultBufferSize 改回视图尺寸，
        // 导致解码帧（视频原生尺寸）塞进小 buffer 只显示左上角 → 画面裁切。
        // 每帧检查，发现被改回就重设（setDefaultBufferSize 幂等，开销极小）。
        if (outputWidth > 0 && outputHeight > 0 && surface === texture) {
            surface.setDefaultBufferSize(outputWidth, outputHeight)
        }
    }
}
