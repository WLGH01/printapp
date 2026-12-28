package com.home.wirelessprint.print

import android.app.Activity
import android.content.Context
import android.net.Uri
import android.print.PrintAttributes
import android.print.PrintManager
import android.provider.OpenableColumns
import android.text.TextUtils
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class PrintPreferences(
    val fillPage: Boolean = false,
    val monochrome: Boolean = true,
    val landscape: Boolean = false
)

object SystemPrintLauncher {

    // 保留最近一次离屏 WebView 的强引用，防止打印开始前被 GC
    private var activeWebView: WebView? = null

    fun buildAttributes(prefs: PrintPreferences, isPhoto: Boolean = false): PrintAttributes {
        val mediaSize = if (prefs.landscape) {
            PrintAttributes.MediaSize.ISO_A4.asLandscape()
        } else {
            PrintAttributes.MediaSize.ISO_A4.asPortrait()
        }
        val colorMode = if (prefs.monochrome) {
            PrintAttributes.COLOR_MODE_MONOCHROME
        } else {
            PrintAttributes.COLOR_MODE_COLOR
        }
        return PrintAttributes.Builder()
            .setMediaSize(mediaSize)
            .setMinMargins(
                if (isPhoto) PrintAttributes.Margins.NO_MARGINS
                else PrintAttributes.Margins(250, 250, 250, 250)
            )
            .setColorMode(colorMode)
            .build()
    }

    fun printPdf(
        activity: Activity,
        pdfUri: Uri,
        prefs: PrintPreferences = PrintPreferences(),
        customName: String? = null
    ): String {
        val printManager = activity.getSystemService(Context.PRINT_SERVICE) as PrintManager
        val jobName = customName?.takeIf { it.isNotBlank() }
            ?: queryDisplayName(activity, pdfUri)
            ?: "PDF文档.pdf"

        val adapter = PdfUriPrintAdapter(activity, pdfUri, jobName)
        printManager.print(jobName, adapter, buildAttributes(prefs, isPhoto = false))
        return jobName
    }

    fun printImages(
        activity: Activity,
        imageUris: List<Uri>,
        prefs: PrintPreferences = PrintPreferences()
    ): String {
        if (imageUris.isEmpty()) return ""
        val printManager = activity.getSystemService(Context.PRINT_SERVICE) as PrintManager
        val jobName = if (imageUris.size == 1) {
            queryDisplayName(activity, imageUris.first()) ?: "照片打印"
        } else {
            "批量照片(${imageUris.size}张)"
        }

        val adapter = MultiImagePrintAdapter(activity, imageUris, jobName, prefs.fillPage)
        printManager.print(jobName, adapter, buildAttributes(prefs, isPhoto = true))
        return jobName
    }

    fun printIdCard(
        activity: Activity,
        frontUri: Uri,
        backUri: Uri,
        prefs: PrintPreferences = PrintPreferences()
    ): String {
        val printManager = activity.getSystemService(Context.PRINT_SERVICE) as PrintManager
        val jobName = "身份证正反面_A4"
        // 身份证固定纵向 A4 1:1 排版
        val idPrefs = prefs.copy(landscape = false)
        val adapter = IdCardPrintAdapter(activity, frontUri, backUri, showGuideBorder = true)
        printManager.print(jobName, adapter, buildAttributes(idPrefs, isPhoto = false))
        return jobName
    }

    fun printPlainText(
        activity: Activity,
        title: String,
        content: String,
        fontSizePt: Int = 14,
        centered: Boolean = false,
        showDateFooter: Boolean = true,
        prefs: PrintPreferences = PrintPreferences()
    ): String {
        val escapedTitle = TextUtils.htmlEncode(title)
        val escapedBody = TextUtils.htmlEncode(content).replace("\n", "<br/>")
        val dateText = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.CHINA).format(Date())
        val alignCss = if (centered) "center" else "left"

        val html = """
            <!DOCTYPE html>
            <html lang="zh-CN">
            <head>
              <meta charset="utf-8" />
              <style>
                @page { size: A4; margin: 16mm; }
                body {
                  font-family: "Noto Sans SC", "PingFang SC", "Microsoft YaHei", sans-serif;
                  color: #111111;
                  line-height: 1.7;
                  font-size: ${fontSizePt}pt;
                  text-align: $alignCss;
                  word-wrap: break-word;
                }
                h1 {
                  font-size: ${fontSizePt + 5}pt;
                  margin: 0 0 12pt 0;
                  padding-bottom: 8pt;
                  border-bottom: 1.5pt solid #222222;
                }
                .footer {
                  margin-top: 24pt;
                  padding-top: 8pt;
                  border-top: 0.5pt dashed #999999;
                  font-size: 9pt;
                  color: #666666;
                  text-align: right;
                }
              </style>
            </head>
            <body>
              ${if (title.isNotBlank()) "<h1>$escapedTitle</h1>" else ""}
              <div class="content">$escapedBody</div>
              ${if (showDateFooter) "<div class='footer'>打印时间：$dateText</div>" else ""}
            </body>
            </html>
        """.trimIndent()

