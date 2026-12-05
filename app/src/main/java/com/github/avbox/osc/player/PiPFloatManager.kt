package com.github.avbox.osc.player

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.Outline
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewOutlineProvider
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import com.github.avbox.osc.R
import com.github.avbox.osc.util.AppLog
import com.github.avbox.osc.util.DiagLog
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * 悬浮小窗管理器：纯 View reparent 架构。
 *
 * 核心：悬浮窗显示时把播放页的 renderView 从 playerFrame 摘下挂进悬浮窗；
 * 返回播放页时反向挂回。全程不调 addDisplay / release / detachVideoSurface，
 * TextureView 的 onSurfaceTextureDestroyed 返回 false（surface 不销毁），
 * 播放器对 surface 的绑定不受 View 层级变化影响 —— 无黑屏、无重连。
 *
 * 交互：单击呼出/隐藏控件条（暂停/快退/快进/上集/下集/返回/关闭），
 * 拖动移动，双指缩放。出现时淡入+缩放动画。
 */
object PiPFloatManager {

    private var windowManager: WindowManager? = null
    private var floatView: FloatWindowView? = null
    private var layoutParams: WindowManager.LayoutParams? = null

    var listener: OnPiPActionListener? = null

    val isShowing: Boolean get() = floatView != null

    fun updatePosition(x: Int, y: Int) {
        val params = layoutParams ?: return
        val view = floatView ?: return
        params.x = x.coerceIn(0, view.maxX)
        params.y = y.coerceIn(0, view.maxY)
        windowManager?.updateViewLayout(view, params)
    }

    fun updateSize(width: Int, height: Int) {
        val params = layoutParams ?: return
        val view = floatView ?: return
        params.width = width.coerceAtLeast(1)
        params.height = height.coerceAtLeast(1)
        windowManager?.updateViewLayout(view, params)
    }

    fun layoutParamsCopy(): WindowManager.LayoutParams? = layoutParams

    /** 由宿主驱动暂停按钮图标。 */
    fun syncPauseIcon(isPaused: Boolean) {
        floatView?.syncPauseIcon(isPaused)
    }

    /**
     * 显示悬浮窗。[hostView] = 播放页 renderView（将被 reparent 进悬浮窗）。
     * [videoW]/[videoH] = 视频原始尺寸，用于按真实比例定窗口大小（画面自适应）。
     * 失败返回 false（无权限等），宿主需保持原状。
     */
    fun show(
        context: Context,
        hostView: View,
        videoW: Int,
        videoH: Int,
        listener: OnPiPActionListener,
    ): Boolean {
        if (floatView != null) return true
        this.listener = listener
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
            ?: return false
        windowManager = wm

        val dm = context.resources.displayMetrics
        // 窗口宽基于屏幕短边：横屏时 widthPixels 是长边(2448)，直接用会建出超宽大窗；
        // 短边(1080)横竖屏一致，小窗大小不随方向变。
        val shortSide = minOf(dm.widthPixels, dm.heightPixels)
        val w = (shortSide * 0.62f).toInt()
        // 按视频真实比例定高（竖屏视频也适配），未知时退回 16:9。
        // 上限保证 ≥ 下限：横屏时 heightPixels 小，直接 coerceIn 会空范围崩溃。
        val ratio = if (videoW > 0 && videoH > 0) videoH.toFloat() / videoW else 9f / 16f
        val minH = (w * 0.4f).toInt()
        val maxH = maxOf((dm.heightPixels * 0.5f).toInt(), minH)
        val h = (w * ratio).roundToInt().coerceIn(minH, maxH)

        // 初始位置用 Activity display 的实时尺寸（home 后 resources.displayMetrics
        // 可能冻结在横屏值，x/y 按错误方向算会超右缘/偏上半屏）。context 是 Activity
        // （visual context），.display 安全；拿不到时回退 dm。
        val posDm = android.util.DisplayMetrics()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            @Suppress("DEPRECATION")
            context.display?.getRealMetrics(posDm)
        }
        val posW = if (posDm.widthPixels > 0) posDm.widthPixels else dm.widthPixels
        val posH = if (posDm.heightPixels > 0) posDm.heightPixels else dm.heightPixels

