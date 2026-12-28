package com.home.wirelessprint.print

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.print.PageRange
import android.print.PrintAttributes
import android.print.PrintDocumentAdapter
import android.print.PrintDocumentInfo
import android.print.pdf.PrintedPdfDocument
import java.io.FileOutputStream
import kotlin.math.max
import kotlin.math.min

/**
 * 身份证正反面 A4 1:1 真实尺寸拼版打印适配器：
 * 标准中国二代居民身份证尺寸为 85.6mm x 54.0mm（1 inch = 25.4mm = 72pt）。
 * 自动将正面（上）与反面（下）按真实 1:1 比例居中排在同一张 A4 纸上，并支持自动横置旋转。
 */
class IdCardPrintAdapter(
    private val context: Context,
    private val frontUri: Uri,
    private val backUri: Uri,
    private val showGuideBorder: Boolean = true
) : PrintDocumentAdapter() {

    private var printAttributes: PrintAttributes? = null

    override fun onLayout(
        oldAttributes: PrintAttributes?,
        newAttributes: PrintAttributes,
        cancellationSignal: CancellationSignal,
        callback: LayoutResultCallback,
        extras: Bundle?
    ) {
        if (cancellationSignal.isCanceled) {
            callback.onLayoutCancelled()
            return
        }
        printAttributes = newAttributes

        val info = PrintDocumentInfo.Builder("身份证正反面_A4.pdf")
            .setContentType(PrintDocumentInfo.CONTENT_TYPE_DOCUMENT)
            .setPageCount(1)
            .build()

        callback.onLayoutFinished(info, oldAttributes != newAttributes)
    }

    override fun onWrite(
        pages: Array<out PageRange>,
        destination: ParcelFileDescriptor,
        cancellationSignal: CancellationSignal,
        callback: WriteResultCallback
    ) {
        val attrs = printAttributes
        if (attrs == null) {
            callback.onWriteFailed("打印属性未就绪")
            return
        }

        val pdfDocument = PrintedPdfDocument(context, attrs)
        try {
            if (cancellationSignal.isCanceled) {
                callback.onWriteCancelled()
                return
            }

            val page = pdfDocument.startPage(0)
            val canvas = page.canvas
            canvas.drawColor(Color.WHITE)

            // PrintedPdfDocument 画布单位为 PostScript 点（1 inch = 72pt = 25.4mm）
            val mmToPt = 72f / 25.4f
            val cardWidthPt = 85.6f * mmToPt   // ~242.65 pt
            val cardHeightPt = 54.0f * mmToPt  // ~153.07 pt
            val gapPt = 18.0f * mmToPt         // 上下间距 18mm

            val pageWidth = canvas.width.toFloat()
            val pageHeight = canvas.height.toFloat()

            val left = (pageWidth - cardWidthPt) / 2f
            val totalHeight = cardHeightPt * 2f + gapPt
            val topStart = max(36f, (pageHeight - totalHeight) / 2f - 24f)

            val frontRect = RectF(left, topStart, left + cardWidthPt, topStart + cardHeightPt)
            val backRect = RectF(
                left,
                topStart + cardHeightPt + gapPt,
                left + cardWidthPt,
                topStart + cardHeightPt * 2f + gapPt
            )

            val bmpPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
            val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.parseColor("#CBD5E1")
                style = Paint.Style.STROKE
                strokeWidth = 0.8f
            }

            drawIdCardBitmap(canvas, frontUri, frontRect, bmpPaint)
            drawIdCardBitmap(canvas, backUri, backRect, bmpPaint)

            if (showGuideBorder) {
                canvas.drawRoundRect(frontRect, 6f, 6f, borderPaint)
                canvas.drawRoundRect(backRect, 6f, 6f, borderPaint)
            }

            pdfDocument.finishPage(page)

            FileOutputStream(destination.fileDescriptor).use { out ->
                pdfDocument.writeTo(out)
                out.flush()
            }
            callback.onWriteFinished(arrayOf(PageRange.ALL_PAGES))
        } catch (e: Exception) {
            callback.onWriteFailed("生成身份证拼版失败: ${e.localizedMessage}")
        } finally {
            pdfDocument.close()
        }
    }

    private fun drawIdCardBitmap(
        canvas: android.graphics.Canvas,
        uri: Uri,
        targetRect: RectF,
        paint: Paint
    ) {
        val raw = decodeBitmap(uri, 1800) ?: return
        // 如果用户竖着拍身份证，自动旋转 90° 横向放入标准身份证框
        val bitmap = if (raw.height > raw.width) {
            val m = Matrix().apply { postRotate(90f) }
            Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, m, true).also {
                if (it != raw) raw.recycle()
            }
        } else {
            raw
        }

        val scale = min(
            targetRect.width() / bitmap.width.toFloat(),
            targetRect.height() / bitmap.height.toFloat()
        )
        val drawW = bitmap.width * scale
        val drawH = bitmap.height * scale
        val dx = targetRect.left + (targetRect.width() - drawW) / 2f
        val dy = targetRect.top + (targetRect.height() - drawH) / 2f

        val matrix = Matrix().apply {
            postScale(scale, scale)
            postTranslate(dx, dy)
        }
        canvas.save()
        canvas.clipRect(targetRect)
        canvas.drawBitmap(bitmap, matrix, paint)
        canvas.restore()
        bitmap.recycle()
    }

    private fun decodeBitmap(uri: Uri, maxDim: Int): Bitmap? {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val src = ImageDecoder.createSource(context.contentResolver, uri)
                return ImageDecoder.decodeBitmap(src) { decoder, info, _ ->
                    decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                    val longest = max(info.size.width, info.size.height)
                    if (longest > maxDim) {
                        val r = maxDim.toFloat() / longest.toFloat()
                        decoder.setTargetSize(
                            max(1, (info.size.width * r).toInt()),
                            max(1, (info.size.height * r).toInt())
                        )
                    }
                }
            }
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
            var sample = 1
            while (max(opts.outWidth, opts.outHeight) / sample > maxDim) sample *= 2
            val dec = BitmapFactory.Options().apply { inSampleSize = sample }
            context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, dec) }
        } catch (_: Exception) {
            null
        }
    }
}
