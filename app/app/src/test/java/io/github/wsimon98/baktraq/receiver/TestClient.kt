package io.github.wsimon98.baktraq.receiver

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.InputStream
import java.net.Socket
import java.util.Base64
import kotlin.random.Random

/** A tiny websocket client for tests: masked frames, as a gadget sends them. */
class TestClient private constructor(val socket: Socket, val ins: InputStream, val status: Int, val headers: Map<String, String>) {
    class Frame(val fin: Boolean, val op: Int, val data: ByteArray) {
        val text: String get() = String(data, Charsets.UTF_8)
    }

    private val out = socket.getOutputStream()

    fun sendFrame(op: Int, data: ByteArray, fin: Boolean = true) {
        val b = ByteArrayOutputStream()
        b.write((if (fin) 0x80 else 0) or op)
        when {
            data.size < 126 -> b.write(0x80 or data.size)
            data.size < 65536 -> { b.write(0x80 or 126); b.write(data.size shr 8); b.write(data.size) }
            else -> { b.write(0x80 or 127); for (s in 56 downTo 0 step 8) b.write((data.size.toLong() shr s).toInt()) }
        }
        val mask = Random.nextBytes(4)
        b.write(mask)
        b.write(ByteArray(data.size) { (data[it].toInt() xor mask[it and 3].toInt()).toByte() })
        out.write(b.toByteArray()); out.flush()
    }

    fun text(s: String) = sendFrame(1, s.toByteArray())
    fun binary(d: ByteArray) = sendFrame(2, d)

    /** The next frame from the server, or null when the connection ends. */
    fun read(): Frame? = try {
        val b0 = ins.read(); if (b0 < 0) throw EOFException()
        val b1 = ins.read(); if (b1 < 0) throw EOFException()
        var len = (b1 and 0x7f).toLong()
        if (len == 126L) len = ((ins.read() shl 8) or ins.read()).toLong()
        else if (len == 127L) { len = 0; repeat(8) { len = (len shl 8) or ins.read().toLong() } }
        val d = ByteArray(len.toInt())
        var o = 0
        while (o < d.size) { val r = ins.read(d, o, d.size - o); if (r < 0) throw EOFException(); o += r }
        Frame(b0 and 0x80 != 0, b0 and 0x0f, d)
    } catch (e: Exception) { null }

    /** The next text frame (skipping pings), or null. */
    fun readText(): String? {
        while (true) {
            val f = read() ?: return null
            if (f.op == 1) return f.text
            if (f.op == 8) return null
        }
    }

    fun drop() = socket.close()

    companion object {
        fun connect(port: Int, key: String?, path: String = "/record/"): TestClient {
            val s = Socket("127.0.0.1", port)
            s.soTimeout = 10_000
            val wsKey = Base64.getEncoder().encodeToString(Random.nextBytes(16))
            val req = StringBuilder("GET $path HTTP/1.1\r\nHost: 127.0.0.1:$port\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n" +
                "Sec-WebSocket-Key: $wsKey\r\nSec-WebSocket-Version: 13\r\n")
            if (key != null) req.append("Authorization: Bearer $key\r\n")
            req.append("\r\n")
            s.getOutputStream().write(req.toString().toByteArray()); s.getOutputStream().flush()
            val ins = BufferedInputStream(s.getInputStream())
            val (status, headers) = readHead(ins)
            if (status == 101) check(headers["sec-websocket-accept"] == WsServer.acceptKey(wsKey)) { "Wrong accept key" }
            return TestClient(s, ins, status, headers)
        }

        /** A plain HTTP GET; returns status and body. */
        fun get(port: Int, path: String): Pair<Int, String> {
            Socket("127.0.0.1", port).use { s ->
                s.soTimeout = 10_000
                s.getOutputStream().write("GET $path HTTP/1.1\r\nHost: x\r\n\r\n".toByteArray())
                val ins = BufferedInputStream(s.getInputStream())
                val (status, headers) = readHead(ins)
                val n = headers["content-length"]?.toInt() ?: 0
                val b = ByteArray(n); var o = 0
                while (o < n) { val r = ins.read(b, o, n - o); if (r < 0) break; o += r }
                return status to String(b, 0, o)
            }
        }

        private fun readHead(ins: InputStream): Pair<Int, Map<String, String>> {
            val lines = ArrayList<String>()
            val line = StringBuilder()
            while (true) {
                val b = ins.read(); if (b < 0) break
                if (b == '\n'.code) {
                    val l = line.toString().trimEnd('\r'); line.setLength(0)
                    if (l.isEmpty()) break
                    lines += l
                } else line.append(b.toChar())
            }
            val status = lines.firstOrNull()?.split(' ')?.getOrNull(1)?.toIntOrNull() ?: -1
            val headers = lines.drop(1).associate { it.substringBefore(':').trim().lowercase() to it.substringAfter(':').trim() }
            return status to headers
        }
    }
}

/** Reads an Ogg file back, checking every page's checksum with its own (bitwise) CRC. */
object OggReader {
    class Page(val flags: Int, val granule: Long, val serial: Int, val seq: Int, val crcOk: Boolean, val packets: List<ByteArray>)

    private fun crc(data: ByteArray): Int {
        var c = 0
        for (b in data) {
            c = c xor ((b.toInt() and 0xff) shl 24)
            repeat(8) { c = if (c and 0x80000000.toInt() != 0) (c shl 1) xor 0x04C11DB7 else c shl 1 }
        }
        return c
    }

    fun pages(bytes: ByteArray): List<Page> {
        val out = ArrayList<Page>()
        var pos = 0
        var partial = ByteArrayOutputStream()
        while (pos < bytes.size) {
            check(String(bytes, pos, 4, Charsets.US_ASCII) == "OggS") { "No page at $pos" }
            val nseg = bytes[pos + 26].toInt() and 0xff
            val lace = (0 until nseg).map { bytes[pos + 27 + it].toInt() and 0xff }
            val len = 27 + nseg + lace.sum()
            val page = bytes.copyOfRange(pos, pos + len)
            val want = le32(page, 22)
            for (k in 22..25) page[k] = 0
            val packets = ArrayList<ByteArray>()
            var o = 27 + nseg
            for (l in lace) {
                partial.write(bytes, pos + o, l); o += l
                if (l < 255) { packets += partial.toByteArray(); partial = ByteArrayOutputStream() }
            }
            out += Page(bytes[pos + 5].toInt(), le64(bytes, pos + 6), le32(bytes, pos + 14), le32(bytes, pos + 18),
                crc(page) == want, packets)
            pos += len
        }
        return out
    }

    private fun le32(b: ByteArray, o: Int) =
        (b[o].toInt() and 0xff) or ((b[o + 1].toInt() and 0xff) shl 8) or ((b[o + 2].toInt() and 0xff) shl 16) or (b[o + 3].toInt() shl 24)

    private fun le64(b: ByteArray, o: Int) = (le32(b, o).toLong() and 0xffffffffL) or (le32(b, o + 4).toLong() shl 32)
}
