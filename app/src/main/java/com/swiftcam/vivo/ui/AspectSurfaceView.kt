package com.swiftcam.vivo.ui

import android.content.Context
import android.util.AttributeSet
import android.view.SurfaceView
import kotlin.math.roundToInt

/**
 * Zero-copy hardware overlay SurfaceView sized cleanly to the exact sensor aspect ratio
 * without stretching or GPU double-compositing.
 */
class AspectSurfaceView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : SurfaceView(context, attrs) {

    private var ratioWidth = 3
    private var ratioHeight = 4

    fun setAspectRatio(width: Int, height: Int) {
        if (width <= 0 || height <= 0) return
        if (ratioWidth == width && ratioHeight == height) return
        ratioWidth = width
        ratioHeight = height
        requestLayout()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        val height = MeasureSpec.getSize(heightMeasureSpec)
        if (ratioWidth == 0 || ratioHeight == 0 || width == 0 || height == 0) {
            setMeasuredDimension(width, height)
            return
        }
        val targetHeight = (width.toFloat() * ratioHeight / ratioWidth).roundToInt()
        if (targetHeight <= height) {
            setMeasuredDimension(width, targetHeight)
        } else {
            val targetWidth = (height.toFloat() * ratioWidth / ratioHeight).roundToInt()
            setMeasuredDimension(targetWidth, height)
        }
    }
}
