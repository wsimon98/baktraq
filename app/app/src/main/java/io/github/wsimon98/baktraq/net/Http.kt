package io.github.wsimon98.baktraq.net

import android.net.Network
import org.json.JSONObject
import java.io.IOException
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL

/** The server could not be reached at all (no connection was made). */
class UnreachableException(msg: String) : IOException(msg)

class HttpResult(val code: Int, val body: String, val base: String = "") {
    val ok: Boolean get() = code in 200..299
    fun json(): JSONObject? = runCatching { JSONObject(body) }.getOrNull()
    /** The server's `error` text, if the body is JSON with one. */
    fun error(): String? = json()?.optString("error")?.takeIf { it.isNotBlank() }
    fun errorCode(): String? = json()?.optString("code")?.takeIf { it.isNotBlank() }
}

/** A string field, or "" when it is missing or JSON null. */
fun JSONObject?.str(k: String): String =
    if (this == null || isNull(k)) "" else optString(k)

/** A request body, written fresh for every attempt. */
class Body(val type: String, val length: Long, val write: (OutputStream) -> Unit) {
    companion object {
        fun json(o: JSONObject): Body {
            val b = o.toString().toByteArray()
            return Body("application/json", b.size.toLong()) { it.write(b) }
        }
    }
}

object Http {
    /**
     * Blocking HTTP call. Throws [UnreachableException] if no connection could be made,
     * other IOExceptions for failures after connecting. Never logs headers or bodies.
     */
    fun call(
        url: String,
        method: String = "GET",
        headers: Map<String, String> = emptyMap(),
        body: Body? = null,
        connectMs: Int = 10_000,
        readMs: Int = 30_000,
        network: Network? = null,
    ): HttpResult {
        val u = URL(url)
        val c = (network?.openConnection(u) ?: u.openConnection()) as HttpURLConnection
        try {
            c.requestMethod = method
            c.connectTimeout = connectMs
            c.readTimeout = readMs
            c.useCaches = false
            headers.forEach { (k, v) -> c.setRequestProperty(k, v) }
            if (body != null) {
                c.doOutput = true
                c.setRequestProperty("Content-Type", body.type)
                c.setFixedLengthStreamingMode(body.length)
            }
            try { c.connect() } catch (e: IOException) {
                throw UnreachableException(e.javaClass.simpleName + (e.message?.let { ": $it" } ?: ""))
            }
            if (body != null) c.outputStream.use { body.write(it) }
            val code = c.responseCode
            val text = (if (code < 400) c.inputStream else c.errorStream)?.bufferedReader()?.use { it.readText() } ?: ""
            return HttpResult(code, text)
        } finally {
            c.disconnect()
        }
    }

    /**
     * Blocking download of a file into [dest] (written as dest.part first, then renamed). On success the
     * result's body is empty; on an HTTP error it holds the error text and [dest] is untouched.
     * Refuses files larger than [maxBytes].
     */
    fun download(
        url: String,
        dest: java.io.File,
        headers: Map<String, String> = emptyMap(),
        connectMs: Int = 10_000,
        readMs: Int = 60_000,
        maxBytes: Long = Long.MAX_VALUE,
    ): HttpResult {
        val c = URL(url).openConnection() as HttpURLConnection
        try {
            c.connectTimeout = connectMs
            c.readTimeout = readMs
            c.useCaches = false
            headers.forEach { (k, v) -> c.setRequestProperty(k, v) }
            try { c.connect() } catch (e: IOException) {
                throw UnreachableException(e.javaClass.simpleName + (e.message?.let { ": $it" } ?: ""))
            }
            val code = c.responseCode
            if (code !in 200..299) {
                return HttpResult(code, c.errorStream?.bufferedReader()?.use { it.readText() } ?: "")
            }
            if (c.contentLengthLong > maxBytes) throw IOException("The file is too large")
            val part = java.io.File(dest.path + ".part")
            dest.parentFile?.mkdirs()
            var total = 0L
            c.inputStream.use { ins ->
                part.outputStream().use { os ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val r = ins.read(buf); if (r < 0) break
                        total += r
                        if (total > maxBytes) { part.delete(); throw IOException("The file is too large") }
                        os.write(buf, 0, r)
                    }
                }
            }
            if (c.contentLengthLong >= 0 && total != c.contentLengthLong) {
                part.delete(); throw IOException("The download was cut short")
            }
            dest.delete()
            if (!part.renameTo(dest)) throw IOException("Could not save the download")
            return HttpResult(code, "")
        } finally {
            c.disconnect()
        }
    }
}

/**
 * "Home then away": try the home address with a short connect timeout, then the away
 * address (for example over a VPN). Whichever answered is tried first for the next few minutes.
 */
class HomeAway {
    @Volatile private var preferred: String? = null
    @Volatile private var until = 0L
    @Volatile var lastWasHome: Boolean = true
        private set

    fun call(home: String, away: String, block: (base: String, connectMs: Int) -> HttpResult): HttpResult {
        val h = home.trim().trimEnd('/')
        val a = away.trim().trimEnd('/')
        val bases = listOf(h, a).filter { it.isNotEmpty() }.distinct()
        if (bases.isEmpty()) throw UnreachableException("No address set")
        val p = preferred?.takeIf { System.currentTimeMillis() < until && it in bases }
        val ordered = if (p != null) listOf(p) + (bases - p) else bases
        var last: UnreachableException? = null
        for (b in ordered) {
            try {
                val r = block(b, if (b == h) 2_000 else 8_000)
                preferred = b; until = System.currentTimeMillis() + 5 * 60_000L; lastWasHome = b == h
                return HttpResult(r.code, r.body, b)
            } catch (e: UnreachableException) {
                last = e
                if (preferred == b) preferred = null
            }
        }
        throw last ?: UnreachableException("Not reachable")
    }
}
