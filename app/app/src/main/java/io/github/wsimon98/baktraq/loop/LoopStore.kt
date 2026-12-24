package io.github.wsimon98.baktraq.loop

import io.github.wsimon98.baktraq.audio.SegmentRing
import io.github.wsimon98.baktraq.receiver.*
import io.github.wsimon98.baktraq.util.*
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE

/** Owned by one serial worker. Decoder writes a standard mono 16 kHz 16-bit WAV. */
class LoopStore(private val dir: File, private val decode: (File, File) -> Unit) {
    data class Kept(val file: File, val startedAtMs: Long, val durationMs: Long)
    data class Request(val id: String, val from: Long, val to: Long?, val ready: Boolean = false)
    private val index = File(dir, "index.json")
    private val pieces = mutableListOf<LoopPiece>()
    private val requests = mutableListOf<Request>()
    val pending get() = requests.toList()

    private fun audio(id: String, first: Long): File {
        require(RecordReceiver.ID_RE.matches(id))
        return File(dir, "${id}_$first.ogg")
    }

    init {
        dir.mkdirs()
        val data = if (index.exists()) checkNotNull(readNote(index)) else emptyMap()
        for (row in data.list("pieces")) {
            val p = Json.asObj(row) ?: continue
            val id = p.string("id")
            val first = p.long("first")
            val file = audio(id, first)
            if (file.exists()) pieces += LoopPiece(id, file, first, p.long("duration"), p.long("start"), emptyList())
        }
        for (row in data.list("pending")) {
            val r = Json.asObj(row) ?: continue
            requests += Request(r.string("id"), r.long("from"), r["to"] as? Long, r.bool("ready"))
        }
    }

    private fun save() = writeNote(index, mapOf(
        "pieces" to pieces.map { mapOf("id" to it.id, "first" to it.firstPacket,
            "start" to it.startedAtMs, "duration" to it.durationMs) },
        "pending" to requests.map { mapOf("id" to it.id, "from" to it.from, "to" to it.to, "ready" to it.ready) }
    ))

    fun add(piece: LoopPiece) {
        val file = audio(piece.id, piece.firstPacket)
        if (pieces.any { it.file == file }) return
        // Index first. If interrupted before the atomic move, the inbox still owns the file.
        val entry = piece.copy(file = file, marks = emptyList())
        pieces += entry
        pieces.sortBy { it.startedAtMs }
        try {
            save()
            Files.move(piece.file.toPath(), file.toPath(), ATOMIC_MOVE)
        } catch (e: Exception) {
            pieces.remove(entry)
            throw e
        }
        File(piece.file.parentFile, piece.file.nameWithoutExtension + ".json").delete()
    }

    fun spanMs() = pieces.sumOf { it.durationMs }
    fun oldestStartMs() = pieces.firstOrNull()?.startedAtMs
    fun lastEnd(id: String) = pieces.filter { it.id == id }.maxOfOrNull { it.startedAtMs + it.durationMs }

    fun mark(id: String, at: Long, kind: String, backMs: Long) {
        val open = requests.find { it.id == id && it.to == null }
        when (kind) {
            "begin" -> if (open == null) requests += Request(id, at - backMs, null)
            "end" -> if (open != null) {
                requests.remove(open)
                requests += open.copy(to = at)
            }
            "bookmark" -> return   // a place inside a recording that is being kept anyway
            else -> requests += Request(id, at - backMs, at)
        }
        save()
    }

    /** A closed piece covers requests up to its end. Stop also closes unmatched begins. */
    fun advance(id: String, end: Long, stopped: Boolean = false) {
        val changed = requests.map {
            if (it.id == id && !it.ready && (stopped || (it.to != null && it.to <= end)))
                it.copy(to = it.to ?: end, ready = true) else it
        }
        if (changed != requests) {
            requests.clear()
            requests.addAll(changed)
            save()
        }
    }

    /** A recording inside a loop whose end never came: after this long without new audio it ends where the audio ends. */
    fun closeStale(nowMs: Long, afterMs: Long) {
        for (id in requests.filter { it.to == null }.map { it.id }.distinct()) {
            val last = lastEnd(id) ?: requests.first { it.id == id && it.to == null }.from
            if (last < nowMs - afterMs) advance(id, last, stopped = true)
        }
    }

    fun complete(request: Request) {
        requests.remove(request)
        save()
    }

    fun trim(nowMs: Long, windowMs: Long) {
        if (windowMs <= 0) return
        val expired = pieces.filter { p ->
            val end = p.startedAtMs + p.durationMs
            end < nowMs - windowMs && requests.none { r ->
                end > r.from && (r.to == null || p.startedAtMs < r.to)
            }
        }
        if (expired.isEmpty()) return
        pieces.removeAll(expired.toSet())
        save()
        expired.forEach { it.file.delete() }
    }

    fun keep(fromMs: Long, toMs: Long): Kept? {
        val parts = pieces.filter { it.startedAtMs < toMs && it.startedAtMs + it.durationMs > fromMs }
        if (parts.isEmpty() || fromMs >= toMs) return null
        val out = File.createTempFile("keep", ".wav", dir)
        val tmp = File(dir, "decode.wav")
        var start: Long? = null
        try {
            RandomAccessFile(out, "rw").use { dest ->
                dest.seek(44)
                val buf = ByteArray(65536)
                for (p in parts) {
                    decode(p.file, tmp)
                    RandomAccessFile(tmp, "r").use { src ->
                        val offset = maxOf(0, fromMs - p.startedAtMs)
                        src.seek(44 + offset * 32)
                        var left = (minOf(p.durationMs, toMs - p.startedAtMs) - offset) * 32
                        while (left > 0) {
                            val n = src.read(buf, 0, minOf(left, buf.size.toLong()).toInt())
                            if (n < 0) break
                            if (start == null) start = p.startedAtMs + offset
                            dest.write(buf, 0, n)
                            left -= n
                        }
                    }
                }
                val size = dest.length() - 44
                if (size <= 0) { out.delete(); return null }
                val header = java.io.ByteArrayOutputStream()
                SegmentRing.writeWavHeader(header, 16000, size)
                dest.seek(0)
                dest.write(header.toByteArray())
                return Kept(out, checkNotNull(start), size / 32)
            }
        } catch (e: Throwable) {
            out.delete()
            throw e
        } finally { tmp.delete() }
    }

    fun wipe() {
        requests.clear()
        pieces.clear()
        dir.listFiles().orEmpty().forEach { check(it.delete()) }
    }
}
