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
        onFailed: ((View) -> Unit)? = null,
    ): Boolean {
        if (floatView != null) return true
        this.listener = listener
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
            ?: return false
        windowManager = wm

        // 先把渲染视图摘出挂进悬浮窗视图（surface 不销毁，画面继续），
        // 但暂不 addView——等屏幕旋转稳定后再按真实尺寸建窗（见 showWhenStable）。
        val view = FloatWindowView(context, this)
        (hostView.parent as? ViewGroup)?.removeView(hostView)
        view.setRenderView(hostView)
        floatView = view
        pendingHostView = hostView
        showWhenStable(context, wm, view, videoW, videoH, onFailed)
        return true
    }

    private var pendingHostView: View? = null
    private var stableCheckRunnable: Runnable? = null

    /**
     * 等屏幕方向稳定再建窗：横屏 home 时桌面要转回竖屏，onUserLeaveHint 时刻
     * displayMetrics 还是横屏旧值。轮询比较相邻两次读数，连续一致即认为旋转完成，
     * 按当时真实尺寸建窗 + 播放入场动画（动画期间完成首帧加载）。
     * 竖屏 home 不旋转，首次检查即稳定，几乎无延迟。
     */
    private fun showWhenStable(
        context: Context,
        wm: WindowManager,
        view: FloatWindowView,
        videoW: Int,
        videoH: Int,
        onFailed: ((View) -> Unit)?,
    ) {
        val handler = android.os.Handler(android.os.Looper.getMainLooper())
        // 关键：不能只等 displayMetrics「稳定」——横屏 home 时 Activity 已 onStop，
        // 它的 displayMetrics 冻结在横屏值(2448x1080)永远不变，轮询会误判「已稳定」
        // 而拿旧值建窗（日志实锤 screen=2448x1080）。必须等系统侧真实旋转完成：
        // DisplayManager.getDisplay(DEFAULT_DISPLAY).rotation 跟窗口系统走，不冻结。
        // 目标方向 = 桌面方向。home 后桌面是竖屏（华硕桌面锁竖屏），等 rotation 回到
        // 竖屏(0/180)再建窗；若桌面本身横屏（平板/横屏桌面）则等 metrics 与 rotation 一致。
        val dmr = context.applicationContext.getSystemService(Context.DISPLAY_SERVICE)
            as? android.hardware.display.DisplayManager
        // home 时刻的系统 rotation 与方向。横屏 home 时桌面要转竖屏，但旋转有延迟——
        // 此刻 rotation 可能还没变。等它「离开横屏」再建窗；竖屏 home 不旋转立即出。
        val startRot = dmr?.getDisplay(android.view.Display.DEFAULT_DISPLAY)?.rotation ?: 0
        val startLandscape = startRot == android.view.Surface.ROTATION_90 || startRot == android.view.Surface.ROTATION_270
        var tries = 0
        val check = object : Runnable {
            override fun run() {
                if (floatView !== view) return
                tries++
                val rot = dmr?.getDisplay(android.view.Display.DEFAULT_DISPLAY)?.rotation ?: 0
                val rotLandscape = rot == android.view.Surface.ROTATION_90 || rot == android.view.Surface.ROTATION_270
                // 就绪：当前方向已不是 home 时的横屏（旋转完成），或 home 时本就竖屏，或兜底
                val ready = !rotLandscape || !startLandscape || tries >= 30
                if (ready) {
                    val dm = context.resources.displayMetrics
                    val longSide = maxOf(dm.widthPixels, dm.heightPixels)
                    val shortSide = minOf(dm.widthPixels, dm.heightPixels)
                    val realW = if (rotLandscape) longSide else shortSide
                    val realH = if (rotLandscape) shortSide else longSide
                    DiagLog.i("PIP", "float stable rot=$rot startLandscape=$startLandscape tries=$tries -> ${realW}x$realH")
                    buildWindow(context, wm, view, videoW, videoH, realW, realH, onFailed)
                } else {
                    handler.postDelayed(this, 40L)
                }
            }
        }
        handler.postDelayed(check, 40L)
    }

    private fun buildWindow(
        context: Context,
        wm: WindowManager,
        view: FloatWindowView,
        videoW: Int,
        videoH: Int,
        screenW: Int,
        screenH: Int,
        onFailed: ((View) -> Unit)?,
    ) {
        if (floatView !== view) return
        // 窗口宽基于屏幕短边（横竖屏小窗一样大），高按视频真实比例。
        val shortSide = minOf(screenW, screenH)
        val w = (shortSide * 0.62f).toInt()
        val ratio = if (videoW > 0 && videoH > 0) videoH.toFloat() / videoW else 9f / 16f
        val minH = (w * 0.4f).toInt()
        val maxH = maxOf((screenH * 0.5f).toInt(), minH)
        val h = (w * ratio).roundToInt().coerceIn(minH, maxH)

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
            x = ((screenW - w) / 2)
            y = ((screenH * 0.62f) - h / 2f).roundToInt()
        }
        layoutParams = params
        try {
            wm.addView(view, params)
        } catch (t: Throwable) {
            AppLog.e("PiPFloat", t)
            DiagLog.e("PIP", "float denied: ${t.message}")
            // 建窗失败：把渲染视图还回宿主（否则画面丢失）
            val hv = pendingHostView
            floatView = null
            pendingHostView = null
            if (hv != null) {
                view.detachRenderView()
                onFailed?.invoke(hv)
            }
            return
        }
        pendingHostView = null
        view.playEnterAnimation()
        DiagLog.i("PIP", "float shown ${w}x$h screen=${screenW}x$screenH video=${videoW}x$videoH")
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
     * 带过渡动画的收起：小窗放大淡出 → 动画结束摘出渲染视图回调宿主挂回。
     * 用于"扩大回播放页"，画面连续无生硬跳变。
     */
    fun hideWithExpandAnimation(onDetached: (View) -> Unit) {
        val view = floatView ?: return
        view.playExpandAnimation {
            hide(onDetached)
        }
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
        // 拖动边界用系统级 Display 的实时尺寸（DisplayManager.getDisplay，不依赖
        // Activity context——home 后 Activity displayMetrics/display 都可能冻结在横屏值）。
        private val liveScreen: android.graphics.Point
            get() {
                val dmr = context.applicationContext.getSystemService(Context.DISPLAY_SERVICE)
                    as? android.hardware.display.DisplayManager
                val d = dmr?.getDisplay(android.view.Display.DEFAULT_DISPLAY)
                if (d != null) {
                    val m = android.util.DisplayMetrics()
                    @Suppress("DEPRECATION")
                    d.getRealMetrics(m)
                    if (m.widthPixels > 0 && m.heightPixels > 0) {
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
            // 入场动画放慢：home 后屏幕旋转/首帧加载在动画期间完成，
            // 用户看到小窗时画面已就绪，无割裂。
            alpha = 0f
            scaleX = 0.8f
            scaleY = 0.8f
            animate()
                .alpha(1f)
                .scaleX(1f)
                .scaleY(1f)
                .setDuration(420L)
                .setInterpolator(android.view.animation.DecelerateInterpolator(1.5f))
                .setListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: Animator) {
                        DiagLog.i("PIP", "float enter animation done")
                    }
                })
                .start()
        }

        /**
         * 扩大回播放页的过渡动画：小窗放大+淡出到屏幕中央，
         * 动画结束回调宿主挂回渲染视图（画面连续，无生硬跳变）。
         */
        fun playExpandAnimation(onEnd: () -> Unit) {
            val dm = resources.displayMetrics
            // 目标：放大到接近全屏宽（保持比例），居中
            val targetScale = (dm.widthPixels * 0.96f) / width.coerceAtLeast(1)
            animate()
                .scaleX(targetScale)
                .scaleY(targetScale)
                .alpha(0f)
                .setDuration(300L)
                .setInterpolator(android.view.animation.AccelerateInterpolator(1.2f))
                .setListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: Animator) {
                        onEnd()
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
