package com.home.wirelessprint.print

import android.content.Context
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.Bundle
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.print.PageRange
import android.print.PrintAttributes
import android.print.PrintDocumentAdapter
import android.print.PrintDocumentInfo
import java.io.FileOutputStream

/**
 * 原生流式 PDF 打印适配器：
 * 1. 使用 PdfRenderer 获取精确页数供系统打印界面预览；
 * 2. 直接无损流式拷贝原始 PDF 给系统打印服务，保持最高矢量清晰度。
 */
class PdfUriPrintAdapter(
    private val context: Context,
    private val pdfUri: Uri,
    private val documentName: String
) : PrintDocumentAdapter() {

    private var totalPages: Int = PrintDocumentInfo.PAGE_COUNT_UNKNOWN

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

        try {
            context.contentResolver.openFileDescriptor(pdfUri, "r")?.use { pfd ->
                PdfRenderer(pfd).use { renderer ->
                    totalPages = renderer.pageCount
                }
            }
        } catch (_: Exception) {
            totalPages = PrintDocumentInfo.PAGE_COUNT_UNKNOWN
        }

        val info = PrintDocumentInfo.Builder(documentName)
            .setContentType(PrintDocumentInfo.CONTENT_TYPE_DOCUMENT)
            .setPageCount(totalPages)
            .build()

        callback.onLayoutFinished(info, oldAttributes != newAttributes)
    }

    override fun onWrite(
        pages: Array<out PageRange>,
        destination: ParcelFileDescriptor,
        cancellationSignal: CancellationSignal,
        callback: WriteResultCallback
    ) {
        if (cancellationSignal.isCanceled) {
            callback.onWriteCancelled()
            return
        }

        try {
            val inputStream = context.contentResolver.openInputStream(pdfUri)
            if (inputStream == null) {
                callback.onWriteFailed("无法读取该 PDF 文件，请重新选择")
                return
            }

            inputStream.use { input ->
                FileOutputStream(destination.fileDescriptor).use { output ->
                    val buffer = ByteArray(16 * 1024)
                    var read: Int
                    while (input.read(buffer).also { read = it } != -1) {
                        if (cancellationSignal.isCanceled) {
                            callback.onWriteCancelled()
                            return
                        }
                        output.write(buffer, 0, read)
                    }
                    output.flush()
                }
            }

            callback.onWriteFinished(arrayOf(PageRange.ALL_PAGES))
        } catch (e: Exception) {
            callback.onWriteFailed("PDF 写入打印服务失败: ${e.localizedMessage}")
        }
    }
}
