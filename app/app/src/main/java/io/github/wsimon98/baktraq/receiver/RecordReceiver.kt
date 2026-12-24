package io.github.wsimon98.baktraq.receiver

import io.github.wsimon98.baktraq.util.Json
import io.github.wsimon98.baktraq.util.bool
import io.github.wsimon98.baktraq.util.list
import io.github.wsimon98.baktraq.util.long
import io.github.wsimon98.baktraq.util.string
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.net.InetAddress
import java.security.MessageDigest
import java.util.UUID

/** A recording the gadget finished (or that was closed for it). */
class Finished(
    val id: String,
    val file: File,
    val seconds: Int,
    val bookmarksMs: List<Long>,
    val startedAtMs: Long,
    val note: File,
    val continues: String? = null,
    val durationMs: Long = seconds * 1000L,
) {
    val bookmarks: List<Int> get() = bookmarksMs.map { (it / 1000).toInt() }

    /** Remove the received files once the recording is safely somewhere else. */
    fun cleanUp() { file.delete(); note.delete() }
}

data class LiveRecording(val seconds: Int, val bookmarks: Int, val madeEarlier: Boolean, val loop: Boolean = false, val id: String = "", val pieceMs: Long = 0)

data class LoopMark(val positionMs: Long, val kind: String)
data class LoopPiece(val id: String, val file: File, val firstPacket: Long, val durationMs: Long,
    val startedAtMs: Long, val marks: List<LoopMark>)

