package com.home.wirelessprint

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.textfield.TextInputEditText
import com.home.wirelessprint.databinding.ActivityMainBinding
import com.home.wirelessprint.print.PrintPreferences
import com.home.wirelessprint.print.SystemPrintLauncher
import com.home.wirelessprint.scan.DocumentScanActivity
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.concurrent.thread

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding

    private var pendingCameraUri: Uri? = null
    private var idCardFrontUri: Uri? = null
    private var idCardBackUri: Uri? = null
    private var idCardFrontBtnRef: MaterialButton? = null
    private var idCardBackBtnRef: MaterialButton? = null

    private val prefs by lazy {
        getSharedPreferences("wireless_print_prefs", Context.MODE_PRIVATE)
    }

    companion object {
        private const val KEY_SERVER_URL = "server_url"
        private const val KEY_PRINTER_LABEL = "printer_label"
        private const val KEY_MONOCHROME = "pref_monochrome"
        private const val KEY_FILL_PAGE = "pref_fill_page"
        private const val KEY_LANDSCAPE = "pref_landscape"
        private const val KEY_HISTORY = "print_history"

        private const val DEFAULT_SERVER_URL = "http://192.168.3.200:631"
        private const val DEFAULT_PRINTER_LABEL = "Samsung M2020"
    }

    // 1. 多选图片选择器
    private val pickImagesLauncher = registerForActivityResult(
        ActivityResultContracts.GetMultipleContents()
    ) { uris: List<Uri> ->
        if (uris.isNotEmpty()) {
            val job = SystemPrintLauncher.printImages(this, uris, currentPrintPrefs())
            recordHistory("照片", job)
        }
    }

    // 2. 系统相机现拍现打（通过 FileProvider，无需申请存储或相机运行时弹窗）
    private val takePictureLauncher = registerForActivityResult(
        ActivityResultContracts.TakePicture()
    ) { success: Boolean ->
        val uri = pendingCameraUri
        if (success && uri != null) {
            val job = SystemPrintLauncher.printImages(this, listOf(uri), currentPrintPrefs())
            recordHistory("拍照", job)
        }
    }

    // 3. PDF 文件选择器
    private val pickPdfLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            val job = SystemPrintLauncher.printPdf(this, uri, currentPrintPrefs())
            recordHistory("PDF", job)
        }
    }

    // 4. 身份证正面/反面选择器
    private val pickIdFrontLauncher = registerForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri: Uri? ->
        if (uri != null) {
            idCardFrontUri = uri
            idCardFrontBtnRef?.text = "1. 正面已选择 ✓"
        }
    }

    private val pickIdBackLauncher = registerForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri: Uri? ->
        if (uri != null) {
            idCardBackUri = uri
            idCardBackBtnRef?.text = "2. 反面已选择 ✓"
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT)
        )
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        // 自动让出顶部通知栏/挖孔区与底部手势导航栏
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { v, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            v.updatePadding(
                left = bars.left,
                top = bars.top,
                right = bars.right,
                bottom = bars.bottom
            )
            insets
        }

        restorePreferences()
        renderServerHeader()
        renderHistory()
        setupListeners()
        checkServerOnline()
        handleIncomingIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        renderHistory()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    private fun restorePreferences() {
        binding.switchMonochrome.isChecked = prefs.getBoolean(KEY_MONOCHROME, true)
        binding.switchFillPage.isChecked = prefs.getBoolean(KEY_FILL_PAGE, false)
        binding.switchLandscape.isChecked = prefs.getBoolean(KEY_LANDSCAPE, false)
    }

    private fun currentPrintPrefs(): PrintPreferences {
        return PrintPreferences(
            fillPage = binding.switchFillPage.isChecked,
            monochrome = binding.switchMonochrome.isChecked,
            landscape = binding.switchLandscape.isChecked
        )
    }

    private fun getServerUrl(): String =
        prefs.getString(KEY_SERVER_URL, DEFAULT_SERVER_URL) ?: DEFAULT_SERVER_URL

    private fun getPrinterLabel(): String =
        prefs.getString(KEY_PRINTER_LABEL, DEFAULT_PRINTER_LABEL) ?: DEFAULT_PRINTER_LABEL

    private fun renderServerHeader() {
        binding.tvServerAddress.text = "${getPrinterLabel()} · ${getServerUrl()}"
    }

    private fun setupListeners() {
        // 保存默认打印偏好
        binding.switchMonochrome.setOnCheckedChangeListener { _, checked ->
            prefs.edit().putBoolean(KEY_MONOCHROME, checked).apply()
        }
        binding.switchFillPage.setOnCheckedChangeListener { _, checked ->
            prefs.edit().putBoolean(KEY_FILL_PAGE, checked).apply()
        }
        binding.switchLandscape.setOnCheckedChangeListener { _, checked ->
            prefs.edit().putBoolean(KEY_LANDSCAPE, checked).apply()
        }

        // 顶部状态与快捷按钮
        binding.btnRefreshStatus.setOnClickListener { checkServerOnline() }
        binding.btnServerConfig.setOnClickListener { showServerConfigDialog() }
        binding.btnPrintSettings.setOnClickListener {
            try {
                startActivity(Intent(Settings.ACTION_PRINT_SETTINGS))
            } catch (_: Exception) {
                Toast.makeText(this, "请在 设置 → 更多连接 → 打印 中开启系统打印服务", Toast.LENGTH_LONG).show()
            }
        }
        binding.btnOpenCups.setOnClickListener {
            try {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(getServerUrl())))
            } catch (_: Exception) {
                Toast.makeText(this, "无法打开浏览器", Toast.LENGTH_SHORT).show()
            }
        }

        // 六大核心打印功能 + 诊断测试页
        binding.cardPrintImages.setOnClickListener {
            pickImagesLauncher.launch("image/*")
        }
        binding.cardCameraPrint.setOnClickListener {
            startActivity(Intent(this, DocumentScanActivity::class.java))
        }
        binding.cardPrintPdf.setOnClickListener {
            pickPdfLauncher.launch(arrayOf("application/pdf"))
        }
        binding.cardIdCardPrint.setOnClickListener {
            showIdCardDialog()
        }
        binding.cardPrintText.setOnClickListener {
            showTextPrintDialog()
        }
        binding.cardWebPrint.setOnClickListener {
            showWebPrintDialog()
        }
        binding.cardTestPage.setOnClickListener {
            val job = SystemPrintLauncher.printDiagnosticTestPage(
                this,
                getServerUrl(),
                currentPrintPrefs()
            )
            recordHistory("测试页", job)
        }

        binding.tvClearHistory.setOnClickListener {
            prefs.edit().remove(KEY_HISTORY).apply()
            renderHistory()
        }
    }

    private fun launchCameraForPrint() {
        try {
            val captureDir = File(cacheDir, "captures").apply { mkdirs() }
            val photoFile = File(captureDir, "capture_${System.currentTimeMillis()}.jpg")
            val uri = FileProvider.getUriForFile(
                this,
                "${packageName}.fileprovider",
                photoFile
            )
            pendingCameraUri = uri
            takePictureLauncher.launch(uri)
        } catch (e: Exception) {
            Toast.makeText(this, "启动相机失败: ${e.localizedMessage}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun checkServerOnline() {
        val urlStr = getServerUrl()
        binding.tvServerStatus.text = "正在探测打印服务器..."
        binding.viewStatusDot.setBackgroundResource(R.drawable.dot_status_offline)

        thread {
            val startMs = System.currentTimeMillis()
            val online = try {
                val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 2500
                    readTimeout = 2500
                    requestMethod = "HEAD"
                }
                val code = conn.responseCode
                conn.disconnect()
                code in 200..499
            } catch (_: Exception) {
                false
            }
            val costMs = System.currentTimeMillis() - startMs

            runOnUiThread {
                if (isDestroyed || isFinishing) return@runOnUiThread
                if (online) {
                    binding.viewStatusDot.setBackgroundResource(R.drawable.dot_status_online)
                    binding.tvServerStatus.text = "在线就绪 (${costMs}ms)"
                } else {
                    binding.viewStatusDot.setBackgroundResource(R.drawable.dot_status_offline)
                    binding.tvServerStatus.text = "未连上服务器（请确认已连家里 Wi-Fi）"
                }
            }
        }
    }

    private fun showIdCardDialog() {
        idCardFrontUri = null
        idCardBackUri = null
        val dialogView = layoutInflater.inflate(R.layout.dialog_id_card, null)
        val btnFront = dialogView.findViewById<MaterialButton>(R.id.btnPickIdFront)
        val btnBack = dialogView.findViewById<MaterialButton>(R.id.btnPickIdBack)
        idCardFrontBtnRef = btnFront
        idCardBackBtnRef = btnBack

        btnFront.setOnClickListener { pickIdFrontLauncher.launch("image/*") }
        btnBack.setOnClickListener { pickIdBackLauncher.launch("image/*") }

        MaterialAlertDialogBuilder(this)
            .setTitle("身份证正反面 A4 拼版")
            .setView(dialogView)
            .setNegativeButton("取消", null)
            .setPositiveButton("生成并打印") { _, _ ->
                val f = idCardFrontUri
                val b = idCardBackUri
                if (f == null || b == null) {
                    Toast.makeText(this, "请先同时选择身份证正面和反面照片", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                val job = SystemPrintLauncher.printIdCard(this, f, b, currentPrintPrefs())
                recordHistory("身份证", job)
            }
            .setOnDismissListener {
                idCardFrontBtnRef = null
                idCardBackBtnRef = null
            }
            .show()
    }

    private fun showTextPrintDialog(prefillText: String = "") {
        val dialogView = layoutInflater.inflate(R.layout.dialog_text_print, null)
        val etTitle = dialogView.findViewById<TextInputEditText>(R.id.etPrintTitle)
        val etContent = dialogView.findViewById<TextInputEditText>(R.id.etPrintContent)
        val seekFontSize = dialogView.findViewById<SeekBar>(R.id.seekFontSize)
        val tvFontSizeLabel = dialogView.findViewById<TextView>(R.id.tvFontSizeLabel)
        val switchCenter = dialogView.findViewById<MaterialSwitch>(R.id.switchCenterAlign)
        val switchDateFooter = dialogView.findViewById<MaterialSwitch>(R.id.switchDateFooter)

        if (prefillText.isNotBlank()) {
            etContent.setText(prefillText)
        }

        seekFontSize.max = 16
        seekFontSize.progress = 4
        tvFontSizeLabel.text = "字号：14 pt"
        seekFontSize.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                tvFontSizeLabel.text = "字号：${10 + progress} pt"
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        })

        MaterialAlertDialogBuilder(this)
            .setTitle("文字 / 备忘打印")
            .setView(dialogView)
            .setNegativeButton("取消", null)
            .setPositiveButton("调用系统打印") { _, _ ->
                val title = etTitle.text?.toString()?.trim().orEmpty()
                val body = etContent.text?.toString()?.trim().orEmpty()
                if (body.isBlank() && title.isBlank()) {
                    Toast.makeText(this, "请输入要打印的内容", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                val job = SystemPrintLauncher.printPlainText(
                    activity = this,
                    title = title,
                    content = body,
                    fontSizePt = 10 + seekFontSize.progress,
                    centered = switchCenter.isChecked,
                    showDateFooter = switchDateFooter.isChecked,
                    prefs = currentPrintPrefs()
                )
                recordHistory("文字", job)
            }
            .show()
    }

    private fun showWebPrintDialog(prefillUrl: String = "") {
        val dialogView = layoutInflater.inflate(R.layout.dialog_web_print, null)
        val etUrl = dialogView.findViewById<TextInputEditText>(R.id.etWebUrl)
        if (prefillUrl.isNotBlank()) {
            etUrl.setText(prefillUrl)
        }

        MaterialAlertDialogBuilder(this)
            .setTitle("网页链接直接打印")
            .setView(dialogView)
            .setNegativeButton("取消", null)
            .setPositiveButton("加载并打印") { _, _ ->
                val url = etUrl.text?.toString()?.trim().orEmpty()
                if (url.isBlank()) {
                    Toast.makeText(this, "请输入网址", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                Toast.makeText(this, "正在加载网页，加载完成后自动弹出系统打印...", Toast.LENGTH_SHORT).show()
                recordHistory("网页", url.take(36))
                SystemPrintLauncher.printWebUrl(this, url, currentPrintPrefs()) { err ->
                    runOnUiThread {
                        Toast.makeText(this, err, Toast.LENGTH_LONG).show()
                    }
                }
            }
            .show()
    }

    private fun showServerConfigDialog() {
        val dialogView = layoutInflater.inflate(R.layout.dialog_server_config, null)
        val etLabel = dialogView.findViewById<TextInputEditText>(R.id.etPrinterLabel)
        val etUrl = dialogView.findViewById<TextInputEditText>(R.id.etServerUrl)
        etLabel.setText(getPrinterLabel())
        etUrl.setText(getServerUrl())

        MaterialAlertDialogBuilder(this)
            .setTitle("打印服务器设置")
            .setView(dialogView)
            .setNegativeButton("取消", null)
            .setPositiveButton("保存并检测") { _, _ ->
                val newLabel = etLabel.text?.toString()?.trim().orEmpty().ifBlank { DEFAULT_PRINTER_LABEL }
                val newUrl = etUrl.text?.toString()?.trim().orEmpty().ifBlank { DEFAULT_SERVER_URL }
                prefs.edit()
                    .putString(KEY_PRINTER_LABEL, newLabel)
                    .putString(KEY_SERVER_URL, newUrl)
                    .apply()
                renderServerHeader()
                checkServerOnline()
            }
            .show()
    }

    private fun recordHistory(tag: String, name: String) {
        val time = SimpleDateFormat("MM-dd HH:mm", Locale.CHINA).format(Date())
        val line = "$time  [$tag]  $name"
        val existing = prefs.getString(KEY_HISTORY, "")
            .orEmpty()
            .split("\n")
            .filter { it.isNotBlank() }
        val updated = (listOf(line) + existing).take(5).joinToString("\n")
        prefs.edit().putString(KEY_HISTORY, updated).apply()
        renderHistory()
    }

    private fun renderHistory() {
        val hist = prefs.getString(KEY_HISTORY, "").orEmpty()
        binding.tvRecentHistory.text = if (hist.isBlank()) {
            "暂无打印记录\n提示：在微信/相册点「分享」选「无线打印」可直接打印！"
        } else {
            hist
        }
    }

    private fun handleIncomingIntent(intent: Intent?) {
        if (intent == null) return
        val action = intent.action ?: return
        val type = intent.type.orEmpty().lowercase(Locale.ROOT)

        when (action) {
            Intent.ACTION_VIEW -> {
                val uri = intent.data ?: return
                routeIncomingFileUri(uri, type, sourceLabel = "微信/外部打开")
            }

            Intent.ACTION_SEND -> {
                val streamUri = getParcelableUri(intent, Intent.EXTRA_STREAM)
                if (streamUri != null) {
                    routeIncomingFileUri(streamUri, type, sourceLabel = "分享文件")
                    return
                }
                val sharedText = intent.getStringExtra(Intent.EXTRA_TEXT).orEmpty().trim()
                if (sharedText.startsWith("http://") || sharedText.startsWith("https://")) {
                    showWebPrintDialog(prefillUrl = sharedText)
                } else if (sharedText.isNotBlank()) {
                    showTextPrintDialog(prefillText = sharedText)
                }
            }

            Intent.ACTION_SEND_MULTIPLE -> {
                val uris = getParcelableUriList(intent, Intent.EXTRA_STREAM)
                if (uris.isNotEmpty()) {
                    val job = SystemPrintLauncher.printImages(this, uris, currentPrintPrefs())
                    recordHistory("批量分享", job)
                }
            }
        }
    }

    /**
     * 智能识别微信/外部传来的文件（结合 MIME、ContentResolver、后缀名和文件头魔数）
     */
    private fun routeIncomingFileUri(uri: Uri, intentMime: String, sourceLabel: String) {
        val resolvedMime = (contentResolver.getType(uri) ?: intentMime).lowercase(Locale.ROOT)
        val displayName = (SystemPrintLauncher.queryDisplayName(this, uri) ?: uri.lastPathSegment.orEmpty())
            .lowercase(Locale.ROOT)

        val isPdf = resolvedMime.contains("pdf") ||
            displayName.endsWith(".pdf") ||
            isPdfByMagicBytes(uri)

        val isImage = resolvedMime.startsWith("image/") ||
            displayName.endsWith(".jpg") || displayName.endsWith(".jpeg") ||
            displayName.endsWith(".png") || displayName.endsWith(".webp") ||
            displayName.endsWith(".bmp") || displayName.endsWith(".heic")

        val isText = resolvedMime.startsWith("text/") || displayName.endsWith(".txt")

        when {
            isPdf -> {
                val job = SystemPrintLauncher.printPdf(this, uri, currentPrintPrefs())
                recordHistory(sourceLabel, job)
            }

            isImage -> {
                MaterialAlertDialogBuilder(this)
                    .setTitle("收到图片，选择打印方式")
                    .setItems(arrayOf("直接按 A4 打印", "进入文档扫描（去灰底漂白 / 四点拉正）")) { _, which ->
                        if (which == 0) {
                            val job = SystemPrintLauncher.printImages(this, listOf(uri), currentPrintPrefs())
                            recordHistory(sourceLabel, job)
                        } else {
                            startActivity(
                                Intent(this, DocumentScanActivity::class.java).apply {
                                    data = uri
                                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                }
                            )
                        }
                    }
                    .setNegativeButton("取消", null)
                    .show()
            }

            isText -> {
                val text = try {
                    contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }.orEmpty()
                } catch (_: Exception) {
                    ""
                }
                if (text.isNotBlank()) {
                    showTextPrintDialog(prefillText = text.take(20000))
                } else {
                    Toast.makeText(this, "无法读取该文本文件内容", Toast.LENGTH_SHORT).show()
                }
            }

            else -> {
                Toast.makeText(
                    this,
                    "暂不支持直接打印该格式（请先在微信/WPS 导出为 PDF 或图片后再打开）",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun isPdfByMagicBytes(uri: Uri): Boolean {
        return try {
            contentResolver.openInputStream(uri)?.use { input ->
                val header = ByteArray(5)
                val n = input.read(header)
                n >= 4 && header[0] == '%'.code.toByte() &&
                    header[1] == 'P'.code.toByte() &&
                    header[2] == 'D'.code.toByte() &&
                    header[3] == 'F'.code.toByte()
            } ?: false
        } catch (_: Exception) {
            false
        }
    }

    private fun getParcelableUri(intent: Intent, key: String): Uri? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(key, Uri::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(key)
        }
    }

    private fun getParcelableUriList(intent: Intent, key: String): List<Uri> {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableArrayListExtra(key, Uri::class.java).orEmpty()
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableArrayListExtra<Uri>(key).orEmpty()
        }
    }
}
