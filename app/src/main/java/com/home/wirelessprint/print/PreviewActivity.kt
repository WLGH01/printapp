package com.home.wirelessprint.print

import android.app.Application
import android.content.Intent
import android.graphics.*
import android.net.Uri
import android.os.Bundle
import android.widget.EditText
import android.text.InputType
import android.widget.Toast
import androidx.activity.addCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.*
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.home.wirelessprint.databinding.ActivityPreviewBinding
import com.home.wirelessprint.insetContent
import com.home.wirelessprint.configurePrinter
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import java.io.File

data class PreviewState(
    val page: Bitmap? = null, val index: Int = 0, val total: Int = 0,
    val copies: Int = 1, val loading: Boolean = false, val sending: Boolean = false,
    val error: String? = null, val done: String? = null, val sides: Sides = Sides.DEFAULT
)

class PreviewModel(app: Application) : AndroidViewModel(app) {
    val store = Store(app)
    val state = MutableStateFlow(PreviewState())
    private val file = File.createTempFile("preview_", ".pdf", app.cacheDir)
    private val lock = kotlinx.coroutines.sync.Mutex()
    private var renderJob: Job? = null
    private var initialized = false
    var layout = PhotoLayout(emptyList())
        private set

    fun setLayout(value: PhotoLayout) {
        layout = value
        state.value = state.value.copy(index = 0, total = 0, page = null)
    }

    fun prepare(source: Source, landscape: Boolean, fill: Boolean, first: Boolean = false) {
        if (first && initialized) return
        if (!initialized && layout.photos.isEmpty()) layout = PhotoLayout(source.files.map(::Photo))
        initialized = true
        renderJob?.cancel()
        state.value = state.value.copy(loading = true, page = null, error = null)
        renderJob = viewModelScope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    lock.lock()
                    try {
                        Documents(getApplication(), landscape, fill).create(source, file, layout)
                        ensureActive()
                        render(file, state.value.index)
                    } finally { lock.unlock() }
                }
                state.value = state.value.copy(loading = false, page = result.first,
                    index = state.value.index.coerceAtMost(result.second - 1), total = result.second)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val message = if (source.kind == Kind.PDF) "无法预览 PDF，请检查文件是否加密、损坏或无权读取"
                    else e.message ?: "生成预览失败"
                state.value = state.value.copy(loading = false, error = message)
            }
        }
    }

    fun turn(index: Int) {
        if (state.value.done != null || index !in 0 until state.value.total || state.value.loading || state.value.sending) return
        state.value = state.value.copy(loading = true)
        renderJob = viewModelScope.launch {
            try {
                val image = withContext(Dispatchers.IO) { render(file, index).first }
                state.value = state.value.copy(loading = false, index = index, page = image)
            } catch (e: Exception) {
                state.value = state.value.copy(loading = false, error = "该页无法预览")
            }
        }
    }

    fun save(uri: Uri, png: Boolean) {
        val current = state.value
        val page = current.page
        if (current.loading || current.sending || page == null) {
            Toast.makeText(getApplication(), "预览已变更，请重新导出", Toast.LENGTH_LONG).show()
            return
        }
        val mono = store.mono
        state.value = current.copy(loading = true)
        viewModelScope.launch {
            val message = runCatching {
                withContext(Dispatchers.IO) {
                    val stream = getApplication<Application>().contentResolver.openOutputStream(uri, "wt")
                        ?: error("无法写入")
                    stream.buffered().use { out ->
                        if (png) writePreviewPng(page, mono, out)
                        else file.inputStream().use { it.copyTo(out) }
                    }
                }
                if (png) "已保存第 ${current.index + 1} 页图片" else "已保存全部页面"
            }.getOrDefault("保存失败，请检查存储空间")
            state.value = state.value.copy(loading = false)
            Toast.makeText(getApplication(), message, Toast.LENGTH_SHORT).show()
        }
    }

    suspend fun share(title: String): Intent {
        val current = state.value
        check(!current.loading && !current.sending && current.page != null)
        state.value = current.copy(loading = true)
        try {
            return withContext(Dispatchers.IO) { sharePdf(getApplication(), file, title) }
        } finally {
            state.value = state.value.copy(loading = false)
        }
    }

    fun send(source: Source, options: PrintOptions) {
        val current = state.value
        if (current.loading || current.sending || current.done != null || current.page == null) return
        val address = store.address ?: return
        state.value = current.copy(sending = true)
        viewModelScope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    val receipt = IppClient(address).submit(file, source.kind.title, options)
                    val pages = options.pageCount(current.total)
                    val mode = if (options.sides == Sides.DEFAULT) "" else " · ${options.sides.label}"
                    runCatching { store.record("${source.kind.title}  ·  $pages 页 × ${options.copies} 份$mode", address.ipp, receipt.id) }
                    receipt
                }
                val msg = "已提交到队列" + (result.id?.let { "  #$it" } ?: "") +
                    if (result.warning) "，部分参数可能已调整" else ""
                state.value = current.copy(done = msg)
            } catch (e: UnconfirmedJob) {
                state.value = current.copy(done = e.message)
            } catch (e: Exception) {
                state.value = current.copy(error = e.message ?: "提交失败，请检查网络和队列")
            }
        }
    }

    override fun onCleared() { file.delete() }
}

