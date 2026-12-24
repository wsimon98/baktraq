package io.github.wsimon98.baktraq.service

import android.content.Context
import android.util.Log
import io.github.wsimon98.baktraq.audio.AudioDecode
import io.github.wsimon98.baktraq.data.Prefs
import io.github.wsimon98.baktraq.data.RecordingStore
import io.github.wsimon98.baktraq.gadget.GadgetImport
import io.github.wsimon98.baktraq.gadget.PhoneTranscription
import io.github.wsimon98.baktraq.loop.LoopStore
import io.github.wsimon98.baktraq.receiver.LoopPiece
import io.github.wsimon98.baktraq.receiver.RecordReceiver
import io.github.wsimon98.baktraq.receiver.readNote
import io.github.wsimon98.baktraq.server.ServerSend
import io.github.wsimon98.baktraq.util.Fmt
import java.io.File
import java.util.concurrent.Executors

/** All changes to the loop index, including screen actions while listening is off, are ordered here. */
object GadgetLoops {
    @Volatile var receiver: RecordReceiver? = null
    private val worker = Executors.newSingleThreadExecutor()
    private val imports = Executors.newSingleThreadExecutor()
    private var store: LoopStore? = null
    private const val STALE_MS = 6 * 3600_000L

    private fun submit(ctx: Context, action: LoopStore.(Context) -> Unit) {
        val app = ctx.applicationContext
        worker.execute {
            runCatching {
                val loop = store ?: LoopStore(File(app.filesDir, "loop")) { src, dest ->
                    AudioDecode.toWav(src, dest)
                }.also { store = it }
                loop.action(app)
                val held = loop.spanMs()
                GadgetReceiver.update { it.copy(heldMs = held) }
            }.onFailure {
                Log.e("baktraq", "Loop operation failed", it)
                note("Could not update the loop")
            }
        }
    }

    private fun note(text: String?) = GadgetReceiver.update { it.copy(loopNote = text) }

    fun keep(ctx: Context, minutes: Int) {
        val now = System.currentTimeMillis()
        submit(ctx) { app ->
            val id = GadgetReceiver.state.value.recordings.firstOrNull { it.loop && !it.madeEarlier }?.id
            mark(id.orEmpty(), now, "keep", minutes * 60000L)
            if (id == null) advance("", now, true)
            else receiver?.cutLoop(id)   // the piece being written ends here; the keep is made when it arrives
            drain(app)
        }
    }

    fun wipe(ctx: Context) {
        val app = ctx.applicationContext
        kotlin.concurrent.thread(name = "wipe-loop") {
            val clear = { submit(app) { wipe(); note(null) } }
            runCatching { receiver?.wipeLoop(clear) ?: clear() }.onFailure { note("Could not wipe the loop") }
        }
    }

    private fun LoopStore.trimWindow(app: Context) =
        trim(System.currentTimeMillis(), Prefs(app).loopWindowMinutes * 60000L)

    fun trim(ctx: Context) = submit(ctx) { app ->
        closeStale(System.currentTimeMillis(), STALE_MS)
        trimWindow(app)
        drain(app)
    }

    fun mark(ctx: Context, id: String, time: Long, kind: String) = submit(ctx) { app ->
        mark(id, time, kind, Prefs(app).keepMinutes * 60000L)
        if (kind == "keep" || kind == "end") receiver?.cutLoop(id)
        lastEnd(id)?.let { advance(id, it) }
        drain(app)
    }

    fun piece(ctx: Context, piece: LoopPiece) = submit(ctx) { app ->
        add(piece)
        advance(piece.id, piece.startedAtMs + piece.durationMs)
        trimWindow(app)
        drain(app)
    }

    fun end(ctx: Context, id: String, time: Long) = submit(ctx) { app ->
        advance(id, time, stopped = true)
        drain(app)
    }

    /** Run before accepting new sessions. A process death ends all formerly active loops. */
    fun recover(ctx: Context, files: List<File>, ordinary: (File) -> Unit) = submit(ctx) { app ->
        val recovered = mutableListOf<LoopPiece>()
        for (file in files) {
            val fields = readNote(File(file.parentFile, file.nameWithoutExtension + ".json"))
            if (fields?.get("loop") != true) {
                ordinary(file)
                continue
            }
            val rec = RecordReceiver.recover(file) ?: continue
            RecordReceiver.recoveredLoop(rec)?.let { recovered += it }
        }
        for (piece in recovered.sortedBy { it.startedAtMs }) {
            add(piece)
            for (m in piece.marks) {
                val time = piece.startedAtMs + m.positionMs
                if (pending.none { it.id == piece.id && it.to == time })
                    mark(piece.id, time, m.kind, Prefs(app).keepMinutes * 60000L)
            }
        }
        pending.map { it.id }.distinct().forEach { advance(it, lastEnd(it) ?: 0, stopped = true) }
        trimWindow(app)
        drain(app)
    }

    private fun LoopStore.drain(app: Context) {
        for (r in pending.filter { it.ready }) {
            val ref = "loop:${r.id}:${r.from}:${r.to}"
            if (RecordingStore.findGadget(ref) == null) {
                val kept = keep(r.from, checkNotNull(r.to))
                if (kept == null) note("No loop audio in that time")
                else {
                    val result = GadgetImport.importWav(kept.file, "Loop, " + Fmt.title(kept.startedAtMs),
                        kept.startedAtMs, kept.durationMs, ref)
                    note("Kept ${Fmt.dur(kept.durationMs)}")
                    imports.execute {
                        PhoneTranscription.transcribeIfReady(app, Prefs(app), result.id)
                        ServerSend.onSaved(app, result.id)
                    }
                }
            }
            complete(r)
        }
    }
}
