package com.home.wirelessprint.print

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.pdf.PdfDocument
import android.view.View.MeasureSpec
import android.webkit.*
import kotlinx.coroutines.*
import kotlin.math.ceil

// Keep the offscreen WebView confined to the UI thread. Draw slices directly to PDF.
@SuppressLint("SetJavaScriptEnabled")
suspend fun drawWebPages(context: Context, url: String, doc: PdfDocument, w: Int, h: Int) {
    WebView.enableSlowWholeDocumentDraw()
    val view = WebView(context)
    try {
        val loaded = CompletableDeferred<Unit>()
        view.settings.apply {
            allowFileAccess = false
            allowContentAccess = false
            javaScriptEnabled = true
            javaScriptCanOpenWindowsAutomatically = false
            useWideViewPort = true
            loadWithOverviewMode = true
        }
        view.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(v: WebView, r: WebResourceRequest) =
                r.url.scheme !in listOf("http", "https")
            override fun onPageFinished(v: WebView, u: String) { loaded.complete(Unit) }
            override fun onReceivedError(v: WebView, r: WebResourceRequest, e: WebResourceError) {
                if (r.isForMainFrame) loaded.completeExceptionally(IllegalStateException("网页加载失败，请检查网址和网络"))
            }
            override fun onReceivedHttpError(v: WebView, r: WebResourceRequest, e: WebResourceResponse) {
                if (r.isForMainFrame) loaded.completeExceptionally(IllegalStateException("网页无法访问 · HTTP ${e.statusCode}"))
            }
        }
        val width = 1080
        val exact = MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY)
        view.measure(exact, MeasureSpec.makeMeasureSpec(1400, MeasureSpec.EXACTLY))
        view.layout(0, 0, width, 1400)
        view.loadUrl(url)
        withTimeoutOrNull(25000) { loaded.await() } ?: error("网页加载超时，请稍后重试")
        delay(700)
        view.measure(exact, MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
        val height = view.measuredHeight
        val scale = (w - 56f) / width
        val count = ceil(height * scale / (h - 56)).toInt()
        require(count in 1..60) { "网页为空或过长，请先将网页保存为 PDF" }
        view.layout(0, 0, width, height)
        delay(200)
        repeat(count) { index ->
            yield()
            val page = doc.startPage(PdfDocument.PageInfo.Builder(w, h, index + 1).create())
            try {
                page.canvas.apply {
                    clipRect(28, 28, w - 28, h - 28)
                    translate(28f, 28f - index * (h - 56))
                    scale(scale, scale)
                    view.draw(this)
                }
            } finally { doc.finishPage(page) }
        }
    } finally {
        view.stopLoading()
        view.destroy()
    }
}
