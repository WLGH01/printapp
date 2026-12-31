package com.home.wirelessprint.print

import java.io.*
import java.net.HttpURLConnection
import java.net.URI
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicInteger

const val DEFAULT_QUEUE = "ipp://192.168.3.200:631/printers/Samsung_M2020"

class PrinterAddress(input: String) {
    val http: URI
    val ipp: String
    init {
        val raw = input.trim()
        val uri = runCatching { URI(if ("://" in raw) raw else "ipp://$raw") }.getOrNull()
        require(uri?.host != null && uri.userInfo == null && uri.query == null && uri.fragment == null &&
            uri.scheme.lowercase() in listOf("ipp", "ipps", "http", "https") &&
            (uri.port == -1 || uri.port in 1..65535)) { "请输入有效的 IPP 或 HTTP 打印地址" }
        val tls = uri.scheme.lowercase() in listOf("https", "ipps")
        val path = uri.path.trimEnd('/').ifEmpty { "/printers/Samsung_M2020" }
        require(!path.contains("..") && !path.contains('\u0000')) { "请检查打印队列路径" }
        val port = if (uri.port != -1) uri.port else when (uri.scheme.lowercase()) {
            "http" -> 80
            "https" -> 443
            else -> 631
        }
        http = URI(if (tls) "https" else "http", null, uri.host, port, path, null, null)
        ipp = (if (tls) "ipps" else "ipp") + ":" + http.toASCIIString().substringAfter(':')
    }
}

fun parsePages(input: String, total: Int): List<IntRange> {
    if (input.isBlank()) return emptyList()
    if (input.trim() in listOf("奇数页", "偶数页")) {
        val first = if (input.trim() == "奇数页") 1 else 2
        require(total >= first) { "文档中没有对应的页码" }
        return (first..total step 2).map { it..it }
    }
    val message = "页码需在 1–$total 内，按升序输入，例如 1,3-5"
    var last = 0
    return input.replace('，', ',').split(',').map {
        val ends = it.trim().split('-')
        val start = ends.first().trim().toIntOrNull() ?: error(message)
        val end = ends.last().trim().toIntOrNull() ?: error(message)
        require(ends.size <= 2 && start > last && end in start..total) { message }
        last = end
        start..end
    }
}

enum class Sides(val label: String, val keyword: String?) {
    DEFAULT("跟随打印机", null),
    SINGLE("单面", "one-sided"),
    LONG_EDGE("双面 · 长边翻页", "two-sided-long-edge"),
    SHORT_EDGE("双面 · 短边翻页", "two-sided-short-edge")
}

data class PrintOptions(val copies: Int, val mono: Boolean, val pages: List<IntRange>, val exactSize: Boolean,
                        val sides: Sides = Sides.DEFAULT) {
    fun pageCount(total: Int) = if (pages.isEmpty()) total else pages.sumOf { it.last - it.first + 1 }
}

data class QueueState(val state: Int, val accepting: Boolean, val count: Int?, val formats: List<String>,
                      val colors: List<String>, val ranges: Int?, val sides: List<String>) {
    val problem get() = when {
        !accepting -> "队列已拒收任务"
        state == 5 -> "队列已暂停，请在 CUPS 恢复"
        state !in 3..4 -> "无法确认队列状态"
        formats.isNotEmpty() && "application/pdf" !in formats -> "此队列不支持 PDF，请使用 CUPS"
        else -> null
    }
}

class IppException(message: String) : IOException(message)
class UnconfirmedJob(cause: Exception) : IOException("未收到提交回执，请先核对打印队列，避免重复打印", cause)
data class Receipt(val id: Int?, val warning: Boolean)

private class Reply(val status: Int) {
    val fields = mutableMapOf<String, MutableList<ByteArray>>()
    fun strings(name: String) = fields[name].orEmpty().map { it.toString(Charsets.UTF_8) }
    fun number(name: String): Int? {
        val value = fields[name]?.firstOrNull() ?: return null
        return when (value.size) {
            1 -> value[0].toInt()
            4 -> ByteBuffer.wrap(value).int
            else -> null
        }
    }
}

// RFC 8010. Only PDF bytes follow the end-of-attributes delimiter, with no multipart wrapper.
private class Request(op: Int, val id: Int) {
    private val buffer = ByteArrayOutputStream()
    private val out = DataOutputStream(buffer)
    init {
        out.writeShort(0x0101)
        out.writeShort(op)
        out.writeInt(id)
        out.writeByte(1)
        text(0x47, "attributes-charset", "utf-8")
        text(0x48, "attributes-natural-language", "zh-cn")
    }
    private fun field(tag: Int, name: String, value: ByteArray) {
        out.writeByte(tag)
        out.writeShort(name.length) // IPP attribute names are ASCII
        out.writeBytes(name)
        out.writeShort(value.size)
        out.write(value)
    }
    fun text(tag: Int, name: String, value: String) = field(tag, name, value.toByteArray())
    fun integer(name: String, n: Int) = field(0x21, name, ByteBuffer.allocate(4).putInt(n).array())
    fun request(vararg names: String) = names.forEachIndexed { i, s ->
        text(0x44, if (i == 0) "requested-attributes" else "", s)
    }
    fun options(opts: PrintOptions, includeColor: Boolean) {
        out.writeByte(2)
        integer("copies", opts.copies)
        text(0x44, "media", "iso_a4_210x297mm")
        opts.sides.keyword?.let { text(0x44, "sides", it) }
        if (includeColor) text(0x44, "print-color-mode", if (opts.mono) "monochrome" else "color")
        if (opts.exactSize) text(0x44, "print-scaling", "none")
        opts.pages.forEachIndexed { i, range ->
            field(0x33, if (i == 0) "page-ranges" else "",
                ByteBuffer.allocate(8).putInt(range.first).putInt(range.last).array())
        }
    }
    fun bytes(): ByteArray {
        out.writeByte(3)
        return buffer.toByteArray()
    }
}

