package com.home.wirelessprint.print

import android.content.Context
import android.content.Intent
import android.graphics.*
import android.graphics.pdf.PdfDocument
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import com.home.wirelessprint.scan.DocumentScanProcessor
import kotlinx.coroutines.*
import java.io.File
import java.text.SimpleDateFormat
import java.util.*

enum class Kind(val title: String) {
    PDF("PDF 文档"), IMAGES("照片"), SCAN("文档扫描"), ID("身份证正反面"),
    TEXT("文字备忘"), WEB("网页"), TEST("打印测试页")
}

data class Source(val kind: Kind, val files: List<Uri> = emptyList(), val text: String = "",
                  val title: String = "", val size: Int = 14, val center: Boolean = false,
                  val footer: Boolean = true) {
    fun preview(context: Context) {
        context.startActivity(Intent(context, PreviewActivity::class.java).apply {
            putExtra("kind", kind.name)
            putStringArrayListExtra("files", ArrayList(files.map { it.toString() }))
            putExtra("body", text)
            putExtra("title", title)
            putExtra("size", size)
            putExtra("center", center)
            putExtra("footer", footer)
        })
    }
    companion object {
        fun from(intent: Intent) = Source(Kind.valueOf(intent.getStringExtra("kind")!!),
            intent.getStringArrayListExtra("files").orEmpty().map(Uri::parse),
            intent.getStringExtra("body").orEmpty(), intent.getStringExtra("title").orEmpty(),
            intent.getIntExtra("size", 14), intent.getBooleanExtra("center", false),
            intent.getBooleanExtra("footer", true))
    }
}

