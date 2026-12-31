package com.home.wirelessprint

import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.view.View
import android.widget.SeekBar
import android.widget.Toast
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts.*
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.IntentCompat
import androidx.core.view.*
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.home.wirelessprint.databinding.*
import com.home.wirelessprint.print.*
import com.home.wirelessprint.print.Record
import com.home.wirelessprint.scan.DocumentScanActivity
import kotlinx.coroutines.*
import java.net.URI

fun AppCompatActivity.insetContent(root: View) {
    val bars = SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT)
    enableEdgeToEdge(statusBarStyle = bars, navigationBarStyle = bars)
    setContentView(root)
    ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
        val area = insets.getInsets(WindowInsetsCompat.Type.systemBars() or
            WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.ime())
        v.updatePadding(area.left, area.top, area.right, area.bottom)
        insets
    }
}

private fun AppCompatActivity.message(text: String) = Toast.makeText(this, text, Toast.LENGTH_LONG).show()

private fun AppCompatActivity.choosePrinter(onSelected: () -> Unit) {
    val store = Store(this)
    val choices = store.printers()
    if (choices.isEmpty()) return configurePrinter(saved = onSelected)
    val labels = choices.mapIndexed { i, p ->
        (if (i == 0) "✓  " else "") + p.name + "\n" + p.address
    }.toTypedArray()
    val dialog = MaterialAlertDialogBuilder(this).setTitle("切换打印机")
        .setItems(labels) { _, i ->
            val target = choices[i]
            store.setPrinter(target.name, PrinterAddress(target.address))
            onSelected()
        }
        .setPositiveButton("新增", null)
        .setNegativeButton("取消", null)
    if (choices.size > 1) dialog.setNeutralButton("移除") { _, _ ->
        MaterialAlertDialogBuilder(this).setTitle("从本机移除打印机")
            .setItems(labels) { _, i ->
                MaterialAlertDialogBuilder(this).setTitle("移除「${choices[i].name}」？")
                    .setMessage("只移除本机保存的地址，不影响服务器上的队列。")
                    .setNegativeButton("取消", null)
                    .setPositiveButton("移除") { _, _ ->
                        store.removePrinter(choices[i].address)
                        onSelected()
                    }.show()
            }.show()
    }
    val picker = dialog.show()
    picker.getButton(-1).setOnClickListener {
        picker.dismiss()
        configurePrinter(true, onSelected)
    }
}

fun AppCompatActivity.configurePrinter(newPrinter: Boolean = false, saved: () -> Unit) {
    val store = Store(this)
    val ui = DialogServerConfigBinding.inflate(layoutInflater)
    ui.etPrinterLabel.setText(store.printer)
    ui.etServerUrl.setText(store.address?.ipp ?: store.prefs.getString("server_url", DEFAULT_QUEUE))
    val dialog = MaterialAlertDialogBuilder(this).setTitle("打印机设置").setView(ui.root)
        .setPositiveButton("保存", null).setNegativeButton("取消", null).show()
    fun resetForm() {
        ui.etPrinterLabel.text?.clear()
        ui.etServerUrl.text?.clear()
        ui.etServerUrl.error = null
        ui.etPrinterLabel.requestFocus()
    }
    if (newPrinter) resetForm()
    ui.add.setOnClickListener { resetForm() }
    ui.saved.text = "已保存 (${store.printers().size})"
    ui.saved.setOnClickListener {
        dialog.dismiss()
        choosePrinter(saved)
    }
    fun read() = runCatching { PrinterAddress(ui.etServerUrl.text.toString()) }
        .onFailure { ui.etServerUrl.error = it.message }.getOrNull()
    dialog.getButton(-1).setOnClickListener {
        val address = read() ?: return@setOnClickListener
        store.setPrinter(ui.etPrinterLabel.text.toString().trim(), address)
        dialog.dismiss()
        saved()
    }
    ui.openCups.setOnClickListener {
        val address = read() ?: return@setOnClickListener
        runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(address.http.resolve("/").toASCIIString()))) }
            .onFailure { message("无法打开浏览器") }
    }
    ui.findQueues.setOnClickListener {
        val address = read() ?: return@setOnClickListener
        ui.findQueues.isEnabled = false
        ui.findQueues.text = "正在读取…"
        lifecycleScope.launch {
            val result = runCatching { withContext(Dispatchers.IO) { IppClient(address).queues() } }
            if (!dialog.isShowing) return@launch
            ui.findQueues.isEnabled = true
            ui.findQueues.text = "查找服务器上的队列"
            val names = result.getOrNull().orEmpty()
            if (names.isEmpty()) {
                message(result.exceptionOrNull()?.message ?: "没有找到共享队列，请手动输入完整地址")
            } else {
                MaterialAlertDialogBuilder(this@configurePrinter).setTitle("选择打印队列")
                    .setItems(names.toTypedArray()) { _, index ->
                        val name = names[index]
                        ui.etPrinterLabel.setText(name.replace('_', ' '))
                        ui.etServerUrl.setText(URI(address.ipp).resolve("/printers/" + Uri.encode(name)).toString())
                    }.show()
            }
        }
    }
}

