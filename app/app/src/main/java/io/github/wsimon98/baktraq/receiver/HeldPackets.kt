package io.github.wsimon98.baktraq.receiver

import io.github.wsimon98.baktraq.util.Json
import io.github.wsimon98.baktraq.util.list
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING

/** Past pieces, in the order they were saved. Packet numbers can jump, but audio duration cannot. */
internal class HeldPackets(dir: File) {
    data class Entry(val next: Long = 0, val samples: Long = 0)

    private val file = File(dir, "held-packets.json")
    private val entries = linkedMapOf<String, Entry>()

    init {
        val saved = readNote(file)
        saved.orEmpty().forEach { (id, value) ->
            val fields = value as? List<*> ?: return@forEach
            val next = fields.getOrNull(0) as? Long ?: return@forEach
            val samples = fields.getOrNull(1) as? Long ?: return@forEach
            if (RecordReceiver.ID_RE.matches(id) && next > 0 && samples > 0) entries[id] = Entry(next, samples)
        }
        trim(entries)
    }

    operator fun get(id: String): Entry = entries[id] ?: Entry()

    fun save(id: String, entry: Entry) {
        if (entry.next <= get(id).next) return
        val updated = LinkedHashMap(entries)
        updated.remove(id)
        updated[id] = entry
        trim(updated)
        writeNote(file, updated.mapValues { (_, v) -> listOf(v.next, v.samples) })
        entries.clear()
        entries.putAll(updated)
    }

    private fun trim(map: LinkedHashMap<String, Entry>) {
        while (map.size > 300) map.remove(map.keys.first())
    }
}

internal fun readNote(file: File): Map<String, Any?>? =
    runCatching { Json.obj(file.readText()) }.getOrNull()

internal fun writeNote(file: File, fields: Map<String, Any?>) {
    val tmp = File(file.path + ".tmp")
    FileOutputStream(tmp).use {
        it.write(Json.write(fields).toByteArray())
        it.fd.sync()
    }
    Files.move(tmp.toPath(), file.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
}

/** Each run maps a piece-local packet index to the gadget's packet number, including after gaps. */
internal fun nextRecoveredPacket(note: Map<String, Any?>, packets: Long): Long? =
    note.list("runs").asReversed().firstNotNullOfOrNull { run ->
        val fields = run as? List<*> ?: return@firstNotNullOfOrNull null
        val index = fields.getOrNull(0) as? Long ?: return@firstNotNullOfOrNull null
        val number = fields.getOrNull(1) as? Long ?: return@firstNotNullOfOrNull null
        if (index in 0 until packets && number >= 0) number + (packets - index) else null
    }
