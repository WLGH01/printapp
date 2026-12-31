package com.home.wirelessprint.print

import java.net.ServerSocket
import java.net.SocketException
import kotlin.concurrent.thread
import org.junit.Assert.*
import org.junit.Test
import java.io.*
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.util.concurrent.CopyOnWriteArrayList

class IppClientTest {
    @Test fun addresses() {
        assertEquals(DEFAULT_QUEUE, PrinterAddress("http://192.168.3.200:631").ipp)
        assertEquals(DEFAULT_QUEUE, PrinterAddress("192.168.3.200").ipp)
        assertEquals("https://server:631/ipp/print", PrinterAddress("ipps://server/ipp/print").http.toString())
        assertEquals("http://host:890/printers/name", PrinterAddress("host:890/printers/name/").http.toString())
        listOf("file:///etc", "http://bad host", "http://host:65599", "ipp://user:pwd@host", "ipp://host?q=1").forEach {
            assertThrows(IllegalArgumentException::class.java) { PrinterAddress(it) }
        }
    }

    @Test fun oddAndEvenSelection() {
        assertEquals(listOf(1..1, 3..3, 5..5), parsePages("奇数页", 5))
        assertEquals(listOf(2..2, 4..4), parsePages("偶数页", 5))
        assertEquals(6..6, parsePages("偶数页", 6).last())
        assertThrows(IllegalArgumentException::class.java) { parsePages("偶数页", 1) }
    }

    @Test fun ranges() {
        assertEquals(listOf(1..1, 3..5, 9..9), parsePages("1， 3-5,9", 9))
        assertTrue(parsePages(" ", 2).isEmpty())
        for (s in listOf("0", "5-", "1-6", "2-1", "1,1", "3,1", "1,,2", "1-2-3", "-4"))
            assertTrue(runCatching { parsePages(s, 5) }.isFailure)
    }

    private fun DataOutputStream.field(tag: Int, name: String, bytes: ByteArray) {
        writeByte(tag)
        writeUTF(name)
        writeShort(bytes.size)
        write(bytes)
    }
    private fun int(n: Int) = ByteBuffer.allocate(4).putInt(n).array()

    private fun server(status: Int = 0, accepting: Boolean = true, invalidId: Boolean = false,
                       sides: List<String> = emptyList(),
                       test: (IppClient, List<ByteArray>) -> Unit) {
        val requests = CopyOnWriteArrayList<ByteArray>()
        val http = ServerSocket().apply { bind(InetSocketAddress("127.0.0.1", 0)) }
        fun respond(socket: java.net.Socket) {
            val stream = DataInputStream(socket.getInputStream())
            var length = 0
            while (true) {
                @Suppress("DEPRECATION")
                val line = stream.readLine() ?: return
                if (line.isEmpty()) break
                if (line.startsWith("Content-Length:", true)) length = line.substringAfter(":").trim().toInt()
            }
            val bytes = ByteArray(length).also { stream.readFully(it) }
            requests.add(bytes)
            val input = DataInputStream(bytes.inputStream())
            input.readShort()
            val op = input.readUnsignedShort()
            val id = input.readInt()
            val buffer = ByteArrayOutputStream()
            DataOutputStream(buffer).use {
                it.writeShort(0x0101)
                it.writeShort(status)
                it.writeInt(if (invalidId && op == 2) id + 1 else id)
                it.writeByte(1)
                it.field(0x47, "attributes-charset", "utf-8".toByteArray())
                it.field(0x48, "attributes-natural-language", "en".toByteArray())
                if (op == 11 || op == 0x4002) {
                    it.writeByte(4)
                    it.field(0x23, "printer-state", int(3))
                    it.field(0x22, "printer-is-accepting-jobs", byteArrayOf(if (accepting) 1 else 0))
                    it.field(0x22, "page-ranges-supported", byteArrayOf(1))
                    sides.forEachIndexed { i, mode ->
                        it.field(0x44, if (i == 0) "sides-supported" else "", mode.toByteArray())
                    }
                    it.field(0x49, "document-format-supported", "image/png".toByteArray())
                    it.field(0x49, "", "application/pdf".toByteArray())
                    it.field(0x42, "printer-name", "Samsung".toByteArray())
                    it.writeByte(4)
                    it.field(0x42, "printer-name", "Office".toByteArray())
                } else {
                    it.writeByte(2)
                    it.field(0x21, "job-id", int(987))
                    it.field(0x23, "job-state", int(if (op == 8) 7 else 5))
                }
                it.writeByte(3)
            }
            socket.getOutputStream().use {
                it.write(("HTTP/1.1 200 OK\r\nContent-Type: application/ipp\r\n" +
                    "Content-Length: ${buffer.size()}\r\nConnection: close\r\n\r\n").toByteArray())
                buffer.writeTo(it)
            }
        }
        val worker = thread(isDaemon = true) {
            try { while (!http.isClosed) http.accept().use(::respond) }
            catch (e: SocketException) { if (!http.isClosed) throw e }
        }
        try { test(IppClient(PrinterAddress("127.0.0.1:${http.localPort}/printers/test")), requests) }
        finally { http.close(); worker.join(1000) }
    }

