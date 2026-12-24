package io.github.wsimon98.baktraq.gadget

import android.content.Context
import android.util.Log
import io.github.wsimon98.baktraq.audio.AudioDecode
import io.github.wsimon98.baktraq.data.Actions
import io.github.wsimon98.baktraq.data.Engine
import io.github.wsimon98.baktraq.data.Prefs
import io.github.wsimon98.baktraq.data.Recording
import io.github.wsimon98.baktraq.data.RecordingStore
import io.github.wsimon98.baktraq.transcribe.DeviceModel
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** Turns a gadget's Ogg Opus file into a normal library recording, stored like phone recordings. */
object GadgetImport {
    const val PROBLEM = "Received, could not be opened"
    private const val RATE = 16_000
    private const val TAG = "baktraq"

    class Result(val id: String, val ok: Boolean)

    /**
     * Decode [ogg] into a new library recording. On success the caller may delete [ogg]. If it cannot be
     * decoded, [ogg] is moved beside the library entry (which says so) rather than lost.
     */
    fun import(
        ogg: File, title: String, startMs: Long, seconds: Long, bookmarksMs: List<Long>, ref: String,
        continuesGadgetId: String? = null, durationMs: Long = seconds * 1000,
    ): Result {
        val id = java.util.UUID.randomUUID().toString()
        val tmp = RecordingStore.newTempAudio(id)
        return try {
            val samples = AudioDecode.toWav(ogg, tmp, RATE)
            importWav(tmp, title, startMs, samples * 1000 / RATE, ref, id, bookmarksMs, continuesGadgetId)
        } catch (t: Throwable) {
            tmp.delete()
            Log.w(TAG, "Gadget audio could not be opened: " + t.javaClass.simpleName)
            Files.move(ogg.toPath(), RecordingStore.oggFile(id).toPath(), StandardCopyOption.REPLACE_EXISTING)
            RecordingStore.save(Recording(id, title, startMs, durationMs, emptyList(),
                bookmarksMs.filter { it in 0..durationMs }.distinct(), null, gadget = ref,
                continuesGadgetId = continuesGadgetId, problem = PROBLEM))
            Result(id, false)
        }
    }

    fun importWav(wav: File, title: String, startMs: Long, dur: Long, ref: String,
                  id: String = java.util.UUID.randomUUID().toString(), bookmarksMs: List<Long> = emptyList(),
                  continuesGadgetId: String? = null): Result {
        RecordingStore.commitAudio(id, wav)
        RecordingStore.save(Recording(id, title, startMs, dur, emptyList(),
            bookmarksMs.filter { it in 0..dur }.distinct(), null, gadget = ref, continuesGadgetId = continuesGadgetId))
        return Result(id, true)
    }

    /** Try opening a kept received file again. Returns an error message or null. */
    fun retry(id: String): String? {
        val r = RecordingStore.load(id) ?: return "Recording not found"
        val ogg = RecordingStore.oggFile(id)
        if (!ogg.exists()) return "The received file is gone"
        val tmp = RecordingStore.newTempAudio(id)
        return try {
            val samples = AudioDecode.toWav(ogg, tmp, RATE)
            RecordingStore.commitAudio(id, tmp)
            RecordingStore.save(r.copy(durationMs = samples * 1000 / RATE, problem = null))
            ogg.delete()
            null
        } catch (t: Throwable) {
            tmp.delete()
            "Still could not be opened"
        }
    }
}

/** Whether this phone can turn recordings into text with the engine chosen in Settings. */
object PhoneTranscription {
    /** Why not, in plain words, or null when it can. */
    fun problem(ctx: Context, p: Prefs): String? = when {
        p.engine == Engine.OFF -> "Transcription is off in Settings"
        p.engine == Engine.DEVICE && !DeviceModel.installed(ctx) && !p.allowsApi() -> "The on-device model is not downloaded"
        p.engine == Engine.CLOUD && !p.allowsApi() && !DeviceModel.installed(ctx) -> "The cloud API is not allowed, or has no key"
        else -> null
    }

    /** Transcribe a saved recording now if this phone can. Returns an error message or null. Blocking. */
    fun transcribeIfReady(ctx: Context, p: Prefs, id: String): String? {
        if (problem(ctx, p) != null) return null
        return Actions.transcribe(ctx, p, id) {}
    }
}