        val jobName = title.ifBlank { "文字备忘打印" }
        printHtml(activity, jobName, html, prefs)
        return jobName
    }

    fun printDiagnosticTestPage(
        activity: Activity,
        serverUrl: String,
        prefs: PrintPreferences = PrintPreferences()
    ): String {
        val dateText = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.CHINA).format(Date())
        val html = """
            <!DOCTYPE html>
            <html lang="zh-CN">
            <head>
              <meta charset="utf-8" />
              <style>
                @page { size: A4; margin: 14mm; }
                body { font-family: "Noto Sans SC", sans-serif; color: #111; margin: 0; }
                .box { border: 2px solid #111; border-radius: 8px; padding: 18px; }
                h1 { margin: 0 0 6px 0; font-size: 22pt; }
                .sub { color: #555; font-size: 11pt; margin-bottom: 16px; }
                .meta { background: #f3f4f6; padding: 10px 14px; border-radius: 6px; font-size: 10.5pt; line-height: 1.7; }
                .section { margin-top: 18px; }
                .section-title { font-weight: bold; font-size: 12pt; border-bottom: 1px solid #333; padding-bottom: 4px; margin-bottom: 8px; }
                .gray-bar { display: flex; height: 28px; border: 1px solid #111; }
                .gray-bar div { flex: 1; }
                .lines div { border-bottom: 1px solid #000; margin: 6px 0; }
              </style>
            </head>
            <body>
              <div class="box">
                <h1>无线打印诊断测试页</h1>
                <div class="sub">Android 原生系统打印服务 · 家庭无线打印服务器测试</div>
                <div class="meta">
                  <div><b>打印服务器地址：</b>${TextUtils.htmlEncode(serverUrl)}</div>
                  <div><b>打印时间：</b>$dateText</div>
                  <div><b>清晰度模式：</b>A4 标准中文排版 / 边缘与灰度测试</div>
                </div>
                <div class="section">
                  <div class="section-title">1. 字号锐度测试</div>
                  <div style="font-size:8pt;">8pt 极小号文字清晰度测试：床前明月光，疑是地上霜。0123456789 ABCDEFG</div>
                  <div style="font-size:10.5pt;margin-top:4px;">10.5pt 五号正文清晰度测试：家庭无线打印机运行正常，支持手机电脑直打。</div>
                  <div style="font-size:14pt;margin-top:4px;">14pt 标题清晰度测试：Samsung M2020 无线打印 OK!</div>
                </div>
                <div class="section">
                  <div class="section-title">2. 灰度层次测试（0% → 100%）</div>
                  <div class="gray-bar">
                    <div style="background:#ffffff"></div>
                    <div style="background:#e5e5e5"></div>
                    <div style="background:#cccccc"></div>
                    <div style="background:#999999"></div>
                    <div style="background:#666666"></div>
                    <div style="background:#333333"></div>
                    <div style="background:#000000"></div>
                  </div>
                </div>
                <div class="section">
                  <div class="section-title">3. 细线与边距测试</div>
                  <div class="lines">
                    <div style="border-bottom-width:0.5px;"></div>
                    <div style="border-bottom-width:1px;"></div>
                    <div style="border-bottom-width:2px;"></div>
                    <div style="border-bottom-width:3px;"></div>
                  </div>
                </div>
              </div>
            </body>
            </html>
        """.trimIndent()

        val jobName = "无线打印诊断测试页"
        printHtml(activity, jobName, html, prefs)
        return jobName
    }

    fun printWebUrl(
        activity: Activity,
        rawUrl: String,
        prefs: PrintPreferences = PrintPreferences(),
        onError: (String) -> Unit
    ) {
        val url = if (rawUrl.startsWith("http://") || rawUrl.startsWith("https://")) {
            rawUrl
        } else {
            "https://$rawUrl"
        }

        val webView = WebView(activity)
        activeWebView = webView
        webView.settings.javaScriptEnabled = true
        webView.settings.domStorageEnabled = true

        var handled = false
        webView.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView, loadedUrl: String?) {
                if (handled) return
                handled = true
                val printManager = activity.getSystemService(Context.PRINT_SERVICE) as PrintManager
                val jobName = view.title?.takeIf { it.isNotBlank() } ?: "网页打印"
                val adapter = view.createPrintDocumentAdapter(jobName)
                printManager.print(jobName, adapter, buildAttributes(prefs, isPhoto = false))
            }

            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest?,
                error: WebResourceError?
            ) {
                if (request?.isForMainFrame == true && !handled) {
                    handled = true
                    onError("网页加载失败，请检查网址或网络连接")
                }
            }
        }
        webView.loadUrl(url)
    }

    private fun printHtml(
        activity: Activity,
        jobName: String,
        html: String,
        prefs: PrintPreferences
    ) {
        val webView = WebView(activity)
        activeWebView = webView
        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?) = false
            override fun onPageFinished(view: WebView, url: String?) {
                val printManager = activity.getSystemService(Context.PRINT_SERVICE) as PrintManager
                val adapter = view.createPrintDocumentAdapter(jobName)
                printManager.print(jobName, adapter, buildAttributes(prefs, isPhoto = false))
            }
        }
        webView.loadDataWithBaseURL(null, html, "text/html; charset=utf-8", "UTF-8", null)
    }

    fun queryDisplayName(context: Context, uri: Uri): String? {
        return try {
            context.contentResolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) cursor.getString(idx) else null
                } else null
            }
        } catch (_: Exception) {
            null
        }
    }
}
