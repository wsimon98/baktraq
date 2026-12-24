package io.github.wsimon98.baktraq.data

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import io.github.wsimon98.baktraq.server.ServerSendStore
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** A transcript line or bookmark, positioned by milliseconds from the start of the recording. */
data class Line(val offsetMs: Long, val text: String, val speaker: String = "")

data class Recording(
    val id: String,
    val title: String,
    val startEpochMs: Long,
    val durationMs: Long,
    val lines: List<Line>,
    val bookmarks: List<Long>,
    val summary: String?,
    /** Set for recordings from the gadget: "direct:<file>" (received by this phone) or "server:<id>" (picked up). */
    val gadget: String? = null,
    val continuesGadgetId: String? = null,
    /** Set when the audio arrived but could not be opened; the received file is kept as <id>.ogg. */
    val problem: String? = null,
) {
    val fromGadget: Boolean get() = gadget != null
    /** The server's id, for a gadget recording picked up from your server. */
    val serverId: String? get() = gadget?.takeIf { it.startsWith("server:") }?.removePrefix("server:")
    val fullText: String get() = lines.joinToString(" ") { it.text }
}

/**
 * Saved recordings live in filesDir/recordings as <id>.wav + <id>.json.
 * Every mutation bumps [version] so the UI can re-read.
 */
object RecordingStore {
    private lateinit var dir: File
    private val _version = MutableStateFlow(0)
    val version: StateFlow<Int> = _version

    fun init(ctx: Context) {
        dir = File(ctx.filesDir, "recordings").apply { mkdirs() }
    }

    fun audioFile(id: String) = File(dir, "$id.wav")
    /** A gadget recording kept as received, because it could not be opened. */
    fun oggFile(id: String) = File(dir, "$id.ogg")
    /** What the player should open: the WAV, or the received file if there is no WAV. */
    fun playableFile(id: String): File = audioFile(id).takeIf { it.exists() } ?: oggFile(id)
    private fun metaFile(id: String) = File(dir, "$id.json")

    fun newTempAudio(id: String) = File(dir, "$id.wav.part")

    fun commitAudio(id: String, tmp: File) {
        check(tmp.length() > 44) { "Empty audio" }
        java.nio.file.Files.move(tmp.toPath(), audioFile(id).toPath(), java.nio.file.StandardCopyOption.ATOMIC_MOVE,
            java.nio.file.StandardCopyOption.REPLACE_EXISTING)
    }

    @Synchronized fun update(id: String, change: (Recording) -> Recording): Boolean {
        val r = load(id) ?: return false
        save(change(r)); return true
    }

    @Synchronized
    fun list(): List<Recording> =
        dir.listFiles { f -> f.name.endsWith(".json") }.orEmpty()
            .mapNotNull { load(it.nameWithoutExtension) }
            .sortedByDescending { it.startEpochMs }

    @Synchronized
    fun load(id: String): Recording? = runCatching {
        val o = JSONObject(metaFile(id).readText())
        val lines = o.optJSONArray("lines") ?: JSONArray()
        val bms = o.optJSONArray("bookmarks") ?: JSONArray()
        Recording(
            id = id,
            title = o.optString("title"),
            startEpochMs = o.getLong("start"),
            durationMs = o.getLong("duration"),
            lines = (0 until lines.length()).map {
                val l = lines.getJSONObject(it); Line(l.getLong("t"), l.getString("x"), l.optString("speaker"))
            },
            bookmarks = (0 until bms.length()).map { bms.getLong(it) },
            summary = o.optString("summary").ifBlank { null },
            gadget = o.optString("gadget").ifBlank { null },
            continuesGadgetId = o.optString("continuesGadgetId").ifBlank { null },
            problem = o.optString("problem").ifBlank { null },
        )
    }.getOrNull()

    @Synchronized
    fun save(r: Recording) {
        val o = JSONObject()
            .put("title", r.title)
            .put("start", r.startEpochMs)
            .put("duration", r.durationMs)
            .put("lines", JSONArray().apply {
                r.lines.sortedBy { it.offsetMs }.forEach { put(JSONObject().put("t", it.offsetMs).put("x", it.text).put("speaker", it.speaker)) }
            })
            .put("bookmarks", JSONArray().apply { r.bookmarks.sorted().forEach { put(it) } })
            .put("summary", r.summary ?: "")
        r.gadget?.let { o.put("gadget", it) }
        r.continuesGadgetId?.let { o.put("continuesGadgetId", it) }
        r.problem?.let { o.put("problem", it) }
        val tmp = File(dir, "${r.id}.json.tmp")
        tmp.writeText(o.toString())
        java.nio.file.Files.move(tmp.toPath(), metaFile(r.id).toPath(),
            java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE)
        _version.value++
    }

    @Synchronized
    fun delete(id: String) {
        audioFile(id).delete(); oggFile(id).delete(); metaFile(id).delete()
        ServerSendStore.remove(id)
        _version.value++
    }

    /**
     * A transcript line that finished after the recording was saved (cloud uploads lag).
     * Attach it to every saved recording whose time range covers it.
     */
    @Synchronized
    fun attachLateLine(id: String, epochMs: Long, text: String) {
        for (r in listOfNotNull(load(id))) {
            if (epochMs >= r.startEpochMs - 2_000 && epochMs < r.startEpochMs + r.durationMs) {
                val off = (epochMs - r.startEpochMs).coerceAtLeast(0)
                if (r.lines.none { it.offsetMs == off && it.text == text }) {
                    save(r.copy(lines = r.lines + Line(off, text)))
                }
            }
        }
    }

    /** The library recording made from this gadget recording, if any. */
    @Synchronized
    fun findGadget(ref: String): Recording? = list().firstOrNull { it.gadget == ref }

    @Synchronized
    fun pruneOlderThan(days: Int) {
        if (days <= 0) return
        val cutoff = System.currentTimeMillis() - days * 86_400_000L
        list().filter { it.startEpochMs < cutoff }.forEach { delete(it.id) }
    }
}
