package io.github.wsimon98.baktraq.data

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.provider.MediaStore
import androidx.core.content.FileProvider
import io.github.wsimon98.baktraq.transcribe.CloudApi
import io.github.wsimon98.baktraq.transcribe.CloudTranscriber
import io.github.wsimon98.baktraq.transcribe.DeviceModel
import io.github.wsimon98.baktraq.transcribe.DeviceTranscriber
import io.github.wsimon98.baktraq.transcribe.TranscriptListener
import io.github.wsimon98.baktraq.util.Fmt
import java.io.FileInputStream

/** Things you can do to a saved recording. All blocking: call from a background dispatcher. */
object Actions {
    private const val RATE = 16_000

    /** Transcribe a saved file, replacing its transcript. Returns an error message or null. */
    fun transcribe(ctx: Context, prefs: Prefs, id: String, progress: (Float) -> Unit): String? {
        val rec = RecordingStore.load(id) ?: return "Recording not found"
        if (!RecordingStore.audioFile(id).exists()) return rec.problem ?: "The audio could not be opened"
        val useCloud = when {
            prefs.engine == Engine.CLOUD && prefs.allowsApi() -> true
            DeviceModel.installed(ctx) -> false
            prefs.allowsApi() -> true
            else -> return "Download the on-device model or add an API key in Settings"
        }
        val lines = java.util.Collections.synchronizedList(mutableListOf<Line>())
        var err: String? = null
        val l = object : TranscriptListener {
            override fun onPartial(text: String) {}
            override fun onLine(sampleIndex: Long, text: String) { lines += Line(sampleIndex * 1000 / RATE, text) }
            override fun onError(msg: String) { err = msg }
        }
        val t = if (useCloud) CloudTranscriber(prefs, RATE, l, chunkSeconds = 30) else DeviceTranscriber(ctx, RATE, l)
        val file = RecordingStore.audioFile(id)
        val total = ((file.length() - 44) / 2).coerceAtLeast(1)
        FileInputStream(file).use { ins ->
            ins.skip(44)
            val bytes = ByteArray(RATE / 10 * 2)
            val pcm = ShortArray(RATE / 10)
            var pos = 0L
            while (true) {
                val r = ins.read(bytes); if (r <= 0) break
                val n = r / 2
                for (k in 0 until n) pcm[k] = ((bytes[2 * k].toInt() and 0xff) or (bytes[2 * k + 1].toInt() shl 8)).toShort()
                t.accept(pcm, n, pos)
                pos += n
                progress(pos.toFloat() / total)
                while (t.backlog() > (if (useCloud) 2 else 40)) Thread.sleep(30)
            }
        }
        t.finish()
        if (err != null) return err // keep existing transcript if a request failed
        RecordingStore.update(id) { it.copy(lines = lines.sortedBy { line -> line.offsetMs }) }
        return err
    }

    fun summarize(prefs: Prefs, id: String): String? {
        val rec = RecordingStore.load(id) ?: return "Recording not found"
        if (!prefs.allowsApi()) return "API processing disabled; enable it explicitly in Settings"
        if (rec.lines.isEmpty()) return "No transcript yet. Transcribe first."
        val body = rec.lines.joinToString("\n") { "[${Fmt.dur(it.offsetMs)}] ${if (it.speaker.isBlank()) "" else it.speaker + ": "}${it.text}" }
        val marks = if (rec.bookmarks.isEmpty()) "" else
            "\n\nThe user bookmarked these moments as important: " + rec.bookmarks.joinToString { Fmt.dur(it) }
        return try {
            val s = CloudApi.chat(prefs,
                "You summarize transcripts of real-world audio recordings captured on a phone. " +
                    "Reply in plain text (no markdown headers) with: a 1-2 sentence SUMMARY, then KEY POINTS as short " +
                    "bullet lines starting with '• ', then ACTION ITEMS (or 'none'). Pay extra attention to bookmarked moments. " +
                    "Be concise and do not invent details.",
                "Recorded ${rec.title}, length ${Fmt.dur(rec.durationMs)}.$marks\n\nTranscript:\n$body")
            RecordingStore.update(id) { it.copy(summary = s) }
            null
        } catch (t: Throwable) { t.message ?: t.toString() }
    }

    fun transcriptText(r: Recording): String = buildString {
        appendLine(r.title + " (" + Fmt.dur(r.durationMs) + ")")
        r.summary?.let { appendLine(); appendLine(it); appendLine() }
        val rows = r.lines.map { it.offsetMs to it.text } + r.bookmarks.map { it to "★ bookmark" }
        rows.sortedBy { it.first }.forEach { appendLine("[${Fmt.dur(it.first)}] ${it.second}") }
    }

    /** Copy audio to Music/baktraq and transcript to Documents/baktraq (visible to other apps). */
    fun export(ctx: Context, id: String): String {
        val r = RecordingStore.load(id) ?: return "Recording not found"
        if (!RecordingStore.audioFile(id).exists()) return r.problem ?: "The audio could not be opened"
        val name = "baktraq " + id.substringBeforeLast('-')
        val cr = ctx.contentResolver
        val audio = cr.insert(MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, "$name.wav")
            put(MediaStore.MediaColumns.MIME_TYPE, "audio/wav")
            put(MediaStore.MediaColumns.RELATIVE_PATH, "Music/baktraq")
        }) ?: return "Export failed"
        cr.openOutputStream(audio)!!.use { os -> RecordingStore.audioFile(id).inputStream().use { it.copyTo(os) } }
        if (r.lines.isNotEmpty() || r.summary != null) {
            cr.insert(MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, "$name.txt")
                put(MediaStore.MediaColumns.MIME_TYPE, "text/plain")
                put(MediaStore.MediaColumns.RELATIVE_PATH, "Documents/baktraq")
            })?.let { u -> cr.openOutputStream(u)!!.use { it.write(transcriptText(r).toByteArray()) } }
            return "Saved to Music/baktraq and Documents/baktraq"
        }
        return "Saved to Music/baktraq"
    }

    fun shareAudio(ctx: Context, id: String) {
        if (!RecordingStore.audioFile(id).exists()) return
        val uri = FileProvider.getUriForFile(ctx, ctx.packageName + ".files", RecordingStore.audioFile(id))
        ctx.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("audio/wav")
            .putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), "Share audio"))
    }

    fun shareText(ctx: Context, r: Recording) {
        ctx.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain")
            .putExtra(Intent.EXTRA_TEXT, transcriptText(r)), "Share transcript"))
    }
}
