package com.yanyu.remote

import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import kotlin.math.max

/**
 * 自定义播放进度条（1.4.12 播放器重做，替代系统默认 SeekBar / MediaController 灰色样式）：
 *  · 轨道 4dp 圆角（半透明白），缓冲段灰白，已播放段品牌紫渐变（#B3A7FF → #5B4BD7），thumb 14dp 白圆点 + 品牌色描边；
 *  · 触控高度 44dp（可拖动），拖动时回调 onScrubStart / onScrub(fraction) / onScrubEnd(fraction)；
 *  · 进度/缓冲用 0..1 比例（外部按 durationMs 换算），拖动中外部不应覆盖 progress。
 */
class PlayerSeekBar @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {
    interface Listener {
        fun onScrubStart()
        fun onScrub(fraction: Float)
        fun onScrubEnd(fraction: Float)
    }

    var listener: Listener? = null

    private var progress = 0f
    private var buffered = 0f
    private var scrubbing = false

    private val density = resources.displayMetrics.density
    private val trackH = 4f * density
    private val thumbR = 7f * density
    private val padH = 10f * density
    private val touchH = 44f * density

    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x40FFFFFF }
    private val bufferPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x66FFFFFF }
    private val progressPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val thumbPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFFFFFFF.toInt() }
    private val thumbRing = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2f * density
        color = 0xFF5B4BD7.toInt()
    }
    private val rect = RectF()

    private fun clamp01(v: Float): Float = if (v.isNaN()) 0f else v.coerceIn(0f, 1f)

    fun setProgressFraction(f: Float) {
        if (scrubbing) return
        val v = clamp01(f)
        if (v != progress) {
            progress = v
            invalidate()
        }
    }

    fun setBufferedFraction(f: Float) {
        val v = clamp01(f)
        if (v != buffered) {
            buffered = v
            invalidate()
        }
    }

    fun setProgressImmediate(f: Float) {
        progress = clamp01(f)
        invalidate()
    }

    fun isScrubbing(): Boolean = scrubbing

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val h = max(touchH.toInt(), suggestedMinimumHeight)
        setMeasuredDimension(w, resolveSize(h, heightMeasureSpec))
    }

    override fun onDraw(canvas: Canvas) {
        val cy = height / 2f
        val left = padH
        val right = width - padH
        val len = right - left
        if (len <= 1f) return
        // 轨道
        rect.set(left, cy - trackH / 2f, right, cy + trackH / 2f)
        canvas.drawRoundRect(rect, trackH / 2f, trackH / 2f, trackPaint)
        // 缓冲段
        val b = clamp01(buffered)
        if (b > 0f) {
            rect.right = left + len * b
            canvas.drawRoundRect(rect, trackH / 2f, trackH / 2f, bufferPaint)
        }
        // 已播放段：品牌紫渐变
        val p = clamp01(progress)
        if (p > 0f) {
            rect.right = left + len * p
            progressPaint.shader = LinearGradient(
                left, cy, left + len, cy,
                0xFFB3A7FF.toInt(), 0xFF5B4BD7.toInt(), Shader.TileMode.CLAMP
            )
            canvas.drawRoundRect(rect, trackH / 2f, trackH / 2f, progressPaint)
        }
        // thumb
        val tx = left + len * p
        val r = if (scrubbing) thumbR * 1.25f else thumbR
        canvas.drawCircle(tx, cy, r, thumbPaint)
        canvas.drawCircle(tx, cy, r, thumbRing)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val left = padH
        val len = (width - padH - left).coerceAtLeast(1f)
        fun frac(x: Float): Float = clamp01((x - left) / len)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                scrubbing = true
                progress = frac(event.x)
                listener?.onScrubStart()
                listener?.onScrub(progress)
                invalidate()
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (scrubbing) {
                    progress = frac(event.x)
                    listener?.onScrub(progress)
                    invalidate()
                }
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (scrubbing) {
                    scrubbing = false
                    progress = frac(event.x)
                    listener?.onScrubEnd(progress)
                    invalidate()
                }
                parent?.requestDisallowInterceptTouchEvent(false)
                return true
            }
        }
        return super.onTouchEvent(event)
    }
}
