package io.github.wsimon98.baktraq.pickup

import io.github.wsimon98.baktraq.util.Json
import io.github.wsimon98.baktraq.util.int
import io.github.wsimon98.baktraq.util.list
import io.github.wsimon98.baktraq.util.long
import io.github.wsimon98.baktraq.util.string
import java.io.File
import java.time.Instant
import java.time.OffsetDateTime

/** A gadget recording on your server that waits for this phone to turn it into text. */
data class WaitingItem(
    val id: String,
    val gadget: String,
    val title: String,
    val startedAt: String,
    val seconds: Long,
    /** Whole seconds from the start. */
    val bookmarks: List<Long>,
    val bytes: Long,
    /** Seconds until the server does it itself. */
    val expiresIn: Long,
) {
    val startedAtMs: Long? get() = PickupParse.epochMs(startedAt)
}

/** Reads the server's answers. Plain Kotlin, so it is tested on the JVM. */
object PickupParse {
    /** The items of `GET /api/recordings?status=waiting_for_phone`. Items without an id are skipped. */
    fun waiting(body: String): List<WaitingItem> {
        val o = Json.obj(body) ?: throw IllegalArgumentException("Unexpected answer from your server")
        return o.list("recordings").mapNotNull { Json.asObj(it) }
            .filter { it["status"] == null || it.string("status") == "waiting_for_phone" }
            .mapNotNull { r ->
                val id = r.string("id").ifBlank { (r["id"] as? Number)?.toString() ?: "" }
                if (id.isBlank()) null else WaitingItem(
                    id = id,
                    gadget = r.string("gadget"),
                    title = r.string("title"),
                    startedAt = r.string("started_at"),
                    seconds = r.long("seconds"),
                    bookmarks = r.list("bookmarks").mapNotNull { (it as? Number)?.toLong() }.filter { it >= 0 },
                    bytes = r.long("bytes"),
                    expiresIn = r.long("expires_in"),
                )
            }
    }

    /** `transcriber` and `waiting_for_phone` from `GET /api/status`. */
    fun transcriber(body: String): Pair<String, Int> {
        val o = Json.obj(body) ?: return "" to 0
        return o.string("transcriber") to o.int("waiting_for_phone")
    }

    /** The server's transcript from `GET /api/recordings/<id>`. */
    fun transcript(body: String): String = Json.obj(body)?.string("transcript") ?: ""

    fun error(body: String): Pair<String, String>? =
        Json.obj(body)?.let { it.string("code") to it.string("error") }

    fun epochMs(s: String): Long? {
        if (s.isBlank()) return null
        return runCatching { Instant.parse(s).toEpochMilli() }.getOrNull()
            ?: runCatching { OffsetDateTime.parse(s).toInstant().toEpochMilli() }.getOrNull()
    }
}

/** What to do with one waiting item. */
sealed class PickupStep {
    /** Already handed in, given up, or tried too often: leave it to the server. */
    data object Skip : PickupStep()
    /** The library already has it (as [localId]): only transcribe if needed and hand the text in. */
    data class Finish(val localId: String) : PickupStep()
    /** Download, decode, save into the library, transcribe, hand in. */
    data object Fetch : PickupStep()
}

/**
 * Which server recordings this phone already picked up, kept in a small file so the same recording is never
 * picked up twice, even after the library copy is deleted.
 */
class PickupLedger(private val file: File, private val now: () -> Long = System::currentTimeMillis) {
    enum class State { PICKED, DONE, GAVE_UP }

    data class Entry(val state: State, val localId: String?, val failures: Int, val at: Long)

    private val entries = LinkedHashMap<String, Entry>()

    init { load() }

    @Synchronized fun get(serverId: String): Entry? = entries[serverId]

    /**
     * Decide for one item. [libraryLocalId] is the library recording that already holds this server id, if any
     * (found from the library itself, in case this file was lost).
     */
    @Synchronized
    fun plan(serverId: String, libraryLocalId: String?, libraryHas: (String) -> Boolean): PickupStep {
        val e = entries[serverId]
        return when {
            e?.state == State.DONE || e?.state == State.GAVE_UP -> PickupStep.Skip
            e != null && e.failures >= MAX_FAILURES -> PickupStep.Skip
            e?.localId != null && libraryHas(e.localId) -> PickupStep.Finish(e.localId)
            // Picked before, but the library copy is gone (deleted by the user): do not fetch it again.
            e?.state == State.PICKED && e.localId != null -> PickupStep.Skip
            libraryLocalId != null -> PickupStep.Finish(libraryLocalId)
            else -> PickupStep.Fetch
        }
    }

    @Synchronized fun picked(serverId: String, localId: String) = put(serverId) { Entry(State.PICKED, localId, it?.failures ?: 0, now()) }
    @Synchronized fun done(serverId: String) = put(serverId) { Entry(State.DONE, it?.localId, it?.failures ?: 0, now()) }
    @Synchronized fun gaveUp(serverId: String) = put(serverId) { Entry(State.GAVE_UP, it?.localId, it?.failures ?: 0, now()) }

    /** One more failure; returns how many so far. */
    @Synchronized
    fun failed(serverId: String): Int {
        val e = put(serverId) { Entry(it?.state ?: State.PICKED, it?.localId, (it?.failures ?: 0) + 1, now()) }
        return e.failures
    }

    @Synchronized fun size() = entries.size

    private fun put(id: String, f: (Entry?) -> Entry): Entry {
        val e = f(entries[id])
        entries.remove(id)
        entries[id] = e
        while (entries.size > MAX_ENTRIES) entries.remove(entries.keys.first())
        save()
        return e
    }

    private fun load() {
        val o = runCatching { Json.obj(file.readText()) }.getOrNull() ?: return
        o.list("entries").mapNotNull { Json.asObj(it) }.sortedBy { it.long("at") }.forEach { m ->
            val id = m.string("id")
            val st = runCatching { State.valueOf(m.string("state")) }.getOrNull()
            if (id.isNotBlank() && st != null) {
                entries[id] = Entry(st, m.string("local").ifBlank { null }, m.int("failures"), m.long("at"))
            }
        }
    }

    private fun save() {
        val list = entries.map { (id, e) ->
            mapOf("id" to id, "state" to e.state.name, "local" to (e.localId ?: ""), "failures" to e.failures, "at" to e.at)
        }
        file.parentFile?.mkdirs()
        val tmp = File(file.path + ".tmp")
        tmp.writeText(Json.write(mapOf("entries" to list)))
        if (!tmp.renameTo(file)) { file.delete(); tmp.renameTo(file) }
    }

    companion object {
        const val MAX_FAILURES = 5
        const val MAX_ENTRIES = 2000
    }
}
