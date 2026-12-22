package com.ahmed.hdrlutcamera

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.util.AttributeSet
import android.view.View

/** Rule-of-thirds grid drawn over the viewfinder. */
class GridOverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private val density = resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x99FFFFFF.toInt()
        strokeWidth = 1.5f * density
        style = Paint.Style.STROKE
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val thirdW = w / 3f
        val thirdH = h / 3f
        canvas.drawLine(thirdW, 0f, thirdW, h, paint)
        canvas.drawLine(2f * thirdW, 0f, 2f * thirdW, h, paint)
        canvas.drawLine(0f, thirdH, w, thirdH, paint)
        canvas.drawLine(0f, 2f * thirdH, w, 2f * thirdH, paint)
    }
}