class Documents(private val context: Context, landscape: Boolean = false, private val fill: Boolean = false) {
    // PdfDocument uses PostScript points, 72 per inch.
    private val w = if (landscape) 842 else 595
    private val h = if (landscape) 595 else 842
    private val date get() = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.CHINA).format(Date())

    private inline fun PdfDocument.page(number: Int, draw: (Canvas) -> Unit) {
        val p = startPage(PdfDocument.PageInfo.Builder(w, h, number).create())
        try {
            p.canvas.drawColor(Color.WHITE)
            draw(p.canvas)
        } finally { finishPage(p) }
    }

    suspend fun create(source: Source, file: File, layout: PhotoLayout = PhotoLayout(source.files.map(::Photo))) {
        if (source.kind == Kind.PDF) {
            val input = context.contentResolver.openInputStream(source.files.single()) ?: error("无法打开文档")
            input.use { file.outputStream().use { out -> it.copyTo(out) } }
            return
        }
        val doc = PdfDocument()
        try {
            when (source.kind) {
                Kind.ID -> doc.page(1) { canvas ->
                    val cardW = 85.6f * 72 / 25.4f
                    val cardH = 54f * 72 / 25.4f
                    val x = (w - cardW) / 2
                    source.files.forEachIndexed { i, uri ->
                        val y = h / 2f + if (i == 0) -cardH - 32 else 32f
                        drawImage(canvas, uri, RectF(x, y, x + cardW, y + cardH), true)
                    }
                }
                Kind.IMAGES, Kind.SCAN -> {
                    require(layout.photos.isNotEmpty()) { "请先选择图片" }
                    val boxes = layout.boxes(w, h)
                    layout.sheets.forEachIndexed { i, sheet ->
                        currentCoroutineContext().ensureActive()
                        doc.page(i + 1) { canvas ->
                            sheet.forEachIndexed { index, photo ->
                                drawImage(canvas, photo.uri, boxes[index], false, photo.turns)
                            }
                        }
                    }
                }
                Kind.TEST -> doc.page(1) { diagnostic(it, source.text) }
                Kind.TEXT -> textPages(doc, source)
                Kind.WEB -> withContext(Dispatchers.Main) { drawWebPages(context, source.text, doc, w, h) }
                Kind.PDF -> error("无法打开文档")
            }
            file.outputStream().buffered().use { doc.writeTo(it) }
        } finally { doc.close() }
    }

    private fun drawImage(canvas: Canvas, uri: Uri, box: RectF, id: Boolean, turns: Int = 0) {
        val raw = DocumentScanProcessor.loadBitmap(context, uri, if (id) 1400 else (maxOf(box.width(), box.height()) * 3.5f).toInt().coerceIn(900, 2600))
            ?: error("有图片读取失败，请重新选择")
        val image = raw
        val rotation = if (id && raw.height > raw.width) 1 else turns
        try {
            val sx = box.width() / if (rotation % 2 == 0) image.width else image.height
            val sy = box.height() / if (rotation % 2 == 0) image.height else image.width
            val scale = if (fill && !id) maxOf(sx, sy) else minOf(sx, sy)
            val dx = image.width * scale / 2
            val dy = image.height * scale / 2
            canvas.save()
            canvas.clipRect(box)
            canvas.translate(box.centerX(), box.centerY())
            canvas.rotate(rotation * 90f)
            canvas.drawBitmap(image, null, RectF(-dx, -dy, dx, dy), Paint(Paint.FILTER_BITMAP_FLAG))
            canvas.restore()
        } finally { image.recycle() }
    }

    private fun textPages(doc: PdfDocument, source: Source) {
        val alignment = if (source.center) Layout.Alignment.ALIGN_CENTER else Layout.Alignment.ALIGN_NORMAL
        val title = source.title
        val content = android.text.SpannableString(listOf(title, source.text).filter { it.isNotBlank() }.joinToString("\n\n"))
        if (title.isNotEmpty()) {
            content.setSpan(android.text.style.StyleSpan(Typeface.BOLD), 0, title.length, 0)
            content.setSpan(android.text.style.RelativeSizeSpan(1.35f), 0, title.length, 0)
        }
        val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { textSize = source.size.toFloat() }
        val layout = StaticLayout.Builder.obtain(content, 0, content.length, paint, w - 90)
            .setAlignment(alignment).setLineSpacing(0f, 1.35f).build()
        var first = 0
        var page = 0
        while (first < layout.lineCount) {
            val top = layout.getLineTop(first)
            var next = first + 1
            while (next < layout.lineCount && layout.getLineBottom(next) - top <= h - 100) next++
            doc.page(++page) { c ->
                c.save()
                c.translate(45f, 45f - top)
                c.clipRect(0, top, w - 90, layout.getLineBottom(next - 1))
                layout.draw(c)
                c.restore()
                if (source.footer) c.drawText("$date   ·   $page", 45f, h - 28f,
                    Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 9f; color = Color.DKGRAY })
            }
            first = next
        }
    }

    internal fun diagnostic(canvas: Canvas, queue: String) {
        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        fun line(y: Int, size: Float, s: String) {
            p.textSize = size
            canvas.drawText(s, 42f, y.toFloat(), p)
        }
        line(72, 24f, "无线打印  /  诊断测试页")
        line(104, 11f, "$date    ·    A4    ·    IPP")
        line(124, 10f, queue.take(70))
        listOf(8f, 10.5f, 14f, 18f).forEachIndexed { i, size ->
            line(180 + i * 34, size, "$size pt     中文清晰度测试   ABC abc 0123456789")
        }
        line(346, 13f, "灰度层次    0% – 100%")
        val step = (w - 84) / 11f
        for (i in 0..10) {
            val value = 255 - (i * 25.5f).toInt()
            p.color = Color.rgb(value, value, value)
            canvas.drawRect(42 + step * i, 362f, 42 + step * (i + 1), 402f, p)
        }
        line(456, 13f, "线条测试    0.25 – 2 pt")
        listOf(0.25f, 0.5f, 1f, 2f).forEachIndexed { i, width ->
            p.strokeWidth = width
            canvas.drawLine(42f, 476f + i * 14, w - 42f, 476f + i * 14, p)
        }
        p.strokeWidth = 0.5f
        p.style = Paint.Style.STROKE
        canvas.drawRect(20f, 20f, w - 20f, h - 20f, p)
    }
}

fun render(file: File, index: Int): Pair<Bitmap, Int> {
    ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { fd ->
        PdfRenderer(fd).use { renderer ->
            require(renderer.pageCount > 0) { "PDF 没有可打印的页面" }
            renderer.openPage(index.coerceIn(0, renderer.pageCount - 1)).use { page ->
                val scale = 1450f / maxOf(page.width, page.height)
                val bitmap = Bitmap.createBitmap(maxOf(1, (page.width * scale).toInt()),
                    maxOf(1, (page.height * scale).toInt()), Bitmap.Config.ARGB_8888)
                bitmap.eraseColor(Color.WHITE)
                page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                return bitmap to renderer.pageCount
            }
        }
    }
}
