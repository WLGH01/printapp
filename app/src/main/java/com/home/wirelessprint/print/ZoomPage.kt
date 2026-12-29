package com.home.wirelessprint.print

import android.content.Context
import android.graphics.*
import android.view.*
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.AppCompatImageView
import com.google.android.material.dialog.MaterialAlertDialogBuilder

fun AppCompatActivity.inspectPage(page: Bitmap, filter: ColorFilter?) {
    val image = ZoomPage(this, page).apply {
        colorFilter = filter
        contentDescription = "双指缩放，双击放大或还原"
    }
    MaterialAlertDialogBuilder(this)
        .setView(image)
        .setNeutralButton("还原") { _, _ -> }
        .setPositiveButton("关闭", null)
        .show().getButton(-3).setOnClickListener { image.reset() }
}

private class ZoomPage(context: Context, private val page: Bitmap) : AppCompatImageView(context) {
    private val transform = Matrix()
    private var zoom = 1f

    init {
        setImageBitmap(page)
        scaleType = ScaleType.MATRIX
        setBackgroundColor(Color.rgb(226, 235, 242))
        minimumHeight = (resources.displayMetrics.heightPixels * 0.68f).toInt()
    }

    override fun onSizeChanged(w: Int, h: Int, oldW: Int, oldH: Int) {
        super.onSizeChanged(w, h, oldW, oldH)
        reset()
    }

    fun reset() {
        zoom = 1f
        transform.setRectToRect(RectF(drawable.bounds).takeUnless { it.isEmpty }
            ?: RectF(0f, 0f, drawable.intrinsicWidth.toFloat(), drawable.intrinsicHeight.toFloat()),
            RectF(0f, 0f, width.toFloat(), height.toFloat()), Matrix.ScaleToFit.CENTER)
        imageMatrix = transform
    }

    private fun adjust() {
        val box = RectF(0f, 0f, drawable.intrinsicWidth.toFloat(), drawable.intrinsicHeight.toFloat())
        transform.mapRect(box)
        fun offset(start: Float, end: Float, size: Int) = when {
            end - start <= size -> (size - end - start) / 2f
            start > 0 -> -start
            end < size -> size - end
            else -> 0f
        }
        transform.postTranslate(offset(box.left, box.right, width), offset(box.top, box.bottom, height))
        imageMatrix = transform
    }

    private fun scaleTo(target: Float, x: Float, y: Float) {
        val next = target.coerceIn(1f, 6f)
        transform.postScale(next / zoom, next / zoom, x, y)
        zoom = next
        adjust()
    }

    private val pinch = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(d: ScaleGestureDetector): Boolean {
            scaleTo(zoom * d.scaleFactor, d.focusX, d.focusY)
            return true
        }
    })
    private val gesture = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent) = true
        override fun onSingleTapConfirmed(e: MotionEvent) = performClick()
        override fun onDoubleTap(e: MotionEvent): Boolean {
            if (zoom > 1.05f) reset() else scaleTo(2.5f, e.x, e.y)
            return true
        }
        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
            if (!pinch.isInProgress) {
                transform.postTranslate(-dx, -dy)
                adjust()
            }
            return true
        }
    })

    override fun onTouchEvent(event: MotionEvent): Boolean {
        pinch.onTouchEvent(event)
        gesture.onTouchEvent(event)
        return true
    }

    override fun performClick() = super.performClick()
}
