package io.github.wsimon98.baktraq.receiver

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.security.MessageDigest
import java.util.Base64
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger

/** One HTTP request as it arrived. Header names are lower case. */
class HttpRequest(val method: String, val target: String, val headers: Map<String, String>) {
    /** The path without its query. */
    val path: String get() = target.substringBefore('?')
    fun header(name: String): String = headers[name.lowercase()] ?: ""
}

/** What to do with a request: answer it as plain HTTP, or accept it as a websocket. */
sealed class Decision {
    class Answer(val status: Int, val body: String, val contentType: String = "application/json") : Decision()
    class Accept(val listener: WsListener) : Decision()
}

/** Called on the connection's own thread, in order. */
interface WsListener {
    fun onOpen(ws: WsConnection) {}
    fun onText(ws: WsConnection, text: String) {}
    fun onBinary(ws: WsConnection, data: ByteArray) {}
    /** Always called once at the end, however the connection ended. */
    fun onClose(ws: WsConnection) {}
}

class WsConnection internal constructor(private val socket: Socket, private val out: OutputStream) {
    @Volatile var closed = false
        private set

    fun sendText(text: String) = send(OP_TEXT, text.toByteArray(Charsets.UTF_8))

    /** Send a close frame and end the connection. */
    fun close(code: Int = 1000) {
        if (closed) return
        runCatching { send(OP_CLOSE, byteArrayOf((code shr 8).toByte(), code.toByte())) }
        closed = true
        runCatching { socket.close() }
    }

    internal fun abort() { closed = true; runCatching { socket.close() } }

    @Synchronized
    internal fun send(op: Int, payload: ByteArray) {
        if (closed) throw SocketException("Closed")
        val head = ByteArrayOutputStream(10)
        head.write(0x80 or op)
        when {
            payload.size < 126 -> head.write(payload.size)
            payload.size < 65536 -> { head.write(126); head.write(payload.size shr 8); head.write(payload.size) }
            else -> { head.write(127); for (s in 56 downTo 0 step 8) head.write((payload.size.toLong() shr s).toInt()) }
        }
        out.write(head.toByteArray())
        out.write(payload)
        out.flush()
    }

    companion object {
        internal const val OP_CONT = 0
        internal const val OP_TEXT = 1
        internal const val OP_BINARY = 2
        internal const val OP_CLOSE = 8
        internal const val OP_PING = 9
        internal const val OP_PONG = 10
    }
}

/**
 * A small HTTP/1.1 + websocket (RFC 6455) server on a plain [ServerSocket], one thread per connection.
 * [decide] sees every request and says whether to answer it or accept it as a websocket.
 * Messages over [maxMessage] bytes end the connection.
 */