class MainActivity : AppCompatActivity() {
    private lateinit var ui: ActivityMainBinding
    private val store by lazy { Store(this) }
    private var probe: Job? = null
    private var monitor: Job? = null
    private val images = registerForActivityResult(GetMultipleContents()) {
        if (it.isNotEmpty()) Source(Kind.IMAGES, it).preview(this)
    }
    private val pdf = registerForActivityResult(OpenDocument()) {
        if (it != null) Source(Kind.PDF, listOf(it)).preview(this)
    }
    private var front: Uri? = null
    private var back: Uri? = null
    private var idUi: DialogIdCardBinding? = null
    private val pickFront = registerForActivityResult(GetContent()) {
        if (it != null) { front = it; updateId() }
    }
    private val pickBack = registerForActivityResult(GetContent()) {
        if (it != null) { back = it; updateId() }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ui = ActivityMainBinding.inflate(layoutInflater)
        insetContent(ui.root)
        if (savedInstanceState == null) lifecycleScope.launch(Dispatchers.IO) {
            val cutoff = System.currentTimeMillis() - 24 * 60 * 60 * 1000L
            for (folder in listOf(cacheDir, java.io.File(cacheDir, "captures"), java.io.File(cacheDir, "shared"))) {
                folder.listFiles()?.filter { file ->
                    file.isFile && file.lastModified() < cutoff &&
                        (file.name.startsWith("scan_") || file.name.startsWith("raw_scan_") ||
                            file.name.startsWith("preview_"))
                }?.forEach { it.delete() }
            }
        }
        with(ui) {
            btnServerConfig.setOnClickListener { configurePrinter(saved = ::refresh) }
            printerName.setOnClickListener { choosePrinter(::refresh) }
            btnRefreshStatus.setOnClickListener { refresh() }
            cardPrintImages.setOnClickListener { images.launch("image/*") }
            cardPrintPdf.setOnClickListener { pdf.launch(arrayOf("application/pdf")) }
            cardCameraPrint.setOnClickListener { startActivity(Intent(this@MainActivity, DocumentScanActivity::class.java)) }
            cardIdCardPrint.setOnClickListener { idCard() }
            cardPrintText.setOnClickListener { editor() }
            cardWebPrint.setOnClickListener { website() }
            cardTestPage.setOnClickListener { Source(Kind.TEST, text = store.address?.ipp.orEmpty()).preview(this@MainActivity) }
            tvClearHistory.setOnClickListener {
                MaterialAlertDialogBuilder(this@MainActivity).setTitle("清空本机记录？")
                    .setMessage("已提交的打印任务仍会继续。").setNegativeButton("返回", null)
                    .setPositiveButton("清空") { _, _ -> store.clear(); history() }.show()
            }
        }
        if (savedInstanceState == null) incoming(intent)
        else if (savedInstanceState.getBoolean("id")) {
            front = savedInstanceState.getString("front")?.let(Uri::parse)
            back = savedInstanceState.getString("back")?.let(Uri::parse)
            idCard()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean("id", idUi != null)
        outState.putString("front", front?.toString())
        outState.putString("back", back?.toString())
    }

    override fun onResume() {
        super.onResume()
        history()
        refresh()
    }

    override fun onPause() {
        monitor?.cancel()
        probe?.cancel()
        super.onPause()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        incoming(intent)
    }

    private fun refresh() {
        probe?.cancel()
        monitor?.cancel()
        val address = store.address
        ui.printerName.text = "${store.printer}  ▾"
        ui.tvServerAddress.text = address?.http?.authority ?: "请设置打印地址"
        ui.tvServerStatus.text = if (address == null) "地址无效" else "连接中…"
        ui.viewStatusDot.setBackgroundResource(R.drawable.dot_status_offline)
        if (address == null) return
        probe = lifecycleScope.launch {
            val start = SystemClock.elapsedRealtime()
            try {
                val result = withContext(Dispatchers.IO) { IppClient(address).status() }
                val time = SystemClock.elapsedRealtime() - start
                ui.tvServerStatus.text = result.problem ?: if (result.state == 4)
                    "处理中 · ${result.count ?: 1} 个任务" else "队列就绪 · $time ms"
                if (result.problem == null) ui.viewStatusDot.setBackgroundResource(R.drawable.dot_status_online)
                monitorJobs(address)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                ui.tvServerStatus.text = if (e is IppException) e.message else "离线 · 检查网络或地址"
            }
        }
    }

    // Only poll jobs on the active queue while this screen is visible.
    private fun monitorJobs(address: PrinterAddress) {
        monitor?.cancel()
        monitor = lifecycleScope.launch {
            val client = IppClient(address)
            val unavailable = mutableSetOf<Int>()
            while (isActive) {
                val active = store.history().filter {
                    it.queue == address.ipp && it.id > 0 && !it.finished && it.id !in unavailable
                }
                if (active.isEmpty()) break
                for (job in active) {
                    try {
                        val status = withContext(Dispatchers.IO) { client.job(job.id) }
                        if (status == null) unavailable.add(job.id)
                        else if (store.update(job, status)) history()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: IppException) {
                        unavailable.add(job.id)
                    } catch (_: Exception) {
                        return@launch
                    }
                }
                delay(5000)
            }
        }
    }

    private fun history() {
        val jobs = store.history()
        ui.tvClearHistory.isVisible = jobs.isNotEmpty()
        ui.historyRows.removeAllViews()
        if (jobs.isEmpty()) {
            val row = RowJobBinding.inflate(layoutInflater, ui.historyRows, true)
            row.jobName.text = "还没有打印任务"
            row.jobDetail.text = "从微信、相册或文件管理器分享至「无线打印」，即可预览并打印。"
        }
        jobs.forEach { job ->
            val row = RowJobBinding.inflate(layoutInflater, ui.historyRows, true)
            row.jobName.text = job.label
            row.jobDetail.text = job.detail
            if (job.id > 0) {
                row.jobAction.text = "${job.status}\n#${job.id}  ›"
                row.root.setOnClickListener { query(job) }
            }
        }
    }

    private fun query(job: Record, cancel: Boolean = false) {
        lifecycleScope.launch {
            try {
                val state = withContext(Dispatchers.IO) { IppClient(PrinterAddress(job.queue)).job(job.id, cancel) }
                if (cancel) {
                    message("队列已接受取消请求")
                    refresh()
                    return@launch
                }
                if (state != null && store.update(job, state)) history()
                val status = if (state != null && state in 3..9) job.copy(state = state).status else "状态未知"
                val dialog = MaterialAlertDialogBuilder(this@MainActivity)
                    .setTitle("任务 #${job.id} · $status").setMessage("${job.label}\n${job.detail}\n${job.queue}")
                    .setPositiveButton("关闭", null)
                if (state != null && state in 3..6) dialog.setNegativeButton("取消打印") { _, _ ->
                    MaterialAlertDialogBuilder(this@MainActivity).setTitle("取消任务 #${job.id}？")
                        .setNegativeButton("返回", null).setPositiveButton("确认取消") { _, _ -> query(job, true) }.show()
                }
                dialog.show()
            } catch (e: Exception) { message(e.message ?: "任务查询失败") }
        }
    }

    private fun updateId() {
        if (front != null) idUi?.btnPickIdFront?.text = "正面已选  ·  重新选择"
        if (back != null) idUi?.btnPickIdBack?.text = "反面已选  ·  重新选择"
    }

    private fun idCard() {
        val form = DialogIdCardBinding.inflate(layoutInflater)
        idUi = form
        updateId()
        form.btnPickIdFront.setOnClickListener { pickFront.launch("image/*") }
        form.btnPickIdBack.setOnClickListener { pickBack.launch("image/*") }
        val dialog = MaterialAlertDialogBuilder(this).setTitle("身份证拼版").setView(form.root)
            .setNegativeButton("取消", null).setPositiveButton("预览", null)
            .setOnDismissListener { front = null; back = null; idUi = null }.show()
        dialog.getButton(-1).setOnClickListener {
            val files = listOfNotNull(front, back)
            if (files.size != 2) message("请先选择正面和反面照片")
            else { Source(Kind.ID, files).preview(this); dialog.dismiss() }
        }
    }

    private fun editor(text: String = "") {
        val form = DialogTextPrintBinding.inflate(layoutInflater)
        form.etPrintContent.setText(text)
        form.seekFontSize.apply {
            max = 16
            progress = 4
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar, n: Int, user: Boolean) { form.tvFontSizeLabel.text = "字号  ${10+n} pt" }
                override fun onStartTrackingTouch(bar: SeekBar) = Unit
                override fun onStopTrackingTouch(bar: SeekBar) = Unit
            })
        }
        val dialog = MaterialAlertDialogBuilder(this).setTitle("文字备忘").setView(form.root)
            .setNegativeButton("关闭", null).setPositiveButton("预览", null).show()
        dialog.getButton(-1).setOnClickListener {
            val title = form.etPrintTitle.text.toString().trim()
            val body = form.etPrintContent.text.toString().trim()
            when {
                body.isBlank() && title.isBlank() -> form.etPrintContent.error = "请输入内容"
                body.length + title.length > 50000 -> form.etPrintContent.error = "内容超过 5 万字，请分段打印"
                else -> Source(Kind.TEXT, text = body, title = title, size = 10 + form.seekFontSize.progress,
                    center = form.switchCenterAlign.isChecked, footer = form.switchDateFooter.isChecked).preview(this)
            }
        }
    }

    private fun website(text: String = "") {
        val form = DialogWebPrintBinding.inflate(layoutInflater)
        form.etWebUrl.setText(text)
        val dialog = MaterialAlertDialogBuilder(this).setTitle("网页打印").setView(form.root)
            .setNegativeButton("取消", null).setPositiveButton("加载预览", null).show()
        dialog.getButton(-1).setOnClickListener {
            val raw = form.etWebUrl.text.toString().trim()
            val url = Uri.parse(if ("://" in raw) raw else "https://$raw")
            if (url.scheme !in listOf("http", "https") || url.host.isNullOrBlank() || url.userInfo != null)
                form.etWebUrl.error = "请输入有效的网页地址"
            else { Source(Kind.WEB, text = url.toString()).preview(this); dialog.dismiss() }
        }
    }

    private fun incoming(intent: Intent) {
        val mime = intent.type.orEmpty().lowercase()
        when (intent.action) {
            Intent.ACTION_VIEW -> intent.data?.let { route(it, mime) }
            Intent.ACTION_SEND -> {
                val file = IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)
                if (file != null) return route(file, mime)
                val text = intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()?.trim().orEmpty()
                if (text.startsWith("http://") || text.startsWith("https://")) website(text)
                else if (text.isNotEmpty()) editor(text)
            }
            Intent.ACTION_SEND_MULTIPLE -> {
                val files = IntentCompat.getParcelableArrayListExtra(intent, Intent.EXTRA_STREAM, Uri::class.java).orEmpty()
                if (files.size == 1) route(files.first(), mime)
                else if (files.isNotEmpty() && files.all(::externalContent)) Source(Kind.IMAGES, files).preview(this)
                else message("请分享可读取的图片")
            }
        }
    }

    private fun externalContent(uri: Uri) = uri.scheme == "content" && uri.authority != "$packageName.fileprovider"

    private fun route(uri: Uri, mime: String) {
        if (!externalContent(uri)) return message("无法读取该文件，请从应用内选择")
        lifecycleScope.launch {
            try {
                val type = withContext(Dispatchers.IO) {
                    val kind = contentResolver.getType(uri)?.lowercase() ?: mime
                    val path = uri.lastPathSegment.orEmpty().lowercase()
                    when {
                        "pdf" in kind || "pdf" in mime || path.endsWith(".pdf") -> Kind.PDF
                        kind.startsWith("image/") || mime.startsWith("image/") -> Kind.IMAGES
                        kind.startsWith("text/") || path.endsWith(".txt") -> Kind.TEXT
                        else -> {
                            val bytes = ByteArray(4)
                            contentResolver.openInputStream(uri)?.use { it.read(bytes) }
                            if (String(bytes) == "%PDF") Kind.PDF else Kind.IMAGES
                        }
                    }
                }
                when (type) {
                    Kind.PDF -> Source(type, listOf(uri)).preview(this@MainActivity)
                    Kind.IMAGES -> MaterialAlertDialogBuilder(this@MainActivity).setTitle("选择图片处理方式")
                        .setItems(arrayOf("照片打印", "扫描增强与裁切")) { _, index ->
                            if (index == 0) Source(type, listOf(uri)).preview(this@MainActivity)
                            else startActivity(Intent(this@MainActivity, DocumentScanActivity::class.java).setData(uri))
                        }.show()
                    Kind.TEXT -> {
                        val body = withContext(Dispatchers.IO) {
                            contentResolver.openInputStream(uri)!!.bufferedReader().use { reader ->
                                val chars = CharArray(50001)
                                var n = 0
                                while (n < chars.size) {
                                    val count = reader.read(chars, n, chars.size - n)
                                    if (count < 0) break
                                    n += count
                                }
                                String(chars, 0, n)
                            }
                        }
                        if (body.length > 50000) message("内容超过 5 万字，请分段打印") else editor(body)
                    }
                    else -> Unit
                }
            } catch (_: Exception) { message("无法读取文件，请重新选择") }
        }
    }
}
