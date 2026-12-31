package com.yanyu.remote

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.Choreographer
import android.view.View

/**
 * 1.5.38：自绘旋转 Loading（不依赖系统 ProgressBar / animator scale / 主题 indeterminate）。
 * Choreographer 驱动，每帧递增角度绘制弧线；showBuffering 时 start，隐藏时 stop。
 */
class LoadingView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 4f * resources.displayMetrics.density
        strokeCap = Paint.Cap.ROUND
        color = Color.parseColor("#FFB3A7FF")
    }
    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 4f * resources.displayMetrics.density
        color = 0x33FFFFFF
    }
    private val tailPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 4f * resources.displayMetrics.density
        strokeCap = Paint.Cap.ROUND
        color = Color.parseColor("#FFB3A7FF")
        alpha = 120
    }
    private val rect = RectF()
    private var angle = 0f
    private var running = false
    private val frameCb: Choreographer.FrameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!running) return
            angle = (angle + 7f) % 360f
            invalidate()
            try {
                Choreographer.getInstance().postFrameCallback(this)
            } catch (_: Exception) {
            }
        }
    }

    fun setRunning(on: Boolean) {
        if (running == on) return
        running = on
        if (on) {
            try {
                Choreographer.getInstance().postFrameCallback(frameCb)
            } catch (_: Exception) {
            }
        }
        invalidate()
    }

    fun isRunning(): Boolean = running

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        val r = (minOf(w, h) - paint.strokeWidth) / 2f
        val cx = w / 2f
        val cy = h / 2f
        rect.set(cx - r, cy - r, cx + r, cy + r)
        canvas.drawArc(rect, 0f, 360f, false, trackPaint)
        // 旋转弧线：每帧画不同起止角（110° 亮弧 + 50° 淡尾）
        canvas.drawArc(rect, angle, 110f, false, paint)
        canvas.drawArc(rect, angle + 110f, 50f, false, tailPaint)
    }

    override fun onDetachedFromWindow() {
        running = false
        super.onDetachedFromWindow()
    }
}