        val params = WindowManager.LayoutParams().apply {
            type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            } else {
                @Suppress("DEPRECATION")
                WindowManager.LayoutParams.TYPE_SYSTEM_ALERT
            }
            flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
            format = PixelFormat.RGBA_8888
            gravity = Gravity.TOP or Gravity.START
            width = w
            height = h
            x = ((posW - w) / 2)
            y = ((posH * 0.62f) - h / 2f).roundToInt()
        }
        layoutParams = params
        DiagLog.i("PIP", "float size ${w}x$h dm=${dm.widthPixels}x${dm.heightPixels} pos=${posW}x$posH video=${videoW}x$videoH")

        val view = FloatWindowView(context, this)
        // reparent：从 playerFrame 摘下，挂进悬浮窗渲染槽
        (hostView.parent as? ViewGroup)?.removeView(hostView)
        view.setRenderView(hostView)
        floatView = view
        try {
            wm.addView(view, params)
        } catch (t: Throwable) {
            AppLog.e("PiPFloat", t)
            DiagLog.e("PIP", "float denied: ${t.message}")
            floatView = null
            return false
        }
        view.playEnterAnimation()
        DiagLog.i("PIP", "float shown ${w}x$h video=${videoW}x$videoH")
        return true
    }

    /** 关闭悬浮窗，[onDetached] 在渲染视图被摘出后回调（宿主负责挂回 playerFrame）。 */
    fun hide(onDetached: (View) -> Unit) {
        val view = floatView ?: return
        val host = view.detachRenderView()
        try {
            windowManager?.removeView(view)
        } catch (t: Throwable) {
            AppLog.e("PiPFloat", t)
        }
        floatView = null
        layoutParams = null
        DiagLog.i("PIP", "float hidden")
        host?.let(onDetached)
    }

    /**
     * 悬浮窗视图：大圆角卡片 + 渲染槽 + 控件条（单击呼出）+ 手动手势。
     */
    @SuppressLint("ClickableViewAccessibility")
    class FloatWindowView(context: Context, private val manager: PiPFloatManager) :
        ViewGroup(context) {

        private val density = resources.displayMetrics.density
        private fun dp(v: Float): Int = (v * density).toInt()
        private val cornerRadius = dp(18f).toFloat() // 大圆角
        private val shadowMargin = dp(3f)

        // 圆角卡片容器：渲染槽和控件都在它里面，整体圆角裁剪
        private val card = object : FrameLayout(context) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                super.onMeasure(widthMeasureSpec, heightMeasureSpec)
            }
        }.apply {
            clipToOutline = true
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setRoundRect(Rect(0, 0, view.width, view.height), cornerRadius)
                }
            }
            elevation = dp(4f).toFloat()
            background = GradientDrawable().apply {
                this.cornerRadius = this@FloatWindowView.cornerRadius
                setColor(Color.BLACK)
            }
        }

        // 渲染槽：renderView reparent 进这里
        private val renderSlot = FrameLayout(context)

        private var renderView: View? = null

        // ===== 控件条（单击呼出，再单击隐藏）=====
        private val controlsOverlay = FrameLayout(context).apply {
            visibility = GONE
            setBackgroundColor(Color.argb(0x66, 0, 0, 0)) // 半透明遮罩让按钮清晰
        }
        private val pauseBtn: ImageButton
        private val controlsBar: LinearLayout

        // 拖动边界用「视图所在窗口」的实时屏幕尺寸：view.context 是 Activity（visual context），
        // 其 display 跟窗口系统走；home 后 resources.displayMetrics 可能冻结在横屏配置
        // （heightPixels=1080 但桌面已竖屏 2448），导致 maxY 算小、只能上半屏拖。
        // 不用 Application context（非 visual，.display 会抛异常）。
        private val liveScreen: android.graphics.Point
            get() {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    val d = context.display
                    if (d != null) {
                        val m = android.util.DisplayMetrics()
                        @Suppress("DEPRECATION")
                        d.getRealMetrics(m)
                        return android.graphics.Point(m.widthPixels, m.heightPixels)
                    }
                }
                val dm = resources.displayMetrics
                return android.graphics.Point(dm.widthPixels, dm.heightPixels)
            }
        val maxX: Int get() = (liveScreen.x - measuredWidth).coerceAtLeast(0)
        val maxY: Int get() = (liveScreen.y - measuredHeight).coerceAtLeast(0)

        private val touchSlop = android.view.ViewConfiguration.get(context).scaledTouchSlop
        private val mainHandler = Handler(Looper.getMainLooper())
        private var hideControlsRunnable: Runnable? = null

        init {
            setBackgroundColor(Color.TRANSPARENT)
            addView(card, generateDefaultLayoutParams())
            card.addView(renderSlot, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            ))

            // 控件按钮工厂
            fun mk(icon: Int, sizeDp: Float, onClick: () -> Unit): ImageButton =
                ImageButton(context).apply {
                    setImageResource(icon)
                    setBackgroundColor(Color.TRANSPARENT)
                    scaleType = ImageView.ScaleType.FIT_CENTER
                    setColorFilter(Color.WHITE)
                    val pad = dp(6f)
                    setPadding(pad, pad, pad, pad)
                    layoutParams = LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp)).apply {
                        marginEnd = dp(6f)
                    }
                    setOnClickListener { onClick() }
                }

            pauseBtn = mk(R.drawable.player_ic_pause, 44f) { manager.listener?.onPauseToggle() }
            // 中央行：上集 / 播放暂停 / 下集，与快退快进同一水平（底部偏上）
            controlsBar = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
                addView(mk(R.drawable.player_ic_prev, 36f) { manager.listener?.onPrevEpisode() })
                addView(pauseBtn)
                addView(mk(R.drawable.player_ic_next, 36f) { manager.listener?.onNextEpisode() })
            }
            controlsOverlay.addView(controlsBar, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            ).apply { bottomMargin = dp(2f) })
            // 快退/快进：左下 / 右下角
            val rewindBtn = mk(R.drawable.player_ic_replay_10, 26f) { manager.listener?.onSeek(-10) }
            val forwardBtn = mk(R.drawable.player_ic_forward_10, 26f) { manager.listener?.onSeek(10) }
            controlsOverlay.addView(rewindBtn, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.START
            ).apply { leftMargin = dp(8f); bottomMargin = dp(6f) })
            controlsOverlay.addView(forwardBtn, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.END
            ).apply { rightMargin = dp(8f); bottomMargin = dp(6f) })
            // 放大（返回播放页）：画面正中心
            val expandBtn = mk(R.drawable.ic_play_scale, 30f) { manager.listener?.onExpand() }
            controlsOverlay.addView(expandBtn, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
            ))
            // 退出（关闭）：右上角
            val closeBtn = mk(R.drawable.player_ic_close, 26f) { manager.listener?.onClose() }
            controlsOverlay.addView(closeBtn, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.END
            ).apply { topMargin = dp(4f); rightMargin = dp(6f) })
            // 点遮罩空白处 = 隐藏控件
            controlsOverlay.setOnClickListener { hideControls() }
            card.addView(controlsOverlay, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            ))
        }

        /** 出现动画：淡入 + 轻微放大，动画期间完成首帧加载，避免突兀。 */
        fun playEnterAnimation() {
            alpha = 0f
            scaleX = 0.85f
            scaleY = 0.85f
            animate()
                .alpha(1f)
                .scaleX(1f)
                .scaleY(1f)
                .setDuration(280L)
                .setInterpolator(android.view.animation.DecelerateInterpolator())
                .setListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: Animator) {
                        DiagLog.i("PIP", "float enter animation done")
                    }
                })
                .start()
        }

        fun setRenderView(view: View) {
            renderView = view
            // 画面自适应：MATCH_PARENT 让视图填满窗口（窗口已按视频比例定尺寸，无变形）。
            // 通过 kernel 接口改，不动 currentScaleType，挂回时自动恢复宿主配置。
            (view as? com.github.avbox.osc.player.host.PlayerRenderView)?.setScaleType(
                com.github.avbox.osc.player.host.RenderMeasure.SCALE_MATCH_PARENT
            )
            renderSlot.addView(
                view,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    Gravity.CENTER
                )
            )
            requestLayout()
            invalidate()
        }

        fun detachRenderView(): View? {
            val view = renderView ?: return null
            (view.parent as? ViewGroup)?.removeView(view)
            renderView = null
            return view
        }

        fun syncPauseIcon(isPaused: Boolean) {
            // 播放中显示暂停图标（点击可暂停），暂停时显示播放图标（点击可继续）
            pauseBtn.setImageResource(
                if (isPaused) R.drawable.player_ic_play else R.drawable.player_ic_pause
            )
        }

        private fun showControls() {
            // 每次呼出都按真实播放状态刷新图标（避免暂停/继续后图标不同步）
            manager.listener?.let { l ->
                if (l is com.github.avbox.osc.player.PiPStateProvider) {
                    syncPauseIcon(!l.isFloatPlaying())
                }
            }
            controlsOverlay.visibility = VISIBLE
            controlsOverlay.alpha = 0f
            controlsOverlay.animate().alpha(1f).setDuration(150L).start()
            hideControlsRunnable?.let { mainHandler.removeCallbacks(it) }
            hideControlsRunnable = Runnable { hideControls() }
            mainHandler.postDelayed(hideControlsRunnable!!, 4000L)
            DiagLog.i("PIP", "float controls shown")
        }

        private fun hideControls() {
            hideControlsRunnable?.let { mainHandler.removeCallbacks(it) }
            controlsOverlay.animate()
                .alpha(0f)
                .setDuration(150L)
                .withEndAction { controlsOverlay.visibility = GONE }
                .start()
        }

        val controlsVisible: Boolean get() = controlsOverlay.visibility == VISIBLE

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            measureChildren(widthMeasureSpec, heightMeasureSpec)
            setMeasuredDimension(
                getDefaultSize(suggestedMinimumWidth, widthMeasureSpec),
                getDefaultSize(suggestedMinimumHeight, heightMeasureSpec)
            )
        }

        override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
            val w = r - l
            val h = b - t
            card.layout(shadowMargin, shadowMargin, w - shadowMargin, h - shadowMargin)
        }

        override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
            // 只拦截双指（缩放）；单指永远交给子视图（按钮/遮罩），否则控件全失效
            return ev.pointerCount >= 2
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            handleGesture(event)
            return true
        }

        // ============ 手动手势 ============

        private var downRawX = 0f
        private var downRawY = 0f
        private var moved = false
        private var initDist = 0f
        private var initWidth = 0
        private var initHeight = 0

        private fun handleGesture(event: MotionEvent) {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    if (event.pointerCount >= 2) {
                        initDist = pointerDistance(event)
                        initWidth = layoutParamsCopy()?.width ?: 0
                        initHeight = layoutParamsCopy()?.height ?: 0
                    } else {
                        downRawX = event.rawX
                        downRawY = event.rawY
                        moved = false
                    }
                }

                MotionEvent.ACTION_POINTER_DOWN -> {
                    // 第二指落下：初始化缩放基准（ACTION_DOWN 时只有单指，不会进双指分支）
                    if (event.pointerCount >= 2) {
                        initDist = pointerDistance(event)
                        initWidth = layoutParamsCopy()?.width ?: 0
                        initHeight = layoutParamsCopy()?.height ?: 0
                        moved = true // 防止缩放结束抬手误判单击
                    }
                }

                MotionEvent.ACTION_MOVE -> {
                    if (event.pointerCount >= 2) {
                        if (initDist > 0f && initWidth > 0) {
                            val scale = pointerDistance(event) / initDist
                            val newW = (initWidth * scale).roundToInt().coerceIn(160, 1080)
                            // 保持当前宽高比缩放（不再强制 16:9）
                            val ratio = if (initHeight > 0) initHeight.toFloat() / initWidth else 9f / 16f
                            val newH = (newW * ratio).roundToInt()
                            manager.updateSize(newW, newH)
                        }
                    } else {
                        val dx = event.rawX - downRawX
                        val dy = event.rawY - downRawY
                        if (!moved && (abs(dx) > touchSlop || abs(dy) > touchSlop)) moved = true
                        if (moved) {
                            val params = manager.layoutParamsCopy() ?: return
                            manager.updatePosition(params.x + dx.roundToInt(), params.y + dy.roundToInt())
                            downRawX = event.rawX
                            downRawY = event.rawY
                        }
                    }
                }

                MotionEvent.ACTION_UP -> {
                    if (!moved) {
                        // 单击：呼出/隐藏控件（不再直接扩大）
                        if (controlsVisible) hideControls() else showControls()
                    }
                    moved = false
                    initDist = 0f
                }

                MotionEvent.ACTION_CANCEL -> {
                    moved = false
                    initDist = 0f
                }
            }
        }

        private fun pointerDistance(e: MotionEvent): Float {
            val dx = e.getX(0) - e.getX(1)
            val dy = e.getY(0) - e.getY(1)
            return sqrt(dx * dx + dy * dy)
        }
    }
}

interface OnPiPActionListener {
    fun onPauseToggle()
    fun onSeek(seconds: Int)
    fun onPrevEpisode()
    fun onNextEpisode()
    fun onExpand()
    fun onClose()
}

/** 宿主可选实现：提供真实播放状态，供控件呼出时刷新暂停图标。 */
interface PiPStateProvider {
    fun isFloatPlaying(): Boolean
}
