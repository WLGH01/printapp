package com.home.wirelessprint.scan

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PointF
import android.graphics.RectF
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import kotlin.math.hypot
import kotlin.math.min

/**
 * 可拖拽四点透视裁切预览控件：
 * 支持展示扫描图片，并在裁切模式下拖动 4 个角点贴合纸张四边。
 */
class CropOverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private var bitmap: Bitmap? = null
    private val imageRect = RectF()
    private val drawMatrix = Matrix()
    private val density = resources.displayMetrics.density

    // 归一化四点坐标（左上、右上、右下、左下）
    private fun fullFrame() = listOf(PointF(0f, 0f), PointF(1f, 0f), PointF(1f, 1f), PointF(0f, 1f))
    private val corners = fullFrame()

    var cropOverlayVisible: Boolean = true
        set(value) {
            field = value
            invalidate()
        }

    private var activeCornerIndex = -1

    private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val scrimPaint = Paint().apply {
        color = Color.parseColor("#66000000")
        style = Paint.Style.FILL
    }
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#3B82F6")
        style = Paint.Style.STROKE
        strokeWidth = 2f * density
    }
    private val handleFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.FILL
    }
    private val handleStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#2563EB")
        style = Paint.Style.STROKE
        strokeWidth = 3f * density
    }

    fun setImageBitmap(bmp: Bitmap?, resetCorners: Boolean = false) {
        bitmap = bmp
        if (resetCorners) {
            resetCropCorners()
        }
        computeImageRect()
        invalidate()
    }

    fun resetCropCorners() = setCropCorners(fullFrame())

    fun setCropCorners(points: List<PointF>) {
        require(validCrop(points))
        corners.forEachIndexed { i, corner -> corner.set(points[i]) }
        invalidate()
    }

    fun getNormalizedCorners(): List<PointF> = corners.map { PointF(it.x, it.y) }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        computeImageRect()
    }

    private fun computeImageRect() {
        val bmp = bitmap ?: return
        if (width == 0 || height == 0) return

        val pad = 16f * density
        val availW = (width - pad * 2).coerceAtLeast(1f)
        val availH = (height - pad * 2).coerceAtLeast(1f)
        val scale = min(availW / bmp.width, availH / bmp.height)
        val drawW = bmp.width * scale
        val drawH = bmp.height * scale
        val left = (width - drawW) / 2f
        val top = (height - drawH) / 2f

        imageRect.set(left, top, left + drawW, top + drawH)
        drawMatrix.reset()
        drawMatrix.postScale(scale, scale)
        drawMatrix.postTranslate(left, top)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val bmp = bitmap ?: return
        canvas.drawBitmap(bmp, drawMatrix, bitmapPaint)

        if (!cropOverlayVisible) return

        val pts = corners.map { c ->
            PointF(
                imageRect.left + c.x * imageRect.width(),
                imageRect.top + c.y * imageRect.height()
            )
        }

        // 外部半透明遮罩
        val outerPath = Path().apply {
            addRect(imageRect, Path.Direction.CW)
            val inner = Path().apply {
                moveTo(pts[0].x, pts[0].y)
                lineTo(pts[1].x, pts[1].y)
                lineTo(pts[2].x, pts[2].y)
                lineTo(pts[3].x, pts[3].y)
                close()
            }
            op(inner, Path.Op.DIFFERENCE)
        }
        canvas.drawPath(outerPath, scrimPaint)

        // 蓝色四边连线
        val quadPath = Path().apply {
            moveTo(pts[0].x, pts[0].y)
            lineTo(pts[1].x, pts[1].y)
            lineTo(pts[2].x, pts[2].y)
            lineTo(pts[3].x, pts[3].y)
            close()
        }
        canvas.drawPath(quadPath, linePaint)

        // 四个可拖拽圆柄
        for (p in pts) {
            canvas.drawCircle(p.x, p.y, 10f * density, handleFillPaint)
            canvas.drawCircle(p.x, p.y, 10f * density, handleStrokePaint)
        }
        if (activeCornerIndex >= 0) drawLoupe(canvas, bmp, pts[activeCornerIndex])
    }

    private fun drawLoupe(canvas: Canvas, image: Bitmap, target: PointF) {
        val radius = min(54f * density, min(width, height) * 0.21f)
        val cy = radius + 8f * density
        val cx = if (target.x < width / 2f) width - cy else cy
        canvas.save()
        canvas.clipPath(Path().apply { addCircle(cx, cy, radius, Path.Direction.CW) })
        canvas.drawColor(Color.DKGRAY)
        canvas.translate(cx, cy)
        canvas.scale(2.5f, 2.5f)
        canvas.translate(-target.x, -target.y)
        canvas.drawBitmap(image, drawMatrix, bitmapPaint)
        canvas.restore()
        canvas.drawCircle(cx, cy, radius, handleStrokePaint)
        val tick = radius * 0.22f
        canvas.drawLine(cx - tick, cy, cx + tick, cy, linePaint)
        canvas.drawLine(cx, cy - tick, cx, cy + tick, linePaint)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!cropOverlayVisible || bitmap == null || imageRect.isEmpty) {
            return super.onTouchEvent(event)
        }

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                var bestIdx = -1
                var bestDist = 36f * density
                for (i in corners.indices) {
                    val px = imageRect.left + corners[i].x * imageRect.width()
                    val py = imageRect.top + corners[i].y * imageRect.height()
                    val d = hypot((event.x - px).toDouble(), (event.y - py).toDouble()).toFloat()
                    if (d < bestDist) {
                        bestDist = d
                        bestIdx = i
                    }
                }
                activeCornerIndex = bestIdx
                if (activeCornerIndex >= 0) {
                    parent?.requestDisallowInterceptTouchEvent(true)
                    invalidate()
                    return true
                }
            }

            MotionEvent.ACTION_MOVE -> {
                if (activeCornerIndex >= 0) {
                    val nx = ((event.x - imageRect.left) / imageRect.width()).coerceIn(0f, 1f)
                    val ny = ((event.y - imageRect.top) / imageRect.height()).coerceIn(0f, 1f)
                    val point = corners[activeCornerIndex]
                    val oldX = point.x
                    val oldY = point.y
                    point.set(nx, ny)
                    if (!validCrop(corners)) point.set(oldX, oldY)
                    invalidate()
                    return true
                }
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                activeCornerIndex = -1
                invalidate()
                parent?.requestDisallowInterceptTouchEvent(false)
            }
        }
        return super.onTouchEvent(event)
    }
}