private fun parseReply(input: DataInputStream, expected: Int): Reply {
    val version = input.readUnsignedShort()
    val code = input.readUnsignedShort()
    if (version shr 8 !in 1..2 || input.readInt() != expected) throw IOException("IPP 回执无效")
    if (code > 0xff) throw IppException(when (code) {
        0x401, 0x402, 0x403 -> "权限不足，请检查 CUPS 访问设置"
        0x406, 0x407 -> "未找到队列或任务，请核对地址和任务号"
        0x40a -> "打印队列不支持 PDF"
        0x40b, 0x40e -> "队列不支持所选打印参数"
        0x506, 0x507 -> "队列暂时不接受任务"
        else -> "打印服务器拒绝请求 · IPP 0x${code.toString(16)}"
    })
    val reply = Reply(code)
    var name = ""
    var group = 0
    var remaining = 1024 * 1024
    fun readValue(): ByteArray {
        val size = input.readUnsignedShort()
        remaining -= size + 2
        if (remaining < 0) throw IOException("队列响应过大")
        return ByteArray(size).also { input.readFully(it) }
    }
    while (true) {
        if (--remaining < 0) throw IOException("队列响应过大")
        val tag = input.readUnsignedByte()
        if (tag == 3) return reply
        if (tag < 16) {
            group = tag
            name = ""
            continue
        }
        val key = readValue()
        if (key.isNotEmpty()) name = key.toString(Charsets.UTF_8)
        val value = readValue()
        if (group in listOf(2, 4) && tag >= 0x20) reply.fields.getOrPut(name) { mutableListOf() }.add(value)
    }
}

class IppClient(val address: PrinterAddress) {
    private companion object { val sequence = AtomicInteger() }

    private fun call(op: Int, file: File? = null, build: Request.() -> Unit): Reply {
        val list = op == 0x4002
        val req = Request(op, sequence.incrementAndGet()).apply {
            if (!list) text(0x45, "printer-uri", address.ipp)
            build()
        }
        val header = req.bytes()
        val url = if (list) address.http.resolve("/") else address.http
        val conn = url.toURL().openConnection() as HttpURLConnection
        var sent = false
        try {
            conn.apply {
                instanceFollowRedirects = false
                connectTimeout = 4500
                readTimeout = if (file == null) 6000 else 45000
                requestMethod = "POST"
                doOutput = true
                setRequestProperty("Content-Type", "application/ipp")
                setFixedLengthStreamingMode(header.size + (file?.length() ?: 0L))
            }
            conn.outputStream.buffered().use { out ->
                out.write(header)
                if (file != null) {
                    sent = true
                    file.inputStream().use { it.copyTo(out, 65536) }
                }
            }
            when (val code = conn.responseCode) {
                200 -> Unit
                401, 403 -> throw IppException("需要授权，请检查 CUPS 访问设置")
                404 -> throw IppException("未找到打印队列，请检查地址")
                else -> throw IOException("打印服务异常 · HTTP $code")
            }
            if (conn.contentType?.substringBefore(';')?.trim()?.lowercase() != "application/ipp")
                throw IOException("该地址未返回 IPP 数据")
            return DataInputStream(conn.inputStream.buffered()).use { parseReply(it, req.id) }
        } catch (e: IppException) {
            throw e
        } catch (e: Exception) {
            if (sent) throw UnconfirmedJob(e)
            if (e is java.net.SocketException || e is java.net.SocketTimeoutException || e is java.net.UnknownHostException)
                throw IOException("连接失败，请检查 Wi-Fi 和打印地址", e)
            throw e
        } finally {
            conn.disconnect()
        }
    }

    fun queues() = call(0x4002) { request("printer-name") }.strings("printer-name").distinct()

    fun status(): QueueState {
        val r = call(11) {
            request("printer-state", "printer-is-accepting-jobs", "queued-job-count",
                "document-format-supported", "print-color-mode-supported", "page-ranges-supported", "sides-supported")
        }
        return QueueState(r.number("printer-state") ?: 0, r.number("printer-is-accepting-jobs") == 1,
            r.number("queued-job-count"), r.strings("document-format-supported"),
            r.strings("print-color-mode-supported"), r.number("page-ranges-supported"), r.strings("sides-supported"))
    }

    fun submit(file: File, name: String, opts: PrintOptions): Receipt {
        require(opts.copies in 1..99 && file.length() > 0) { "请检查打印文件和份数" }
        val state = status()
        state.problem?.let { throw IppException(it) }
        if (opts.sides.keyword != null && opts.sides.keyword !in state.sides)
            throw IppException("队列未声明支持「${opts.sides.label}」，请选择其他方式或跟随打印机")
        if (opts.pages.isNotEmpty() && state.ranges != 1) throw IppException("队列未声明支持指定页码，已停止发送")
        if (!opts.mono && state.colors.isNotEmpty() && "color" !in state.colors)
            throw IppException("当前队列仅支持黑白，请切换颜色模式")
        val r = call(2, file) {
            text(0x42, "requesting-user-name", "wirelessprint")
            text(0x42, "job-name", name.take(60))
            text(0x49, "document-format", "application/pdf")
            options(opts, state.colors.isEmpty() || state.colors.size > 1)
        }
        return Receipt(r.number("job-id"), r.status != 0)
    }

    fun job(id: Int, cancel: Boolean = false): Int? = call(if (cancel) 8 else 9) {
        integer("job-id", id)
        text(0x42, "requesting-user-name", "wirelessprint")
        if (!cancel) request("job-state")
    }.number("job-state")
}
