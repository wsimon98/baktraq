package io.github.wsimon98.baktraq.audio

import android.content.Context
import android.util.Log
import io.github.wsimon98.baktraq.data.Recording
import io.github.wsimon98.baktraq.data.RecordingStore
import io.github.wsimon98.baktraq.server.ServerSend
import io.github.wsimon98.baktraq.util.Fmt
import java.io.File

/** Recover persisted raw audio after a process kill. Only directories present at app startup
 * are processed, so recovery never reads a live recorder. Failed recovery leaves its source intact. */
object Recovery {
    private const val RATE = 16_000
    fun start(ctx: Context) {
        val roots = listOf(File(ctx.filesDir, "ring"), File(ctx.cacheDir, "ring"))
        val sessions = roots.flatMap { it.listFiles()?.filter { f -> f.isDirectory }.orEmpty() }
        if (sessions.isEmpty()) return
        Thread({
            sessions.forEach { dir ->
                runCatching { recover(ctx.applicationContext, dir) }.onFailure { Log.e("baktraq", "Recovery retained: ${dir.name}", it) }
            }
        }, "recover-recordings").start()
    }

    private fun recover(ctx: Context, dir: File) {
        val session = dir.name.toLongOrNull() ?: return
        val files = dir.listFiles()?.filter { it.name.matches(Regex("seg_[0-9]+\\.pcm")) }
            ?.sortedBy { it.nameWithoutExtension.substringAfter('_').toLong() }.orEmpty()
        val segments = files.mapNotNull { f ->
            val start = f.nameWithoutExtension.substringAfter('_').toLong() * RATE * 10L
            val n = f.length() / 2
            if (n == 0L) null else Triple(f, start, start + n)
        }
        if (segments.isEmpty()) { dir.deleteRecursively(); return }
        // Recover the newest contiguous range, never join gaps as if they were audio.
        var contiguous = segments.last().second
        for (i in segments.lastIndex - 1 downTo 0) {
            if (segments[i].third != contiguous) break
            contiguous = segments[i].second
        }
        val end = segments.last().third
        val loop = runCatching { File(dir, "loop_samples").readText().toLong() }.getOrDefault(0L)
        val from = if (loop > 0 && !File(dir, "preserve_all").exists()) maxOf(contiguous, end - loop) else contiguous
        val parts = segments.mapNotNull { (f, a, b) ->
            val x = maxOf(a, from)
            if (b <= x) null else SegmentRing.Part(f, (x - a) * 2, (b - x) * 2)
        }
        val id = "recovered-$session"
        if (RecordingStore.load(id) == null || !RecordingStore.audioFile(id).exists()) {
            val tmp = RecordingStore.newTempAudio(id)
            SegmentRing.writeWav(SegmentRing.Snapshot(from, end - from, parts), RATE, tmp)
            RecordingStore.commitAudio(id, tmp)
            val start = session + from * 1000 / RATE
            RecordingStore.save(Recording(id, "Recovered " + Fmt.title(start), start,
                (end - from) * 1000 / RATE, emptyList(), emptyList(), null))
            ServerSend.onSaved(ctx, id)
        }
        dir.deleteRecursively()
    }
}