class PreviewActivity : AppCompatActivity() {
    private lateinit var ui: ActivityPreviewBinding
    private val model by viewModels<PreviewModel>()
    private val source by lazy { Source.from(intent) }
    private val addImages = registerForActivityResult(ActivityResultContracts.GetMultipleContents()) { uris ->
        if (uris.isNotEmpty()) updateLayout(model.layout.copy(photos = model.layout.photos + uris.map(::Photo)))
    }
    private val exportPdf = registerForActivityResult(ActivityResultContracts.CreateDocument("application/pdf")) {
        if (it != null) model.save(it, png = false)
    }
    private val exportPng = registerForActivityResult(ActivityResultContracts.CreateDocument("image/png")) {
        if (it != null) model.save(it, png = true)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ui = ActivityPreviewBinding.inflate(layoutInflater)
        insetContent(ui.root)
        val store = model.store
        if (savedInstanceState != null && model.layout.photos.isEmpty()) {
            val files = savedInstanceState.getStringArrayList("photos")
            val angles = savedInstanceState.getIntArray("turns")
            if (files != null && angles != null) {
                model.setLayout(PhotoLayout(files.mapIndexed { i, uri -> Photo(Uri.parse(uri), angles[i]) },
                    savedInstanceState.getInt("perSheet", 1)))
            }
        }
        ui.photoTools.isVisible = source.kind == Kind.IMAGES || source.kind == Kind.SCAN
        ui.sheetSize.setOnClickListener {
            val choices = PhotoLayout.sizes
            MaterialAlertDialogBuilder(this).setTitle("A4 拼版")
                .setSingleChoiceItems(choices.map { "每页 $it 张" }.toTypedArray(),
                    choices.indexOf(model.layout.perSheet)) { dialog, index ->
                    dialog.dismiss()
                    val next = choices[index]
                    if (next != model.layout.perSheet) updateLayout(model.layout.copy(perSheet = next))
                }.setNegativeButton("取消", null).show()
        }
        ui.editPhotos.setOnClickListener {
            editPhotos(model.layout.photos) { updateLayout(model.layout.copy(photos = it)) }
        }
        ui.addPhotos.setOnClickListener { addImages.launch("image/*") }
        ui.title.text = source.kind.title
        ui.hint.text = when (source.kind) {
            Kind.ID -> "A4 纵向 · 85.6 × 54 mm 卡位，请使用已裁好边缘的照片"
            Kind.PDF -> "原始 PDF 直传 · 点页码跳转，点预览放大"
            Kind.WEB -> "按网页画面分页，动态内容可能不完整，请逐页核对"
            else -> "A4 · 点按预览可查看大图"
        }
        ui.landscape.isVisible = source.kind !in listOf(Kind.PDF, Kind.ID)
        ui.fill.isVisible = source.kind == Kind.IMAGES
        ui.mono.isChecked = store.mono
        ui.fill.isChecked = ui.fill.isVisible && store.fill
        ui.landscape.isChecked = ui.landscape.isVisible && store.landscape
        ui.mono.setOnCheckedChangeListener { _, checked ->
            store.prefs.edit().putBoolean("pref_monochrome", checked).apply()
            ui.pageImage.colorFilter = if (checked) grayscale else null
        }
        ui.landscape.setOnCheckedChangeListener { _, checked ->
            store.prefs.edit().putBoolean("pref_landscape", checked).apply()
            ui.ranges.text?.clear()
            prepare()
        }
        ui.fill.setOnCheckedChangeListener { _, checked ->
            store.prefs.edit().putBoolean("pref_fill_page", checked).apply()
            prepare()
        }
        ui.back.setOnClickListener { onBackPressedDispatcher.onBackPressed() }
        onBackPressedDispatcher.addCallback(this) {
            if (model.state.value.sending) Toast.makeText(this@PreviewActivity, "正在提交，请稍候", Toast.LENGTH_SHORT).show()
            else finish()
        }
        ui.onlyPage.setOnClickListener { ui.ranges.setText((model.state.value.index + 1).toString()) }
        ui.oddPages.setOnClickListener { ui.ranges.setText("奇数页") }
        ui.evenPages.setOnClickListener { ui.ranges.setText("偶数页") }
        ui.allPages.setOnClickListener { ui.ranges.text?.clear() }
        ui.ranges.doAfterTextChanged {
            ui.rangeBox.error = null
            if (!model.state.value.loading) show(model.state.value)
        }
        ui.prev.setOnClickListener { model.turn(model.state.value.index - 1) }
        ui.next.setOnClickListener { model.turn(model.state.value.index + 1) }
        ui.pageImage.setOnClickListener {
            model.state.value.page?.let { inspectPage(it, ui.pageImage.colorFilter) }
        }
        ui.pageNum.setOnClickListener {
            val s = model.state.value
            promptNumber("跳转页码", "跳转", s.index + 1, s.total) { model.turn(it - 1) }
        }
        ui.copies.setOnClickListener {
            promptNumber("打印份数", "确定", model.state.value.copies, 99) {
                model.state.value = model.state.value.copy(copies = it)
            }
        }
        ui.less.setOnClickListener { changeCopies(-1) }
        ui.more.setOnClickListener { changeCopies(1) }
        ui.export.setOnClickListener { showExportMenu() }
        ui.sides.setOnClickListener {
            MaterialAlertDialogBuilder(this).setTitle("单双面打印")
                .setSingleChoiceItems(Sides.entries.map { it.label }.toTypedArray(), model.state.value.sides.ordinal) { d, i ->
                    model.state.value = model.state.value.copy(sides = Sides.entries[i], error = null)
                    d.dismiss()
                }.setNegativeButton("取消", null).show()
        }
        ui.destination.setOnClickListener {
            configurePrinter { model.state.value = model.state.value.copy(error = null); show(model.state.value) }
        }
        ui.submit.setOnClickListener {
            val s = model.state.value
            when {
                s.done != null -> finish()
                s.page == null -> prepare()
                store.address == null -> configurePrinter { show(s) }
                else -> {
                    val ranges = try {
                        if (s.total == 1) emptyList() else parsePages(ui.ranges.text.toString(), s.total)
                    } catch (e: Exception) {
                        ui.rangeBox.error = e.message
                        ui.ranges.requestFocus()
                        return@setOnClickListener
                    }
                    ui.rangeBox.error = null
                    val options = PrintOptions(s.copies, ui.mono.isChecked, ranges, source.kind == Kind.ID, s.sides)
                    val pages = options.pageCount(s.total)
                    val count = pages.toLong() * s.copies
                    if (count < 20) model.send(source, options)
                    else MaterialAlertDialogBuilder(this).setTitle("确认打印 $count 页？")
                        .setMessage("${store.printer} · ${s.sides.label}\n$pages 页 × ${s.copies} 份，请核对份数和页码。")
                        .setNegativeButton("返回检查", null)
                        .setPositiveButton("确认提交") { _, _ -> model.send(source, options) }.show()
                }
            }
        }
        prepare(first = true)
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) { model.state.collect { show(it) } }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (ui.photoTools.isVisible) {
            outState.putStringArrayList("photos", ArrayList(model.layout.photos.map { it.uri.toString() }))
            outState.putIntArray("turns", model.layout.photos.map { it.turns }.toIntArray())
            outState.putInt("perSheet", model.layout.perSheet)
        }
    }

    private fun updateLayout(layout: PhotoLayout) {
        ui.ranges.text?.clear()
        model.setLayout(layout)
        prepare()
    }

    private fun showExportMenu() {
        val page = model.state.value.index + 1
        val title = source.kind.title
        val items = arrayOf("保存完整 PDF", "分享完整 PDF", "保存第 $page 页预览图（PNG）")
        MaterialAlertDialogBuilder(this).setTitle("导出").setItems(items) { _, i ->
            if (i == 2) exportPng.launch("${title}_第${page}页.png")
            else {
                val action = if (i == 0) "保存" else "分享"
                MaterialAlertDialogBuilder(this).setTitle("${action}完整 PDF？")
                    .setMessage("包含全部 ${model.state.value.total} 页。黑白模式、页码与份数只用于打印。")
                    .setNegativeButton("取消", null).setPositiveButton(action) { _, _ ->
                        if (i == 0) exportPdf.launch("$title.pdf")
                        else lifecycleScope.launch {
                            try {
                                startActivity(Intent.createChooser(model.share(title), "分享完整 PDF"))
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                Toast.makeText(this@PreviewActivity, "分享失败，请尝试保存 PDF", Toast.LENGTH_LONG).show()
                            }
                        }
                    }.show()
            }
        }.setNegativeButton("取消", null).show()
    }

    private fun promptNumber(title: String, action: String, value: Int, max: Int, apply: (Int) -> Unit) {
        val field = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            hint = "1 – $max"
            setText(value.toString())
            selectAll()
            gravity = android.view.Gravity.CENTER
        }
        val dialog = MaterialAlertDialogBuilder(this).setTitle(title).setView(field)
            .setPositiveButton(action, null).setNegativeButton("取消", null).show()
        dialog.getButton(-1).setOnClickListener {
            val n = field.text.toString().toIntOrNull()
            if (n == null || n !in 1..max) field.error = "请输入 1 到 $max 之间的数字"
            else {
                dialog.dismiss()
                apply(n)
            }
        }
    }

    private fun prepare(first: Boolean = false) =
        model.prepare(source, ui.landscape.isChecked, ui.fill.isChecked, first)

    private fun changeCopies(delta: Int) {
        val s = model.state.value
        model.state.value = s.copy(copies = (s.copies + delta).coerceIn(1, 99))
    }

    private fun show(s: PreviewState) = with(ui) {
        val ready = !s.loading && !s.sending && s.done == null
        loading.isVisible = s.loading || s.sending
        pageImage.setImageBitmap(s.page)
        pageImage.colorFilter = if (mono.isChecked) grayscale else null
        pageNum.text = when {
            s.loading -> "正在处理…"
            s.page == null -> "预览失败"
            else -> "${s.index + 1} / ${s.total}"
        }
        prev.isEnabled = ready && s.index > 0 && s.page != null
        next.isEnabled = ready && s.index + 1 < s.total && s.page != null
        pageNum.isEnabled = ready && s.total > 1
        sheetSize.text = "每页 ${model.layout.perSheet} 张 ▾"
        editPhotos.text = "整理 (${model.layout.photos.size})"
        rangeBox.isVisible = s.total > 1
        pageActions.isVisible = s.total > 1
        val selected = if (s.total < 2 || ranges.text.isNullOrBlank()) s.total else
            runCatching { parsePages(ranges.text.toString(), s.total).sumOf { it.last - it.first + 1 } }.getOrNull()
        copies.text = s.copies.toString()
        copies.contentDescription = "打印 ${s.copies} 份，点按修改"
        copies.isEnabled = ready
        sides.text = "${s.sides.label} ▾"
        sides.isEnabled = ready
        less.isEnabled = ready && s.copies > 1
        more.isEnabled = ready && s.copies < 99
        listOf(mono, landscape, fill, ranges, onlyPage, allPages, oddPages, evenPages, destination, editPhotos, addPhotos, sheetSize).forEach { it.isEnabled = ready }
        destination.text = s.done ?: s.error ?: "${model.store.printer}   ·   A4   ·   更换打印机 ›"
        destination.setTextColor(Color.parseColor(if (s.error != null) "#AC421D" else "#31566F"))
        pageImage.isEnabled = !s.loading && s.page != null
        export.isEnabled = ready && s.page != null
        submit.isEnabled = !s.sending && !s.loading
        submit.text = when {
            s.done != null -> "完成"
            s.sending -> "正在提交…"
            s.loading -> "正在准备…"
            s.page == null -> "重新生成预览"
            selected == null -> "请检查页码"
            else -> "确认打印   ·   $selected 页 × ${s.copies} 份"
        }
    }
}
