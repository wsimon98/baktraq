package io.github.wsimon98.baktraq.receiver

import io.github.wsimon98.baktraq.util.Json
import io.github.wsimon98.baktraq.util.int
import io.github.wsimon98.baktraq.util.list
import io.github.wsimon98.baktraq.util.long
import io.github.wsimon98.baktraq.util.string
import java.io.File
import java.net.InetAddress
import java.security.MessageDigest

/** A recording the gadget finished (or that was closed for it). [bookmarks] are whole seconds from the start. */
class Finished(
    val id: String,
    val file: File,
    val seconds: Int,
    val bookmarks: List<Int>,
    val startedAtMs: Long,
    /** The small note kept beside the audio (start time, bookmarks). Delete it with the audio. */
    val note: File,
) {
    /** Remove the received files once the recording is safely somewhere else. */
    fun cleanUp() { file.delete(); note.delete() }
}

/**
 * Receives recordings straight from the gadget, the same way the baktraq server does:
 * a websocket at /record/ with `Authorization: Bearer <key>`, Opus packets written at once to an Ogg Opus
 * file in [dir]. Callbacks come on connection threads and must return quickly.
 */
class RecordReceiver(
    private val dir: File,
    key: String,
    private val port: Int,
    private val listener: Listener,
    private val idleFinishMs: Long = 10 * 60_000L,
    private val bind: InetAddress? = null,
    private val now: () -> Long = System::currentTimeMillis,
) {
    interface Listener {
        fun onStarted(id: String) {}
        /** About once a second while audio comes in. */
        fun onProgress(id: String, seconds: Int) {}
        fun onFinished(rec: Finished) {}
        /** Shorter than [MIN_SECONDS]: thrown away. */
        fun onDropped(id: String, seconds: Int) {}
    }

    private class Session(val id: String, val file: File, val note: File, val writer: OggOpusWriter, val startedAt: Long,
                          val rate: Int) {
        val marks = ArrayList<Int>()
        var lastSeen = 0L
        var sockets = 0
        var lastReported = -1
    }

    private val keyHash = sha256(key)
    private val sessions = HashMap<String, Session>()
    private val lock = Object()
    private var server: WsServer? = null
    @Volatile private var running = false
    private var reaper: Thread? = null

    val localPort: Int get() = server?.localPort ?: -1

    /** Starts listening. Throws an IOException if the port cannot be opened. */
    fun start() {
        dir.mkdirs()
        val s = WsServer(port, ::decide, bind)
        s.start()
        server = s
        running = true
        reaper = Thread({
            while (running) {
                try { Thread.sleep((idleFinishMs / 4).coerceIn(50, 30_000)) } catch (_: InterruptedException) { break }
                reap()
            }
        }, "receiver-idle").apply { isDaemon = true; start() }
    }

    /** Stops listening and closes (saves) every open recording. */
    fun stop() {
        running = false
        reaper?.interrupt()
        server?.stop()
        server = null
        val open = synchronized(lock) { sessions.values.toList() }
        open.forEach { finish(it) }
    }

    /** Recordings open right now, with their length in seconds. */
    fun live(): Map<String, Int> = synchronized(lock) { sessions.mapValues { it.value.writer.seconds.toInt() } }

    // ------------------------------------------------------------ HTTP

    private fun decide(req: HttpRequest): Decision {
        val path = req.path
        if (path == "/health") return if (req.method == "GET" || req.method == "HEAD") Decision.Answer(200, "{\"ok\":true}")
            else Decision.Answer(405, "{\"error\":\"Use GET\"}")
        if (path != "/record/" && path != "/record") return Decision.Answer(404, "{\"error\":\"Not found\"}")
        val auth = req.header("authorization")
        val supplied = if (auth.length > 7 && auth.substring(0, 7).equals("bearer ", ignoreCase = true)) auth.substring(7).trim() else ""
        // Hash both sides so the comparison takes the same time whatever the key's length.
        if (supplied.isEmpty() || !MessageDigest.isEqual(sha256(supplied), keyHash)) {
            try { Thread.sleep(BAD_KEY_DELAY_MS) } catch (_: InterruptedException) { }
            return Decision.Answer(401, "{\"error\":\"Unknown gadget key.\"}")
        }
        return Decision.Accept(Connection())
    }

    // ------------------------------------------------------------ one gadget connection

    private inner class Connection : WsListener {
        var session: Session? = null

        override fun onText(ws: WsConnection, text: String) {
            val msg = Json.obj(text) ?: return
            when (msg.string("type")) {
                "start" -> if (session == null) start(ws, msg)
                "mark" -> session?.let { s -> synchronized(lock) { s.marks += s.writer.seconds.toInt(); saveNote(s) } }
                "stop" -> session?.let { s ->
                    session = null
                    synchronized(lock) { s.sockets-- }
                    val seconds = finish(s)
                    runCatching { ws.sendText("{\"type\":\"saved\",\"seconds\":$seconds}") }
                    ws.close()
                }
            }
        }

        private fun start(ws: WsConnection, msg: Map<String, Any?>) {
            val id = msg.string("id")
            if (!ID_RE.matches(id)) { ws.close(1008); return }
            val rate = msg.int("sample_rate").takeIf { it in RATES } ?: 16_000
            // A reconnect can arrive before the old connection has been read to its end; give it a moment
            // so every packet it carried is counted first.
            val waitUntil = now() + 2_000
            while (synchronized(lock) { sessions[id]?.sockets ?: 0 } > 0 && now() < waitUntil) Thread.sleep(20)
            var started = false
            val s = synchronized(lock) {
                val found = sessions[id] ?: if (sessions.size >= MAX_LIVE) null else {
                    val t = now()
                    val base = "${id}_$t"
                    val file = File(dir, "$base.ogg")
                    Session(id, file, File(dir, "$base.json"), OggOpusWriter(file, rate), t, rate).also {
                        sessions[id] = it
                        saveNote(it)
                        started = true
                    }
                }
                found?.also { it.sockets++; it.lastSeen = now() }
            }
            if (s == null) { ws.close(1013); return }
            session = s
            if (started) listener.onStarted(id)
            runCatching { ws.sendText("{\"type\":\"recording\",\"id\":\"$id\",\"seconds\":${s.writer.seconds.toInt()}}") }
        }

        override fun onBinary(ws: WsConnection, data: ByteArray) {
            val s = session ?: return
            var report = -1
            synchronized(lock) {
                if (sessions[s.id] !== s) return
                if (s.writer.seconds < MAX_SECONDS) s.writer.write(data)
                s.lastSeen = now()
                val sec = s.writer.seconds.toInt()
                if (sec != s.lastReported) { s.lastReported = sec; report = sec }
            }
            if (report >= 0) listener.onProgress(s.id, report)
        }

        override fun onClose(ws: WsConnection) {
            val s = session ?: return
            session = null
            synchronized(lock) {
                s.sockets--
                s.lastSeen = now()
                if (sessions[s.id] === s) runCatching { s.writer.flush() }
            }
        }
    }

    // ------------------------------------------------------------ sessions

    private fun reap() {
        val t = now()
        val idle = synchronized(lock) { sessions.values.filter { it.sockets <= 0 && t - it.lastSeen >= idleFinishMs } }
        idle.forEach { finish(it) }
    }

    /** Close a recording: keep it if it is long enough, else throw it away. Returns its length in seconds. */
    private fun finish(s: Session): Int {
        val marks: List<Int>
        synchronized(lock) {
            if (sessions[s.id] !== s) return s.writer.seconds.toInt()
            sessions.remove(s.id)
            runCatching { s.writer.close() }
            marks = s.marks.toList()
        }
        val seconds = s.writer.seconds.toInt()
        if (seconds < MIN_SECONDS) {
            s.file.delete(); s.note.delete()
            listener.onDropped(s.id, seconds)
        } else {
            listener.onFinished(Finished(s.id, s.file, seconds, marks, s.startedAt, s.note))
        }
        return seconds
    }

    private fun saveNote(s: Session) {
        val text = Json.write(mapOf("id" to s.id, "started" to s.startedAt, "rate" to s.rate, "marks" to s.marks))
        runCatching {
            val tmp = File(s.note.path + ".tmp")
            tmp.writeText(text)
            if (!tmp.renameTo(s.note)) { s.note.delete(); tmp.renameTo(s.note) }
        }
    }

    companion object {
        const val MIN_SECONDS = 2
        const val MAX_LIVE = 4
        const val MAX_SECONDS = 6 * 3600.0
        const val BAD_KEY_DELAY_MS = 1_000L
        val ID_RE = Regex("^[0-9a-f]{8,32}$")
        val RATES = setOf(8_000, 12_000, 16_000, 24_000, 48_000)

        /** Received files left in [dir] (by a crash, or a conversion that never ran). Cheap: only lists names. */
        fun leftovers(dir: File): List<File> =
            dir.listFiles { f -> f.isFile && f.name.endsWith(".ogg") }.orEmpty().sortedBy { it.name }

        /**
         * Make a leftover file usable again: repair its end and read its note. Returns null, deleting it,
         * if it is too short or unreadable. Never call this on a file a running receiver is writing.
         */
        fun recover(file: File): Finished? {
            val base = file.name.removeSuffix(".ogg")
            val note = File(file.parentFile, "$base.json")
            val granule = runCatching { OggOpusWriter.repair(file) }.getOrDefault(-1L)
            val seconds = (granule.coerceAtLeast(0) / 48_000).toInt()
            if (granule < 0 || seconds < MIN_SECONDS) { file.delete(); note.delete(); return null }
            val meta = runCatching { Json.obj(note.readText()) }.getOrNull()
            val id = meta?.string("id")?.takeIf { ID_RE.matches(it) } ?: base.substringBefore('_')
            val started = meta?.long("started")?.takeIf { it > 0 }
                ?: base.substringAfter('_', "").toLongOrNull() ?: (file.lastModified() - seconds * 1000L)
            val marks = meta?.list("marks")?.mapNotNull { (it as? Number)?.toInt() }.orEmpty()
            return Finished(id, file, seconds, marks, started, note)
        }

        private fun sha256(s: String): ByteArray = MessageDigest.getInstance("SHA-256").digest(s.toByteArray(Charsets.UTF_8))
    }
}
