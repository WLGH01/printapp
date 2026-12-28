package com.home.wirelessprint.scan

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.pdf.PdfDocument
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.widget.SeekBar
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
import com.home.wirelessprint.databinding.ActivityDocumentScanBinding
import com.home.wirelessprint.print.PrintPreferences
import com.home.wirelessprint.print.SystemPrintLauncher
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.concurrent.thread
import kotlin.math.min

class DocumentScanActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_INITIAL_IMAGE_URI = "extra_initial_image_uri"
    }

    private lateinit var binding: ActivityDocumentScanBinding

    private var pendingCameraUri: Uri? = null
    private var rawBitmap: Bitmap? = null
    private var croppedBitmap: Bitmap? = null
    private var enhancedBitmap: Bitmap? = null

    private var currentFilter = ScanFilterMode.ENHANCE_WHITEN
    private var currentStrength = 0 // -30..+50

    // 已确认入队的扫描页 URI（支持多页连续扫描）
    private val scannedPageUris = mutableListOf<Uri>()
    private var pendingExportPages: List<Uri> = emptyList()

    private val takePictureLauncher = registerForActivityResult(
        ActivityResultContracts.TakePicture()
    ) { success ->
        val uri = pendingCameraUri
        if (success && uri != null) {
            loadInputImage(uri)
        }
    }

    private val pickGalleryLauncher = registerForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri ->
        if (uri != null) {
            loadInputImage(uri)
        }
    }

    private val createPdfLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/pdf")
    ) { destUri ->
        if (destUri != null && pendingExportPages.isNotEmpty()) {
            exportPagesToPdf(destUri, pendingExportPages)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT)
        )
        super.onCreate(savedInstanceState)
        binding = ActivityDocumentScanBinding.inflate(layoutInflater)
        setContentView(binding.root)

        // 让出顶部通知栏/挖孔与底部手势导航栏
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

        setupListeners()
        updateFilterButtonStyles()
        updatePageBadge()

        // 支持从微信/外部传入图片直接进入文档扫描增强（通过 intent.data 自动继承临时读权限）
        val incomingUri = intent.data ?: intent.getStringExtra(EXTRA_INITIAL_IMAGE_URI)?.let { Uri.parse(it) }
        incomingUri?.let { uri ->
            loadInputImage(uri)
        }
    }

    private fun setupListeners() {
        binding.btnScanBack.setOnClickListener { finish() }
        binding.btnStartCamera.setOnClickListener { launchCamera() }
        binding.btnStartGallery.setOnClickListener { pickGalleryLauncher.launch("image/*") }

        // 裁切步骤按钮
        binding.btnRotate90.setOnClickListener {
            val bmp = rawBitmap ?: return@setOnClickListener
            setProcessing(true)
            thread {
                val rotated = DocumentScanProcessor.rotate90(bmp)
                runOnUiThread {
                    rawBitmap?.recycle()
                    rawBitmap = rotated
                    binding.cropOverlayView.setImageBitmap(rotated, resetCorners = true)
                    setProcessing(false)
                }
            }
        }

        binding.btnResetCorners.setOnClickListener {
            binding.cropOverlayView.resetCropCorners()
        }

        binding.btnConfirmCrop.setOnClickListener {
            val bmp = rawBitmap ?: return@setOnClickListener
            val corners = binding.cropOverlayView.getNormalizedCorners()
            setProcessing(true)
            thread {
                val cropped = DocumentScanProcessor.perspectiveCrop(bmp, corners)
                val enhanced = DocumentScanProcessor.applyFilter(cropped, currentFilter, currentStrength)
                runOnUiThread {
                    croppedBitmap?.recycle()
                    enhancedBitmap?.recycle()
                    croppedBitmap = cropped
                    enhancedBitmap = enhanced

                    binding.cropOverlayView.cropOverlayVisible = false
                    binding.cropOverlayView.setImageBitmap(enhanced, resetCorners = false)
                    binding.barCropStep.visibility = View.GONE
                    binding.barEnhanceStep.visibility = View.VISIBLE
                    binding.tvScanTitle.text = "扫描增强预览"
                    updatePageBadge()
                    setProcessing(false)
                }
            }
        }

        // 滤镜切换按钮
        binding.btnFilterWhiten.setOnClickListener { switchFilter(ScanFilterMode.ENHANCE_WHITEN) }
        binding.btnFilterBw.setOnClickListener { switchFilter(ScanFilterMode.BW_SHARP) }
        binding.btnFilterGray.setOnClickListener { switchFilter(ScanFilterMode.GRAYSCALE) }
        binding.btnFilterOrig.setOnClickListener { switchFilter(ScanFilterMode.ORIGINAL) }

        // 强度滑块（0..80 映射为 -30..+50）
        binding.seekStrength.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                currentStrength = progress - 30
                binding.tvStrengthLabel.text = "增强强度: $currentStrength"
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit

            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                reapplyCurrentFilter()
            }
        })

        binding.btnBackToCrop.setOnClickListener {
            val raw = rawBitmap ?: return@setOnClickListener
            binding.barEnhanceStep.visibility = View.GONE
            binding.barCropStep.visibility = View.VISIBLE
            binding.cropOverlayView.cropOverlayVisible = true
            binding.cropOverlayView.setImageBitmap(raw, resetCorners = false)
            binding.tvScanTitle.text = "拖动四角拉正文档"
        }

        // 加扫下一页（弹出选择拍照或相册）
        binding.btnAddMorePage.setOnClickListener {
            commitCurrentPageToQueue()
            MaterialAlertDialogBuilder(this)
                .setTitle("已保存第 ${scannedPageUris.size} 页，继续添加？")
                .setItems(arrayOf("拍照扫描下一页", "从相册导入下一页")) { _, which ->
                    if (which == 0) launchCamera() else pickGalleryLauncher.launch("image/*")
                }
                .setNegativeButton("取消", null)
                .show()
        }

        // 导出多页高清 A4 PDF
        binding.btnExportPdf.setOnClickListener {
            val allPages = collectAllPagesForOutput()
            if (allPages.isEmpty()) {
                Toast.makeText(this, "请先扫描至少一页文档", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            pendingExportPages = allPages
            val stamp = SimpleDateFormat("yyyyMMdd_HHmm", Locale.CHINA).format(Date())
            createPdfLauncher.launch("扫描文档_$stamp.pdf")
        }

        // 一键打印全部已扫描页
        binding.btnPrintScanned.setOnClickListener {
            val allPages = collectAllPagesForOutput()
            if (allPages.isEmpty()) {
                Toast.makeText(this, "请先扫描至少一页文档", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val prefs = loadUserPrintPrefs()
            SystemPrintLauncher.printImages(this, allPages, prefs.copy(fillPage = false))
            appendHistory("文档扫描(${allPages.size}页)")
        }
    }

    private fun launchCamera() {
        try {
            val dir = File(cacheDir, "captures").apply { mkdirs() }
            val file = File(dir, "raw_scan_${System.currentTimeMillis()}.jpg")
            val uri = FileProvider.getUriForFile(this, "${packageName}.fileprovider", file)
            pendingCameraUri = uri
            takePictureLauncher.launch(uri)
        } catch (e: Exception) {
            Toast.makeText(this, "启动相机失败: ${e.localizedMessage}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun loadInputImage(uri: Uri) {
        setProcessing(true)
        thread {
            val bmp = DocumentScanProcessor.loadBitmap(this, uri, maxDim = 2000)
            runOnUiThread {
                setProcessing(false)
                if (bmp == null) {
                    Toast.makeText(this, "图片读取失败，请重试", Toast.LENGTH_SHORT).show()
                    return@runOnUiThread
                }
                rawBitmap?.recycle()
                croppedBitmap?.recycle()
                enhancedBitmap?.recycle()
                rawBitmap = bmp
                croppedBitmap = null
                enhancedBitmap = null

                binding.layoutEmptyHint.visibility = View.GONE
                binding.panelControls.visibility = View.VISIBLE
                binding.barCropStep.visibility = View.VISIBLE
                binding.barEnhanceStep.visibility = View.GONE
                binding.cropOverlayView.cropOverlayVisible = true
                binding.cropOverlayView.setImageBitmap(bmp, resetCorners = true)
                binding.tvScanTitle.text = "拖动四角拉正文档"
                updatePageBadge()
            }
        }
    }

    private fun switchFilter(mode: ScanFilterMode) {
        if (currentFilter == mode) return
        currentFilter = mode
        updateFilterButtonStyles()
        reapplyCurrentFilter()
    }

    private fun reapplyCurrentFilter() {
        val base = croppedBitmap ?: return
        setProcessing(true)
        thread {
            val res = DocumentScanProcessor.applyFilter(base, currentFilter, currentStrength)
            runOnUiThread {
                enhancedBitmap?.recycle()
                enhancedBitmap = res
                binding.cropOverlayView.setImageBitmap(res, resetCorners = false)
                setProcessing(false)
            }
        }
    }

    private fun updateFilterButtonStyles() {
        val buttons = listOf(
            binding.btnFilterWhiten to ScanFilterMode.ENHANCE_WHITEN,
            binding.btnFilterBw to ScanFilterMode.BW_SHARP,
            binding.btnFilterGray to ScanFilterMode.GRAYSCALE,
            binding.btnFilterOrig to ScanFilterMode.ORIGINAL
        )
        for ((btn: MaterialButton, mode) in buttons) {
            val active = mode == currentFilter
            btn.backgroundTintList = ColorStateList.valueOf(
                Color.parseColor(if (active) "#2563EB" else "#334155")
            )
            btn.setTextColor(Color.WHITE)
        }
    }

    private fun commitCurrentPageToQueue(): Uri? {
        val bmp = enhancedBitmap ?: return null
        val savedUri = DocumentScanProcessor.saveBitmapToCache(this, bmp, "scan_page_${scannedPageUris.size + 1}")
        scannedPageUris.add(savedUri)
        enhancedBitmap = null
        updatePageBadge()
        return savedUri
    }

    private fun collectAllPagesForOutput(): List<Uri> {
        val result = scannedPageUris.toMutableList()
        val cur = enhancedBitmap
        if (cur != null) {
            val tempUri = DocumentScanProcessor.saveBitmapToCache(this, cur, "scan_cur")
            result.add(tempUri)
        }
        return result
    }

    private fun exportPagesToPdf(destUri: Uri, pageUris: List<Uri>) {
        setProcessing(true)
        thread {
            val doc = PdfDocument()
            var ok = false
            try {
                // 标准 A4 尺寸（150 DPI 对应 1240 x 1754，清晰且文件小巧）
                val pageW = 1240
                val pageH = 1754
                val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)

                pageUris.forEachIndexed { idx, uri ->
                    val bmp = DocumentScanProcessor.loadBitmap(this, uri, maxDim = 2000) ?: return@forEachIndexed
                    val pageInfo = PdfDocument.PageInfo.Builder(pageW, pageH, idx + 1).create()
                    val page = doc.startPage(pageInfo)
                    val canvas = page.canvas
                    canvas.drawColor(Color.WHITE)

                    val margin = 36f
                    val availW = pageW - margin * 2
                    val availH = pageH - margin * 2
                    val scale = min(availW / bmp.width, availH / bmp.height)
                    val dx = (pageW - bmp.width * scale) / 2f
                    val dy = (pageH - bmp.height * scale) / 2f
                    val m = Matrix().apply {
                        postScale(scale, scale)
                        postTranslate(dx, dy)
                    }
                    canvas.drawBitmap(bmp, m, paint)
                    bmp.recycle()
                    doc.finishPage(page)
                }

                contentResolver.openOutputStream(destUri)?.use { out ->
                    doc.writeTo(out)
                    out.flush()
                }
                ok = true
            } catch (_: Exception) {
                ok = false
            } finally {
                doc.close()
            }

            runOnUiThread {
                setProcessing(false)
                Toast.makeText(
                    this,
                    if (ok) "已成功导出 ${pageUris.size} 页高清 PDF！" else "导出 PDF 失败",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun updatePageBadge() {
        val count = scannedPageUris.size + if (enhancedBitmap != null) 1 else 0
        binding.tvPageCounter.text = "$count 页"
    }

    private fun setProcessing(show: Boolean) {
        binding.layoutProcessing.visibility = if (show) View.VISIBLE else View.GONE
    }

    private fun loadUserPrintPrefs(): PrintPreferences {
        val sp = getSharedPreferences("wireless_print_prefs", Context.MODE_PRIVATE)
        return PrintPreferences(
            fillPage = sp.getBoolean("pref_fill_page", false),
            monochrome = sp.getBoolean("pref_monochrome", true),
            landscape = sp.getBoolean("pref_landscape", false)
        )
    }

    private fun appendHistory(name: String) {
        val sp = getSharedPreferences("wireless_print_prefs", Context.MODE_PRIVATE)
        val time = SimpleDateFormat("MM-dd HH:mm", Locale.CHINA).format(Date())
        val line = "$time  [扫描]  $name"
        val old = sp.getString("print_history", "").orEmpty().split("\n").filter { it.isNotBlank() }
        sp.edit().putString("print_history", (listOf(line) + old).take(5).joinToString("\n")).apply()
    }

    override fun onDestroy() {
        super.onDestroy()
        rawBitmap?.recycle()
        croppedBitmap?.recycle()
        enhancedBitmap?.recycle()
    }
}