/** Receives Opus packets over /record/ and writes each piece to an Ogg Opus file. */
class RecordReceiver(
    private val dir: File,
    key: String,
    private val port: Int,
    private val listener: Listener,
    private val idleFinishMs: Long = 10 * 60_000L,
    private val bind: InetAddress? = null,
    private val loopPieceMs: Long = LOOP_PIECE_MS,
    private val sounds: () -> String? = { null },
    private val keepMinutes: () -> Int? = { null },
    private val now: () -> Long = System::currentTimeMillis,
) {
    interface Listener {
        fun onLive(recordings: List<LiveRecording>, hasOpenSession: Boolean) {}
        fun onFinished(rec: Finished) {}
        fun onCaptionPacket(id: String, data: ByteArray) {}
        fun onLoopPiece(piece: LoopPiece) {}
        fun onLoopMark(id: String, timeMs: Long, kind: String) {}
        fun onLoopEnd(id: String, endMs: Long) {}
        fun onDropped(id: String, seconds: Int) {}
    }

    private class Session(
        val id: String, var file: File, var note: File, var arrived: Long, val rate: Int,
        val loop: Boolean, var past: HeldPackets.Entry, var numbered: Boolean, var endedAgoMs: Long?,
    ) {
        val kinds = mutableListOf<String>()
        val delayed = mutableListOf<LoopPiece>()
        /** The gadget said this stretch is not the end of the loop: its "stop" ends the stretch only. */
        var more = false
        val continues = id.takeIf { past.next > 0 }
        val marks = ArrayList<Long>()
        val runs = ArrayList<List<Long>>()
        var next = past.next
        var packets = 0L
        var lastSeen = arrived
        var socket: WsConnection? = null
        var writer: OggOpusWriter? = null
        var finishingAt: Long? = null
        val samples get() = writer?.granule ?: 0L
        val seconds get() = (samples / 48_000).toInt()
        val durationMs get() = samples / 48
    }

    private val keyHash = sha256(key)
    private val sessions = HashMap<String, Session>()
    private val lock = Object()
    private lateinit var held: HeldPackets
    private var server: WsServer? = null
    @Volatile private var running = false
    private var reaper: Thread? = null
    private var lastLive = emptyList<LiveRecording>()
    private var hadOpenSession = false

    val localPort: Int get() = server?.localPort ?: -1

    /** Starts listening. Throws an IOException if the port cannot be opened. */
    fun start() {
        dir.mkdirs()
        checkpointLeftovers(dir)
        held = HeldPackets(dir)
        val s = WsServer(port, ::decide, bind)
        running = true
        try { s.start() } catch (e: IOException) { running = false; throw e }
        server = s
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
        synchronized(lock) {
            sessions.values.toList().forEach { runCatching { finish(it, now()) } }
        }
    }

    /** Serialize a wipe with incoming packets, keeping the packet history for reconnects. */
    fun wipeLoop(clearStore: () -> Unit) = synchronized(lock) {
        sessions.values.filter { it.loop }.forEach { s ->
            if (s.packets > 0) rotate(s)
            s.delayed.forEach {
                it.file.delete()
                File(dir, it.file.nameWithoutExtension + ".json").delete()
            }
            s.delayed.clear()
            s.marks.clear()
            s.kinds.clear()
            s.arrived = now()
        }
        clearStore()
    }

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

    private inner class Connection : WsListener {
        private var session: Session? = null
        private var cursor = 0L
        private var got = 0L

        override fun onText(ws: WsConnection, text: String) {
            val arrived = now()
            val msg = Json.obj(text) ?: return
            when (msg.string("type")) {
                "start" -> if (session == null) start(ws, msg)
                "mark" -> synchronized(lock) {
                    val s = active(ws) ?: return
                    s.lastSeen = arrived
                    if (cursor < s.next) return
                    val mark = if (s.numbered) s.durationMs else s.seconds * 1000L
                    if (s.loop) {
                        val kind = msg.string("kind").takeIf { it == "begin" || it == "end" || it == "bookmark" } ?: "keep"
                        s.marks += mark
                        s.kinds += kind
                        if (s.endedAgoMs == null) listener.onLoopMark(s.id, s.arrived + mark, kind)
                    } else if (!s.numbered || s.marks.lastOrNull() != mark) s.marks += mark
                    if (s.writer != null) runCatching { saveNote(s) }
                    publishLive()
                }
                "stop" -> {
                    val seconds = synchronized(lock) {
                        val s = active(ws) ?: return
                        finish(s, arrived, ended = !s.more)
                    }
                    ws.sendText("{\"type\":\"saved\",\"seconds\":$seconds}")
                    ws.close()
                }
            }
        }

        private fun start(ws: WsConnection, msg: Map<String, Any?>) {
            val id = msg.string("id")
            val from = (msg["from"] as? Long)?.takeIf { it in 0 until Long.MAX_VALUE }
            if (!ID_RE.matches(id) || (msg.containsKey("from") && from == null)) { ws.close(1008); return }
            val rate = msg.long("sample_rate").toInt().takeIf { it in RATES } ?: 16_000
            val endedAgoMs = (msg["ended_ago"] as? Number)?.toDouble()
                ?.takeIf { it.isFinite() && it >= 0 && it < Long.MAX_VALUE / 2000.0 }?.let { (it * 1000).toLong() }

            val reply = synchronized(lock) {
                // Let the old socket finish reading its buffered packets before taking over.
                val deadline = System.nanoTime() + 2_000_000_000L
                while (running && sessions[id]?.socket != null) {
                    val leftMs = (deadline - System.nanoTime()) / 1_000_000
                    if (leftMs <= 0) break
                    lock.wait(leftMs)
                }
                if (!running) return@synchronized null
                sessions[id]?.let { previous ->
                    val changedSource = (previous.endedAgoMs == null) != (endedAgoMs == null)
                    val newStretch = endedAgoMs != null && from != null && from > previous.next
                    if (previous.finishingAt != null || previous.loop && (changedSource || newStretch)) {
                        previous.socket?.abort()
                        finish(previous, previous.lastSeen)
                    }
                }
                val s = sessions[id] ?: if (sessions.size >= MAX_LIVE) return@synchronized null else {
                    val t = now()
                    val base = "${id}_${t}_${UUID.randomUUID()}"
                    Session(id, File(dir, "$base.ogg"), File(dir, "$base.json"), t, rate, msg.bool("loop"), held[id],
                        msg.bool("loop") || from != null || endedAgoMs != null, endedAgoMs).also { sessions[id] = it }
                }
                s.socket?.abort()
                if (s.loop && from != null && from > s.next) {
                    if (s.packets > 0) rotate(s)
                    s.arrived = now()
                }
                s.socket = ws
                s.more = msg.bool("more")
                s.lastSeen = now()
                session = s
                cursor = from ?: s.next
                s.numbered = s.numbered || from != null || endedAgoMs != null
                if (endedAgoMs != null && s.endedAgoMs != endedAgoMs) {
                    s.endedAgoMs = endedAgoMs
                    if (s.writer != null) runCatching { saveNote(s) }
                }
                publishLive()
                val seconds = if (from == null && endedAgoMs == null) s.seconds
                    else (s.past.samples + s.samples) / 48_000
                val answer = mutableMapOf<String, Any>("type" to "recording", "id" to id,
                    "seconds" to seconds, "packets" to s.next)
                val settings = mutableMapOf<String, Any>()
                sounds()?.let { settings["sounds"] = it }
                keepMinutes()?.let { settings["keep_minutes"] = it }
                if (settings.isNotEmpty()) answer["settings"] = settings
                Json.write(answer)
            }
            if (reply == null) ws.close(1013) else ws.sendText(reply)
        }

        override fun onBinary(ws: WsConnection, data: ByteArray) {
            val have = synchronized(lock) { take(ws, data) }
            // Tell the gadget what is safely here; it keeps everything else until it hears so.
            if (have >= 0) runCatching { ws.sendText("{\"type\":\"have\",\"packets\":$have}") }
        }

        /** Returns the number of packets held when it is time to tell the gadget, else -1. Call with the lock. */
        private fun take(ws: WsConnection, data: ByteArray): Long {
            run {
                val s = active(ws) ?: return -1
                s.lastSeen = now()
                got++
                val tell = s.numbered && got % HAVE_EVERY == 0L
                // The cursor belongs to this socket. Skipping a replay never advances the held count.
                if (cursor < s.next) { cursor++; return if (tell) s.next else -1 }
                val samples = opusSamples48k(data)
                if (samples <= 0 || data.size > OggOpusWriter.MAX_PACKET) {
                    // Not audio we can keep. It still has its number: count it and carry on, so the gadget
                    // is never asked for it again (closing here would make it send the same packet forever).
                    if (s.numbered) { cursor++; s.next = cursor }
                    return -1
                }
                if (s.samples + samples > MAX_SAMPLES) {
                    if (s.numbered) {
                        finish(s, s.lastSeen)
                        // No saved reply. The gadget can replay the rest into a new piece.
                        ws.close(1008)
                    }
                    return -1
                }
                if (s.writer == null || cursor > s.next) {
                    s.runs += listOf(s.packets, cursor)
                    try { saveNote(s) } catch (e: IOException) {
                        s.runs.removeAt(s.runs.lastIndex)
                        throw e
                    }
                }
                val writer = s.writer ?: OggOpusWriter(s.file, s.rate, now = now).also { s.writer = it }
                val previousSeconds = s.seconds
                writer.write(data)
                s.packets++
                cursor++
                s.next = cursor
                if (s.endedAgoMs == null) runCatching { listener.onCaptionPacket(s.id, data) }
                if (s.loop && s.durationMs >= loopPieceMs) rotate(s)
                else if (s.seconds != previousSeconds) publishLive()
                if (!tell) return -1
                runCatching { writer.flush() }
                return s.next
            }
        }

        override fun onClose(ws: WsConnection) {
            synchronized(lock) {
                val s = session ?: return
                session = null
                if (s.socket !== ws) return
                s.socket = null
                if (!s.numbered) s.lastSeen = now()
                if (s.finishingAt == null) runCatching { s.writer?.flush() }
                lock.notifyAll()
                publishLive()
            }
        }

        private fun active(ws: WsConnection): Session? =
            session?.takeIf { running && it.socket === ws && it.finishingAt == null }
    }

    private fun publishLive() {
        runCatching {
            val live = sessions.values.filter { it.socket != null && it.finishingAt == null }.map {
                LiveRecording(if (it.loop) ((it.past.samples + it.samples) / 48000).toInt() else it.seconds,
                    it.marks.size, it.endedAgoMs != null, it.loop, if (it.loop || it.endedAgoMs == null) it.id else "", if (it.loop) it.seconds * 1000L else 0)
            }
            val hasOpenSession = sessions.isNotEmpty()
            if (lastLive != live || hadOpenSession != hasOpenSession) {
                lastLive = live
                hadOpenSession = hasOpenSession
                listener.onLive(live, hasOpenSession)
            }
        }
    }

    private fun reap() = synchronized(lock) {
        val t = now()
        sessions.values.filter { (it.socket == null || it.numbered) && t - it.lastSeen >= idleFinishMs }
            .forEach { s ->
                runCatching { finish(s, s.lastSeen) }
                s.socket?.abort()
            }
    }

    private fun rotate(s: Session) {
        val nextStart = s.arrived + s.durationMs
        finish(s, s.lastSeen, rotating = true)
        s.past = held[s.id]
        s.arrived = nextStart
        val base = "${s.id}_${nextStart}_${UUID.randomUUID()}"
        s.file = File(dir, "$base.ogg")
        s.note = File(dir, "$base.json")
        s.writer = null
        s.packets = 0
        s.marks.clear()
        s.kinds.clear()
        s.runs.clear()
        s.finishingAt = null
        publishLive()
    }

    /** Ends the piece a live loop is writing now, so that what was just said can be kept at once. */
    fun cutLoop(id: String) = synchronized(lock) {
        sessions[id]?.takeIf { it.loop && it.endedAgoMs == null && it.packets > 0 && it.finishingAt == null }?.let { rotate(it) }
    }

    /** ended: the loop itself is over (its "stop" came), not only this piece or this connection. */
    private fun finish(s: Session, endedAt: Long, rotating: Boolean = false, ended: Boolean = false): Int {
        val finishedAt = s.finishingAt ?: endedAt.also { s.finishingAt = it }
        s.writer?.close()
        val keep = s.packets > 0 && (s.numbered || s.seconds >= MIN_SECONDS)
        val started = s.endedAgoMs?.let { finishedAt - it - s.durationMs } ?: s.arrived
        if (keep) {
            RandomAccessFile(s.file, "rw").use { it.fd.sync() }
            saveNote(s, started)
            // Keep the runs in the note until the durable audio is reflected in the history.
            held.save(s.id, HeldPackets.Entry(s.next, s.past.samples + s.samples))
            writeNote(s.note, noteFields(s, started))
        } else {
            s.file.delete()
            s.note.delete()
        }
        if (!rotating) {
            sessions.remove(s.id)
            lock.notifyAll()
            publishLive()
        }
        if (s.loop) {
            if (keep) {
                val piece = LoopPiece(s.id, s.file, s.runs.first()[1], s.durationMs, started,
                    s.marks.zip(s.kinds, ::LoopMark))
                if (s.endedAgoMs == null) listener.onLoopPiece(piece) else s.delayed += piece
            }
            if (!rotating) {
                // The end of an uploaded stretch is only known at stop.
                val end = started + s.durationMs
                var at = end - s.delayed.sumOf { it.durationMs }
                // Register all keeps before retention can expire the first uploaded piece.
                val timed = s.delayed.map { piece ->
                    val fixed = piece.copy(startedAtMs = at)
                    val note = File(dir, piece.file.nameWithoutExtension + ".json")
                    writeNote(note, checkNotNull(readNote(note)) + ("started" to at))
                    piece.marks.forEach { listener.onLoopMark(s.id, at + it.positionMs, it.kind) }
                    at += piece.durationMs
                    fixed
                }
                if (!keep && s.endedAgoMs != null) {
                    s.kinds.forEach { listener.onLoopMark(s.id, end, it) }
                }
                timed.forEach(listener::onLoopPiece)
                if (ended) listener.onLoopEnd(s.id, end)
            }
        } else if (keep) listener.onFinished(Finished(s.id, s.file, s.seconds, s.marks.toList(), started, s.note, s.continues, s.durationMs))
        else if (s.packets > 0 || !s.numbered) listener.onDropped(s.id, s.seconds)
        return if (s.numbered) ((s.past.samples + s.samples) / 48_000).toInt() else s.seconds
    }

    private fun noteFields(s: Session, started: Long?) = mapOf(
        "id" to s.id, "started" to (started ?: s.arrived), "rate" to s.rate,
        "loop" to s.loop, "first" to s.runs.firstOrNull()?.get(1), "kinds" to s.kinds,
        "marks_ms" to s.marks, "continues" to s.continues, "numbered" to s.numbered,
        "ended_ago_ms" to s.endedAgoMs, "time_fixed" to (started != null),
    )

    private fun saveNote(s: Session, started: Long? = null) =
        writeNote(s.note, noteFields(s, started) + mapOf("runs" to s.runs, "past_samples" to s.past.samples))

    companion object {
        const val LOOP_PIECE_MS = 300_000L
        const val MIN_SECONDS = 2
        const val MAX_LIVE = 4
        /** Packets between two "have" messages to the gadget (1.5 seconds of audio). */
        const val HAVE_EVERY = 25
        private const val MAX_SAMPLES = 6 * 3600L * 48_000
        const val BAD_KEY_DELAY_MS = 1_000L
        val ID_RE = Regex("^[0-9a-f]{8,32}$")
        val RATES = setOf(8_000, 12_000, 16_000, 24_000, 48_000)

        fun leftovers(dir: File): List<File> =
            dir.listFiles { f -> f.isFile && f.name.endsWith(".ogg") }.orEmpty().sortedBy { it.name }

        /** Count only complete, checked Ogg pages before a crash leftover can leave the inbox. */
        fun checkpointLeftovers(dir: File) {
            val held = HeldPackets(dir)
            leftovers(dir).sortedBy { it.lastModified() }.forEach { file ->
                val note = File(dir, file.nameWithoutExtension + ".json")
                val fields = readNote(note) ?: return@forEach
                if (!fields.containsKey("runs")) return@forEach
                val id = fields.string("id")
                if (!ID_RE.matches(id)) return@forEach
                val modified = file.lastModified()
                val info = runCatching { OggOpusWriter.repairInfo(file) }.getOrNull() ?: return@forEach
                val next = nextRecoveredPacket(fields, info.packets)
                if (next != null && (fields.bool("numbered") || info.samples >= MIN_SECONDS * 48_000L)) {
                    RandomAccessFile(file, "rw").use { it.fd.sync() }
                    held.save(id, HeldPackets.Entry(next, fields.long("past_samples") + info.samples))
                    val started = recoveredStart(fields, modified, info.samples / 48)
                    writeNote(note, (fields - "runs" - "past_samples") +
                        mapOf("started" to started, "time_fixed" to true))
                }
            }
        }

        fun recoveredLoop(rec: Finished): LoopPiece? {
            val fields = readNote(rec.note) ?: return null
            if (!fields.bool("loop")) return null
            val kinds = fields.list("kinds")
            return LoopPiece(rec.id, rec.file, fields.long("first"), rec.durationMs, rec.startedAtMs,
                rec.bookmarksMs.mapIndexed { i, ms -> LoopMark(ms, kinds.getOrNull(i) as? String ?: "keep") })
        }

        /** Repair a leftover file and its note. Never call this on a file a receiver is writing. */
        fun recover(file: File): Finished? {
            val base = file.nameWithoutExtension
            val note = File(file.parentFile, "$base.json")
            val meta = readNote(note).orEmpty()
            val modified = file.lastModified()
            val granule = runCatching { OggOpusWriter.repair(file) }.getOrDefault(-1L)
            val durationMs = granule / 48
            val seconds = (durationMs / 1000).toInt()
            if (granule <= 0 || (!meta.bool("numbered") && seconds < MIN_SECONDS)) {
                file.delete(); note.delete(); return null
            }
            val id = meta.string("id").takeIf { ID_RE.matches(it) } ?: base.substringBefore('_')
            val started = recoveredStart(meta, modified, durationMs)
                ?: base.substringAfter('_', "").substringBefore('_').toLongOrNull() ?: (modified - durationMs)
            val marks = if (meta.containsKey("marks_ms")) meta.list("marks_ms").mapNotNull { (it as? Number)?.toLong() }
                else meta.list("marks").mapNotNull { (it as? Number)?.toLong()?.times(1000) }
            return Finished(id, file, seconds, marks.filter { it in 0..durationMs }, started, note,
                meta.string("continues").takeIf { ID_RE.matches(it) }, durationMs)
        }

        private fun recoveredStart(fields: Map<String, Any?>, modified: Long, durationMs: Long): Long? =
            if (!fields.bool("time_fixed") && fields["ended_ago_ms"] is Long)
                modified - fields.long("ended_ago_ms") - durationMs
            else fields["started"] as? Long

        private fun sha256(s: String): ByteArray = MessageDigest.getInstance("SHA-256").digest(s.toByteArray(Charsets.UTF_8))
    }
}