class WsServer(
    private val port: Int,
    private val decide: (HttpRequest) -> Decision,
    private val bind: InetAddress? = null,
    private val maxMessage: Int = 64 * 1024,
    private val maxConnections: Int = 8,
    /** With no frame for this long the server pings; with none for twice this long it hangs up. */
    private val idleMs: Int = 30_000,
) {
    private var server: ServerSocket? = null
    private val sockets = Collections.synchronizedSet(HashSet<Socket>())
    private val open = AtomicInteger()
    private val counter = AtomicInteger()

    /** The port actually listened on (useful when started with port 0). */
    val localPort: Int get() = server?.localPort ?: -1

    /** Throws an IOException if the port cannot be opened. */
    fun start() {
        check(server == null) { "Already started" }
        val s = ServerSocket()
        s.reuseAddress = true
        s.bind(InetSocketAddress(bind, port), 16)
        server = s
        Thread({ acceptLoop(s) }, "ws-accept").apply { isDaemon = true; start() }
    }

    fun stop() {
        runCatching { server?.close() }
        server = null
        synchronized(sockets) { sockets.toList() }.forEach { runCatching { it.close() } }
    }

    private fun acceptLoop(s: ServerSocket) {
        while (!s.isClosed) {
            val c = try { s.accept() } catch (e: IOException) { break }
            if (open.incrementAndGet() > maxConnections) {
                open.decrementAndGet()
                runCatching {
                    c.soTimeout = 2_000
                    answer(c.getOutputStream(), 503, "{\"error\":\"Busy\"}", "application/json")
                    c.close()
                }
                continue
            }
            sockets += c
            Thread({
                try { serve(c) } catch (_: Throwable) { } finally {
                    sockets -= c; open.decrementAndGet(); runCatching { c.close() }
                }
            }, "ws-conn-" + counter.incrementAndGet()).apply { isDaemon = true; start() }
        }
    }

    private fun serve(c: Socket) {
        c.tcpNoDelay = true
        c.soTimeout = 10_000
        val ins = BufferedInputStream(c.getInputStream())
        val out = c.getOutputStream()
        val req = readRequest(ins) ?: run { answer(out, 400, "{\"error\":\"Bad request\"}", "application/json"); return }
        when (val d = decide(req)) {
            is Decision.Answer -> answer(out, d.status, d.body, d.contentType)
            is Decision.Accept -> {
                val key = req.header("sec-websocket-key").trim()
                val upgrade = req.header("upgrade").equals("websocket", ignoreCase = true) &&
                    req.header("connection").split(',').any { it.trim().equals("upgrade", ignoreCase = true) }
                if (req.method != "GET" || !upgrade || key.isEmpty()) {
                    answer(out, 400, "{\"error\":\"Expected a websocket\"}", "application/json"); return
                }
                if (req.header("sec-websocket-version").trim().let { it.isNotEmpty() && it != "13" }) {
                    out.write(("HTTP/1.1 426 Upgrade Required\r\nSec-WebSocket-Version: 13\r\nContent-Length: 0\r\n" +
                        "Connection: close\r\n\r\n").toByteArray()); out.flush(); return
                }
                out.write(("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n" +
                    "Sec-WebSocket-Accept: ${acceptKey(key)}\r\n\r\n").toByteArray(Charsets.US_ASCII))
                out.flush()
                val ws = WsConnection(c, out)
                runWebsocket(ins, ws, d.listener, c)
            }
        }
    }

    private fun runWebsocket(ins: InputStream, ws: WsConnection, l: WsListener, c: Socket) {
        c.soTimeout = idleMs
        var pinged = false
        var msgOp = -1
        val msg = ByteArrayOutputStream()
        try {
            l.onOpen(ws)
            while (!ws.closed) {
                val b0 = try { ins.read() } catch (e: SocketTimeoutException) {
                    if (pinged) break
                    pinged = true
                    ws.send(WsConnection.OP_PING, ByteArray(0))
                    continue
                }
                if (b0 < 0) break
                pinged = false
                val fin = b0 and 0x80 != 0
                if (b0 and 0x70 != 0) { ws.close(1002); break }          // no extensions were agreed
                val op = b0 and 0x0f
                val b1 = readByte(ins)
                if (b1 and 0x80 == 0) { ws.close(1002); break }          // client frames must be masked
                var len = (b1 and 0x7f).toLong()
                if (len == 126L) len = ((readByte(ins) shl 8) or readByte(ins)).toLong()
                else if (len == 127L) { len = 0; repeat(8) { len = (len shl 8) or readByte(ins).toLong() } }
                val control = op >= 8
                if (control && (len > 125 || !fin)) { ws.close(1002); break }
                if (len < 0 || len > maxMessage || (!control && msg.size() + len > maxMessage)) { ws.close(1009); break }
                val mask = ByteArray(4).also { readFully(ins, it) }
                val data = ByteArray(len.toInt()).also { readFully(ins, it) }
                for (k in data.indices) data[k] = (data[k].toInt() xor mask[k and 3].toInt()).toByte()
                when (op) {
                    WsConnection.OP_PING -> ws.send(WsConnection.OP_PONG, data)
                    WsConnection.OP_PONG -> {}
                    WsConnection.OP_CLOSE -> {
                        val code = if (data.size >= 2) ((data[0].toInt() and 0xff) shl 8) or (data[1].toInt() and 0xff) else 1000
                        ws.close(if (code in 1000..4999) code else 1000)
                    }
                    WsConnection.OP_TEXT, WsConnection.OP_BINARY -> {
                        if (msgOp >= 0) { ws.close(1002); break }         // a new message inside a fragmented one
                        if (fin) deliver(ws, l, op, data)
                        else { msgOp = op; msg.reset(); msg.write(data) }
                    }
                    WsConnection.OP_CONT -> {
                        if (msgOp < 0) { ws.close(1002); break }
                        msg.write(data)
                        if (fin) { deliver(ws, l, msgOp, msg.toByteArray()); msgOp = -1; msg.reset() }
                    }
                    else -> { ws.close(1002); break }
                }
            }
        } catch (_: IOException) {
        } finally {
            ws.abort()
            l.onClose(ws)
        }
    }

    private fun deliver(ws: WsConnection, l: WsListener, op: Int, data: ByteArray) {
        if (op == WsConnection.OP_TEXT) l.onText(ws, String(data, Charsets.UTF_8)) else l.onBinary(ws, data)
    }

    companion object {
        private const val GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"

        fun acceptKey(key: String): String =
            Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-1").digest((key + GUID).toByteArray(Charsets.US_ASCII)))

        private fun readByte(ins: InputStream): Int {
            val b = ins.read()
            if (b < 0) throw EOFException()
            return b
        }

        private fun readFully(ins: InputStream, b: ByteArray) {
            var o = 0
            while (o < b.size) {
                val r = ins.read(b, o, b.size - o)
                if (r < 0) throw EOFException()
                o += r
            }
        }

        /** Reads the request line and headers (up to 16 KB). The body, if any, is ignored. */
        private fun readRequest(ins: InputStream): HttpRequest? {
            val lines = ArrayList<String>()
            val line = StringBuilder()
            var total = 0
            while (true) {
                val b = ins.read()
                if (b < 0) return null
                if (++total > 16 * 1024) return null
                if (b == '\n'.code) {
                    val s = line.toString().trimEnd('\r')
                    line.setLength(0)
                    if (s.isEmpty()) { if (lines.isEmpty()) continue else break }
                    lines += s
                } else line.append(b.toChar())
            }
            val first = lines[0].split(' ')
            if (first.size < 3 || !first[2].startsWith("HTTP/1.")) return null
            val headers = HashMap<String, String>()
            for (h in lines.drop(1)) {
                val i = h.indexOf(':')
                if (i > 0) headers[h.substring(0, i).trim().lowercase()] = h.substring(i + 1).trim()
            }
            return HttpRequest(first[0], first[1], headers)
        }

        private fun answer(out: OutputStream, status: Int, body: String, type: String) {
            val reason = when (status) {
                200 -> "OK"; 400 -> "Bad Request"; 401 -> "Unauthorized"; 404 -> "Not Found"
                405 -> "Method Not Allowed"; 503 -> "Service Unavailable"; else -> "Error"
            }
            val b = body.toByteArray(Charsets.UTF_8)
            out.write(("HTTP/1.1 $status $reason\r\nContent-Type: $type\r\nContent-Length: ${b.size}\r\n" +
                "Connection: close\r\n\r\n").toByteArray(Charsets.US_ASCII))
            out.write(b)
            out.flush()
        }
    }
}
