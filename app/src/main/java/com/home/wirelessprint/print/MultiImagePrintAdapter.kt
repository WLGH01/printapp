package com.home.wirelessprint.print

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.pdf.PdfDocument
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
 * 多图高清打印适配器：
 * 将单张或多张图片按选定纸张（默认 A4）自动居中缩放排版为多页 PDF，
 * 支持「适应页面完整显示」和「铺满页面」两种模式，支持任意页码范围选择。
 */
class MultiImagePrintAdapter(
    private val context: Context,
    private val imageUris: List<Uri>,
    private val documentName: String,
    private val fillPage: Boolean = false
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

        val info = PrintDocumentInfo.Builder(documentName)
            .setContentType(PrintDocumentInfo.CONTENT_TYPE_PHOTO)
            .setPageCount(imageUris.size)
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
            callback.onWriteFailed("打印属性未初始化")
            return
        }

        val pdfDocument = PrintedPdfDocument(context, attrs)
        val writtenPageIndices = mutableListOf<Int>()

        try {
            val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)

            for (index in imageUris.indices) {
                if (cancellationSignal.isCanceled) {
                    callback.onWriteCancelled()
                    return
                }
                if (!isPageInRanges(index, pages)) continue

                val page: PdfDocument.Page = pdfDocument.startPage(index)
                val canvas = page.canvas
                canvas.drawColor(Color.WHITE)

                val bitmap = decodeSampledBitmap(imageUris[index], maxDimension = 2480)
                if (bitmap != null) {
                    val pageWidth = canvas.width.toFloat()
                    val pageHeight = canvas.height.toFloat()

                    // 留出一点温和的打印安全边距（非铺满模式）
                    val margin = if (fillPage) 0f else min(pageWidth, pageHeight) * 0.03f
                    val contentRect = RectF(
                        margin,
                        margin,
                        pageWidth - margin,
                        pageHeight - margin
                    )

                    val scaleX = contentRect.width() / bitmap.width.toFloat()
                    val scaleY = contentRect.height() / bitmap.height.toFloat()
                    val scale = if (fillPage) max(scaleX, scaleY) else min(scaleX, scaleY)

                    val drawWidth = bitmap.width * scale
                    val drawHeight = bitmap.height * scale
                    val dx = contentRect.left + (contentRect.width() - drawWidth) / 2f
                    val dy = contentRect.top + (contentRect.height() - drawHeight) / 2f

                    val matrix = Matrix().apply {
                        postScale(scale, scale)
                        postTranslate(dx, dy)
                    }

                    canvas.save()
                    canvas.clipRect(contentRect)
                    canvas.drawBitmap(bitmap, matrix, paint)
                    canvas.restore()
                    bitmap.recycle()
                }

                pdfDocument.finishPage(page)
                writtenPageIndices.add(index)
            }

            if (cancellationSignal.isCanceled) {
                callback.onWriteCancelled()
                return
            }

            FileOutputStream(destination.fileDescriptor).use { out ->
                pdfDocument.writeTo(out)
                out.flush()
            }

            callback.onWriteFinished(buildPageRanges(writtenPageIndices))
        } catch (e: Exception) {
            callback.onWriteFailed("生成图片打印任务失败: ${e.localizedMessage}")
        } finally {
            pdfDocument.close()
        }
    }

    private fun decodeSampledBitmap(uri: Uri, maxDimension: Int): Bitmap? {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val source = ImageDecoder.createSource(context.contentResolver, uri)
                return ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                    decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                    val longest = max(info.size.width, info.size.height)
                    if (longest > maxDimension) {
                        val ratio = maxDimension.toFloat() / longest.toFloat()
                        decoder.setTargetSize(
                            max(1, (info.size.width * ratio).toInt()),
                            max(1, (info.size.height * ratio).toInt())
                        )
                    }
                }
            }

            val boundsOptions = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            context.contentResolver.openInputStream(uri)?.use {
                BitmapFactory.decodeStream(it, null, boundsOptions)
            }

            var inSampleSize = 1
            val longest = max(boundsOptions.outWidth, boundsOptions.outHeight)
            while (longest / inSampleSize > maxDimension) {
                inSampleSize *= 2
            }

            val decodeOptions = BitmapFactory.Options().apply {
                this.inSampleSize = inSampleSize
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            context.contentResolver.openInputStream(uri)?.use {
                BitmapFactory.decodeStream(it, null, decodeOptions)
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun isPageInRanges(pageIndex: Int, ranges: Array<out PageRange>): Boolean {
        for (range in ranges) {
            if (pageIndex >= range.start && pageIndex <= range.end) {
                return true
            }
        }
        return false
    }

    private fun buildPageRanges(indices: List<Int>): Array<PageRange> {
        if (indices.isEmpty()) return emptyArray()
        val result = mutableListOf<PageRange>()
        var start = indices.first()
        var prev = start
        for (i in 1 until indices.size) {
            val cur = indices[i]
            if (cur == prev + 1) {
                prev = cur
            } else {
                result.add(PageRange(start, prev))
                start = cur
                prev = cur
            }
        }
        result.add(PageRange(start, prev))
        return result.toTypedArray()
    }
}
