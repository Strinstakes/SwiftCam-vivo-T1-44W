package com.swiftcam.vivo.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import kotlin.math.abs

/**
 * Lightweight Canvas overlay for:
 * - Animated tap-to-focus reticle + AE lock badge + vertical EV compensation bar
 * - Optional 3x3 rule-of-thirds grid aligned to the active preview bounds
 * - Optional horizon tilt level indicator
 */
class FocusOverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    var showGrid: Boolean = false
        set(value) {
            if (field != value) {
                field = value
                invalidate()
            }
        }

    var showHorizonLevel: Boolean = false
        set(value) {
            if (field != value) {
                field = value
                invalidate()
            }
        }

    private val previewBounds = RectF()
    private var hasPreviewBounds = false

    private var tiltDegrees: Float = 0f

    private var focusX = -1f
    private var focusY = -1f
    private var focusVisible = false
    private var focusLocked = false
    private var evProgress = 0.5f // 0..1 normalized EV slider position
    private var showEvBar = false

    private val density = resources.displayMetrics.density

    private val focusPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FFB300")
        style = Paint.Style.STROKE
        strokeWidth = 2f * density
    }

    private val evTrackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#77FFFFFF")
        strokeWidth = 2f * density
        strokeCap = Paint.Cap.ROUND
    }

    private val evFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FFB300")
        style = Paint.Style.FILL
    }

    private val gridPaint = Paint().apply {
        color = Color.parseColor("#44FFFFFF")
        strokeWidth = 1f * density
    }

    private val levelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#99FFFFFF")
        strokeWidth = 1.8f * density
        strokeCap = Paint.Cap.ROUND
    }

    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FFB300")
        textSize = 11f * density
        textAlign = Paint.Align.CENTER
    }

    private val hideRunnable = Runnable {
        if (!focusLocked) {
            focusVisible = false
            showEvBar = false
            invalidate()
        }
    }

    fun setPreviewBounds(left: Int, top: Int, right: Int, bottom: Int) {
        if (right <= left || bottom <= top) return
        val nl = left.toFloat()
        val nt = top.toFloat()
        val nr = right.toFloat()
        val nb = bottom.toFloat()
        if (!hasPreviewBounds ||
            previewBounds.left != nl ||
            previewBounds.top != nt ||
            previewBounds.right != nr ||
            previewBounds.bottom != nb
        ) {
            previewBounds.set(nl, nt, nr, nb)
            hasPreviewBounds = true
            invalidate()
        }
    }

    fun getNormalizedTap(x: Float, y: Float): Pair<Float, Float> {
        val left = if (hasPreviewBounds) previewBounds.left else 0f
        val top = if (hasPreviewBounds) previewBounds.top else 0f
        val w = (if (hasPreviewBounds) previewBounds.width() else width.toFloat()).coerceAtLeast(1f)
        val h = (if (hasPreviewBounds) previewBounds.height() else height.toFloat()).coerceAtLeast(1f)
        return ((x - left) / w).coerceIn(0f, 1f) to ((y - top) / h).coerceIn(0f, 1f)
    }

    fun showFocusAt(x: Float, y: Float, locked: Boolean, evNormalized: Float) {
        removeCallbacks(hideRunnable)
        focusX = x
        focusY = y
        focusVisible = true
        focusLocked = locked
        evProgress = evNormalized.coerceIn(0f, 1f)
        showEvBar = true
        invalidate()
        if (!locked) {
            postDelayed(hideRunnable, 3200L)
        }
    }

    fun updateEvNormalized(evNormalized: Float) {
        removeCallbacks(hideRunnable)
        evProgress = evNormalized.coerceIn(0f, 1f)
        showEvBar = true
        focusVisible = true
        invalidate()
        if (!focusLocked) {
            postDelayed(hideRunnable, 3200L)
        }
    }

    fun clearFocusIndicator() {
        removeCallbacks(hideRunnable)
        focusVisible = false
        focusLocked = false
        showEvBar = false
        invalidate()
    }

    fun updateHorizonTilt(degrees: Float) {
        if (!showHorizonLevel) return
        if (abs(degrees - tiltDegrees) > 0.35f) {
            tiltDegrees = degrees
            invalidate()
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()

        val gLeft = if (hasPreviewBounds) previewBounds.left else 0f
        val gTop = if (hasPreviewBounds) previewBounds.top else 0f
        val gRight = if (hasPreviewBounds) previewBounds.right else w
        val gBottom = if (hasPreviewBounds) previewBounds.bottom else h
        val gw = (gRight - gLeft).coerceAtLeast(0f)
        val gh = (gBottom - gTop).coerceAtLeast(0f)

        if (showGrid && gw > 0f && gh > 0f) {
            val thirdW = gw / 3f
            val thirdH = gh / 3f
            canvas.drawLine(gLeft + thirdW, gTop, gLeft + thirdW, gBottom, gridPaint)
            canvas.drawLine(gLeft + thirdW * 2f, gTop, gLeft + thirdW * 2f, gBottom, gridPaint)
            canvas.drawLine(gLeft, gTop + thirdH, gRight, gTop + thirdH, gridPaint)
            canvas.drawLine(gLeft, gTop + thirdH * 2f, gRight, gTop + thirdH * 2f, gridPaint)
        }

        if (showHorizonLevel && gw > 0f && gh > 0f) {
            val cx = gLeft + gw / 2f
            val cy = gTop + gh / 2f
            val isLevel = abs(tiltDegrees) < 1.2f || abs(abs(tiltDegrees) - 90f) < 1.2f
            levelPaint.color = if (isLevel) Color.parseColor("#FF34C759") else Color.parseColor("#99FFFFFF")
            canvas.save()
            canvas.rotate(-tiltDegrees, cx, cy)
            val halfLen = 28f * density
            canvas.drawLine(cx - halfLen, cy, cx + halfLen, cy, levelPaint)
            canvas.restore()
        }

        if (focusVisible && focusX >= 0f && focusY >= 0f) {
            val halfBox = 32f * density
            val left = (focusX - halfBox).coerceIn(8f * density, w - halfBox * 2 - 8f * density)
            val top = (focusY - halfBox).coerceIn(8f * density, h - halfBox * 2 - 8f * density)
            val right = left + halfBox * 2
            val bottom = top + halfBox * 2

            focusPaint.color = if (focusLocked) Color.parseColor("#FFB300") else Color.WHITE
            canvas.drawRect(left, top, right, bottom, focusPaint)

            if (focusLocked) {
                canvas.drawText("AE/AF", (left + right) / 2f, top - 6f * density, textPaint)
            }

            if (showEvBar) {
                val barX = if (right + 22f * density < w) right + 14f * density else left - 14f * density
                val barTop = top - 8f * density
                val barBottom = bottom + 8f * density
                canvas.drawLine(barX, barTop, barX, barBottom, evTrackPaint)
                val knobY = barBottom - evProgress * (barBottom - barTop)
                canvas.drawCircle(barX, knobY, 5.5f * density, evFillPaint)
            }
        }
    }
}
