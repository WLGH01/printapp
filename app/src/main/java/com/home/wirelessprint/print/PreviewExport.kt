package com.home.wirelessprint.print

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import androidx.core.content.FileProvider
import java.io.File
import java.io.OutputStream

internal val grayscale = ColorMatrixColorFilter(ColorMatrix().apply { setSaturation(0f) })

internal fun writePreviewPng(page: Bitmap, mono: Boolean, out: OutputStream) {
    val image = if (mono) Bitmap.createBitmap(page.width, page.height, Bitmap.Config.ARGB_8888) else page
    try {
        if (mono) {
            Canvas(image).drawBitmap(page, 0f, 0f, Paint().apply { colorFilter = grayscale })
        }
        check(image.compress(Bitmap.CompressFormat.PNG, 100, out))
    } finally {
        if (image !== page) image.recycle()
    }
}

// The recipient may open the URI after the preview closes or its layout changes.
internal fun sharePdf(context: Context, pdf: File, title: String): Intent {
    val folder = File(context.cacheDir, "shared").apply { mkdirs() }
    val snapshot = File.createTempFile("preview_", ".pdf", folder)
    try {
        pdf.inputStream().use { input -> snapshot.outputStream().use { input.copyTo(it) } }
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", snapshot, "$title.pdf")
        return Intent(Intent.ACTION_SEND).apply {
            type = "application/pdf"
            putExtra(Intent.EXTRA_STREAM, uri)
            clipData = ClipData.newRawUri(title, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    } catch (e: Exception) {
        snapshot.delete()
        throw e
    }
}
