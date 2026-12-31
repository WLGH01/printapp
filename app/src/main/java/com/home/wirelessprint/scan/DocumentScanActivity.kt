package com.home.wirelessprint.scan

import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Color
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
import com.home.wirelessprint.print.*
import androidx.lifecycle.lifecycleScope
import androidx.core.view.children
import android.view.ViewGroup
import kotlinx.coroutines.*
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class DocumentScanActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_INITIAL_IMAGE_URI = "extra_initial_image_uri"
    }

    private lateinit var binding: ActivityDocumentScanBinding

    private var pendingCameraUri: Uri? = null
    private var pendingPage: Uri? = null
    private var inputUri: Uri? = null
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
        pendingCameraUri = null
        receiveImage(uri.takeIf { success })
    }

    private val pickGalleryLauncher = registerForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri ->
        receiveImage(uri)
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

        pendingCameraUri = savedInstanceState?.getString("camera")?.let(Uri::parse)
        pendingPage = savedInstanceState?.getString("pendingPage")?.let(Uri::parse)
        inputUri = savedInstanceState?.getString("input")?.let(Uri::parse)
        scannedPageUris.addAll(savedInstanceState?.getStringArrayList("pages").orEmpty().map(Uri::parse))
        pendingExportPages = savedInstanceState?.getStringArrayList("export").orEmpty().map(Uri::parse)
        setupListeners()
        updateFilterButtonStyles()
        updatePageBadge()

        // 支持从微信/外部传入图片直接进入文档扫描增强（通过 intent.data 自动继承临时读权限）
        val incomingUri = intent.data ?: intent.getStringExtra(EXTRA_INITIAL_IMAGE_URI)?.let { Uri.parse(it) }
        if (pendingCameraUri == null && pendingPage == null) (inputUri ?: incomingUri)?.let { loadInputImage(it) }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("camera", pendingCameraUri?.toString())
        outState.putString("pendingPage", pendingPage?.toString())
        outState.putString("input", inputUri?.toString())
        outState.putStringArrayList("pages", ArrayList(scannedPageUris.map(Uri::toString)))
        outState.putStringArrayList("export", ArrayList(pendingExportPages.map(Uri::toString)))
    }

    private fun setupListeners() {
        binding.btnScanBack.setOnClickListener { finish() }
        binding.btnStartCamera.setOnClickListener { launchCamera() }
        binding.btnStartGallery.setOnClickListener { pickGalleryLauncher.launch("image/*") }

        // 裁切步骤按钮
        binding.btnRotate90.setOnClickListener {
            val bmp = rawBitmap ?: return@setOnClickListener
            process({ DocumentScanProcessor.rotate90(bmp) }) { rotated ->
                rawBitmap?.recycle()
                rawBitmap = rotated
                binding.cropOverlayView.setImageBitmap(rotated, resetCorners = true)
            }
        }

        binding.btnResetCorners.setOnClickListener {
            binding.cropOverlayView.resetCropCorners()
        }

        binding.btnRetake.setOnClickListener { launchCamera() }
        binding.btnDetectPaper.setOnClickListener {
            val image = rawBitmap ?: return@setOnClickListener
            process({ detectPaper(image) }) { points ->
                if (points != null) binding.cropOverlayView.setCropCorners(points)
                val tip = if (points == null) "未找到清晰纸边，已保留原框。请在深色背景上拍摄或手动调整。"
                    else "已框选纸张，请检查四角"
                Toast.makeText(this, tip, Toast.LENGTH_SHORT).show()
            }
        }

        binding.btnConfirmCrop.setOnClickListener {
            val bmp = rawBitmap ?: return@setOnClickListener
            val corners = binding.cropOverlayView.getNormalizedCorners()
            process({
                val cropped = DocumentScanProcessor.perspectiveCrop(bmp, corners)
                val enhanced = DocumentScanProcessor.applyFilter(cropped, currentFilter, currentStrength)
                cropped to enhanced
            }) { (cropped, enhanced) ->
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
            MaterialAlertDialogBuilder(this)
                .setTitle("继续扫描第 ${scannedPageUris.size + 2} 页")
                .setItems(arrayOf("拍照扫描下一页", "从相册导入下一页")) { _, which ->
                    // The camera can force Android to reclaim the scanner process.
                    val current = enhancedBitmap ?: return@setItems
                    process({ DocumentScanProcessor.saveBitmapToCache(applicationContext, current) }) {
                        pendingPage = it
                        if (which == 0) launchCamera() else pickGalleryLauncher.launch("image/*")
                    }
                }
                .setNegativeButton("取消", null)
                .show()
        }

        binding.btnExportPdf.setOnClickListener {
            output { pages ->
                pendingExportPages = pages
                val stamp = SimpleDateFormat("yyyyMMdd_HHmm", Locale.CHINA).format(Date())
                createPdfLauncher.launch("扫描文档_$stamp.pdf")
            }
        }
        binding.btnPrintScanned.setOnClickListener {
            output { pages -> Source(Kind.SCAN, pages).preview(this) }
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
            pendingCameraUri = null
            pendingPage = null
            Toast.makeText(this, "启动相机失败: ${e.localizedMessage}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun receiveImage(uri: Uri?) {
        val previous = pendingPage
        pendingPage = null
        if (uri != null) loadInputImage(uri, previous)
        else if (rawBitmap == null) (previous ?: inputUri)?.let { loadInputImage(it) }
    }

    private fun loadInputImage(uri: Uri, previous: Uri? = null) {
        process({
            DocumentScanProcessor.loadBitmap(applicationContext, uri, maxDim = 2000)
        }) { image ->
            val bmp = image ?: run {
                Toast.makeText(this, "图片读取失败，请重试", Toast.LENGTH_SHORT).show()
                if (rawBitmap == null) {
                    val fallback = previous ?: inputUri
                    if (fallback != null && fallback != uri) binding.root.post { loadInputImage(fallback) }
                }
                return@process
            }
            inputUri = uri
            if (previous != null) scannedPageUris.add(previous)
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

    private fun switchFilter(mode: ScanFilterMode) {
        if (currentFilter == mode) return
        currentFilter = mode
        updateFilterButtonStyles()
        reapplyCurrentFilter()
    }

    private fun reapplyCurrentFilter() {
        val base = croppedBitmap ?: return
        process({ DocumentScanProcessor.applyFilter(base, currentFilter, currentStrength) }) { res ->
            enhancedBitmap?.recycle()
            enhancedBitmap = res
            binding.cropOverlayView.setImageBitmap(res, resetCorners = false)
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
                Color.parseColor(if (active) "#087E85" else "#334155")
            )
            btn.setTextColor(Color.WHITE)
        }
    }

    private fun output(ready: (List<Uri>) -> Unit) {
        val current = enhancedBitmap ?: return
        process({ DocumentScanProcessor.saveBitmapToCache(applicationContext, current) }) { last ->
            ready(scannedPageUris + last)
        }
    }

    private fun exportPagesToPdf(destUri: Uri, pageUris: List<Uri>) {
        process({
            val file = File.createTempFile("scan_", ".pdf", cacheDir)
            try {
                Documents(applicationContext).create(Source(Kind.SCAN, pageUris), file)
                val stream = contentResolver.openOutputStream(destUri, "wt") ?: error("无法写入")
                stream.use { out -> file.inputStream().use { it.copyTo(out) } }
            } finally { file.delete() }
        }) {
            Toast.makeText(this, "已保存 ${pageUris.size} 页 PDF", Toast.LENGTH_LONG).show()
        }
    }

    private fun updatePageBadge() {
        val count = scannedPageUris.size + if (rawBitmap != null) 1 else 0
        binding.tvPageCounter.text = "$count 页"
    }

    private fun <T> process(work: suspend () -> T, done: (T) -> Unit) {
        if (binding.layoutProcessing.visibility == View.VISIBLE) return
        fun busy(value: Boolean) {
            fun enable(view: View) {
                view.isEnabled = !value
                if (view is ViewGroup) view.children.forEach(::enable)
            }
            enable(binding.panelControls)
            enable(binding.layoutEmptyHint)
            binding.layoutProcessing.isClickable = value
            binding.layoutProcessing.visibility = if (value) View.VISIBLE else View.GONE
        }
        busy(true)
        lifecycleScope.launch {
            try {
                done(withContext(Dispatchers.IO) { work() })
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Toast.makeText(this@DocumentScanActivity, e.message ?: "处理失败，请重试", Toast.LENGTH_LONG).show()
            } finally { busy(false) }
        }
    }
}
