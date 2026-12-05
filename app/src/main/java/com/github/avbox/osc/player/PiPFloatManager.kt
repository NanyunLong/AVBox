package com.github.avbox.osc.player

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.PixelFormat
import android.os.Build
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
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

    /**
     * 显示悬浮窗。[hostView] = 播放页 renderView（将被 reparent 进悬浮窗）。
     * 失败返回 false（无权限等），宿主需保持原状。
     */
    fun show(context: Context, hostView: View, listener: OnPiPActionListener): Boolean {
        if (floatView != null) return true
        this.listener = listener
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
            ?: return false
        windowManager = wm

        val dm = context.resources.displayMetrics
        val w = (dm.widthPixels * 0.62f).toInt()
        val h = (w * 9f / 16f).roundToInt()

        val params = WindowManager.LayoutParams().apply {
            type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            } else {
                @Suppress("DEPRECATION")
                WindowManager.LayoutParams.TYPE_SYSTEM_ALERT
            }
            flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
            format = PixelFormat.RGBA_8888
            gravity = Gravity.TOP or Gravity.START
            width = w
            height = h
            x = ((dm.widthPixels - w) / 2)
            y = ((dm.heightPixels * 0.62f) - h / 2f).roundToInt()
        }
        layoutParams = params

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
        DiagLog.i("PIP", "float shown")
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
     * 悬浮窗视图：内嵌圆角卡片 + 渲染槽 + 手动手势（拖动/单击控件/双击暂停/双指缩放）。
     */
    @SuppressLint("ClickableViewAccessibility")
    class FloatWindowView(context: Context, private val manager: PiPFloatManager) :
        ViewGroup(context) {

        private val density = resources.displayMetrics.density
        private val shadowMargin = (2f * density).toInt() // 阴影边距

        // 渲染槽：renderView reparent 进这里
        private val renderSlot = FrameLayout3(context)

        private val closeBtn: android.widget.TextView

        private var renderView: View? = null

        val maxX: Int get() = (resources.displayMetrics.widthPixels - measuredWidth).coerceAtLeast(0)
        val maxY: Int get() = (resources.displayMetrics.heightPixels - measuredHeight).coerceAtLeast(0)

        private val touchSlop = android.view.ViewConfiguration.get(context).scaledTouchSlop

        init {
            setBackgroundColor(android.graphics.Color.TRANSPARENT)
            addView(renderSlot, generateDefaultLayoutParams())
            // 右上角关闭按钮
            closeBtn = android.widget.TextView(context).apply {
                text = "×"
                textSize = 16f
                setTextColor(android.graphics.Color.WHITE)
                gravity = Gravity.CENTER
                setBackgroundColor(android.graphics.Color.argb(0x88, 0x00, 0x00, 0x00))
                val pad = (4 * density).toInt()
                setPadding(pad, pad, pad, pad)
            }
            addView(closeBtn, android.widget.FrameLayout.LayoutParams(
                android.widget.FrameLayout.LayoutParams.WRAP_CONTENT,
                android.widget.FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.END
            ))
            closeBtn.setOnClickListener {
                manager.listener?.onClose()
            }
        }

        fun setRenderView(view: View) {
            renderView = view
            renderSlot.addView(
                view,
                android.widget.FrameLayout.LayoutParams(
                    android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                    android.widget.FrameLayout.LayoutParams.MATCH_PARENT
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
            renderSlot.layout(shadowMargin, shadowMargin, w - shadowMargin, h - shadowMargin)
            closeBtn.measure(
                android.view.View.MeasureSpec.UNSPECIFIED,
                android.view.View.MeasureSpec.UNSPECIFIED
            )
            val cbW = closeBtn.measuredWidth
            val cbH = closeBtn.measuredHeight
            closeBtn.layout(w - cbW - shadowMargin, shadowMargin, w - shadowMargin, shadowMargin + cbH)
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            handleGesture(event)
            return true
        }

        // ============ 手动手势（无 GestureDetector 干扰） ============

        private var downRawX = 0f
        private var downRawY = 0f
        private var moved = false
        private var lastTapMs = 0L
        private var initDist = 0f
        private var initWidth = 0

        private fun handleGesture(event: MotionEvent) {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    if (event.pointerCount >= 2) {
                        initDist = pointerDistance(event)
                        initWidth = layoutParamsCopy()?.width ?: 0
                    } else {
                        downRawX = event.rawX
                        downRawY = event.rawY
                        moved = false
                    }
                }

                MotionEvent.ACTION_MOVE -> {
                    if (event.pointerCount >= 2) {
                        if (initDist > 0f && initWidth > 0) {
                            val scale = pointerDistance(event) / initDist
                            val newW = (initWidth * scale).roundToInt().coerceIn(160, 1080)
                            val newH = (newW * 9f / 16f).roundToInt()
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
                        val now = event.eventTime
                        if (now - lastTapMs < 300L) {
                            manager.listener?.onPauseToggle()
                            lastTapMs = 0L
                        } else {
                            lastTapMs = now
                            manager.listener?.onExpand()
                        }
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

    // 简单 FrameLayout 别名（避免直接依赖）
    private class FrameLayout3(context: Context) : android.widget.FrameLayout(context)
}

interface OnPiPActionListener {
    fun onPauseToggle()
    fun onExpand()
    fun onClose()
}