    private fun print(client: IppClient, sides: Sides = Sides.DEFAULT): Receipt {
        val file = File.createTempFile("job-", ".pdf")
        try {
            file.writeText("%PDF-test")
            return client.submit(file, "中文打印", PrintOptions(3, true, listOf(1..1, 3..4), true, sides))
        } finally { file.delete() }
    }

    @Test fun roundTrip() = server { client, requests ->
        assertEquals(listOf("Samsung", "Office"), client.queues())
        assertEquals(Receipt(987, false), print(client))
        val body = requests.last()
        val data = String(body, Charsets.ISO_8859_1)
        assertTrue(data.endsWith("\u0003%PDF-test"))
        assertTrue(data.contains("copies\u0000\u0004\u0000\u0000\u0000\u0003"))
        assertTrue(data.contains("print-scaling"))
        assertTrue(data.contains("monochrome"))
        assertFalse(data.contains("sides"))
        assertTrue(data.contains("page-ranges\u0000\b" +
            String(int(1) + int(1) + byteArrayOf(0x33,0,0,0,8) + int(3) + int(4), Charsets.ISO_8859_1)))
        assertEquals(5, client.job(987))
        assertEquals(7, client.job(987, cancel = true))
        assertEquals(listOf(0x4002, 11, 2, 9, 8), requests.map { ByteBuffer.wrap(it).getShort(2).toInt() })
    }

    @Test fun explicitSidesRequireSupport() = server(sides = listOf("one-sided", "two-sided-long-edge")) { client, requests ->
        assertThrows(IppException::class.java) { print(client, Sides.SHORT_EDGE) }
        assertEquals(1, requests.size)
        assertTrue(requests.single().toString(Charsets.ISO_8859_1).contains("sides-supported"))
        print(client, Sides.LONG_EDGE)
        assertTrue(requests.last().toString(Charsets.ISO_8859_1).contains("sides\u0000\u0013two-sided-long-edge"))
        print(client, Sides.SINGLE)
        assertTrue(requests.last().toString(Charsets.ISO_8859_1).contains("sides\u0000\u0009one-sided"))
    }

    @Test fun refusedQueueNeverReceivesDocument() = server(accepting = false) { client, requests ->
        assertThrows(IppException::class.java) { print(client) }
        assertEquals(1, requests.size)
    }

    @Test fun ippErrorEvenOnHttp200() = server(status = 0x0406) { client, _ ->
        assertThrows(IppException::class.java) { client.status() }
    }

    @Test fun noRetryWhenReceiptInvalid() = server(invalidId = true) { client, requests ->
        assertThrows(UnconfirmedJob::class.java) { print(client) }
        assertEquals(2, requests.size)
    }
}
