package io.github.wsimon98.baktraq.server

import io.github.wsimon98.baktraq.data.Prefs
import io.github.wsimon98.baktraq.net.Body
import io.github.wsimon98.baktraq.net.HomeAway
import io.github.wsimon98.baktraq.net.Http
import io.github.wsimon98.baktraq.net.HttpResult
import io.github.wsimon98.baktraq.net.UnreachableException
import io.github.wsimon98.baktraq.net.str
import org.json.JSONArray
import org.json.JSONObject
import io.github.wsimon98.baktraq.pickup.PickupParse
import io.github.wsimon98.baktraq.pickup.WaitingItem
import java.io.File
import java.io.IOException
import java.net.URLEncoder

/** An error answer from your server (it was reached). [message] is the server's own sentence when it sent one. */
class ServerException(val http: Int, val code: String?, msg: String) : IOException(msg) {
    /** Retrying will not help. */
    val permanent: Boolean get() = http in 400..499 && http != 408 && http != 429
    val badKey: Boolean get() = code == "BAD_KEY" || http == 401 || http == 403
}

data class GadgetRecordingNow(val id: String, val seconds: Long)

data class GadgetInfo(
    val name: String,
    /** null: the server has not seen it since it started. */
    val seenSecondsAgo: Long?,
    /** null: not recording. */
    val recording: GadgetRecordingNow?,
)

data class ServerStatus(
    val server: String,
    val api: Int,
    val transcription: Boolean,
    val gadgets: List<GadgetInfo>,
    /** Who turns gadget recordings into text: "phone", "server", or "" from an older server. */
    val transcriber: String = "",
    /** Gadget recordings waiting for this phone to turn them into text. */
    val waitingForPhone: Int = 0,
)

data class ServerRecording(
    val id: String,
    val source: String,
    val gadget: String,
    val title: String,
    val startedAt: String,
    val seconds: Long,
    val bookmarks: List<Long>,
    val status: String,
    val hasTranscript: Boolean,
    /** Only filled by [ServerApi.recording]. */
    val transcript: String = "",
)

data class RecordingNow(val id: String, val gadget: String, val seconds: Long)

data class RecordingList(val recordings: List<ServerRecording>, val recordingNow: List<RecordingNow>)

data class UploadResult(val id: String, val status: String)

/** Client for the baktraq server's API. Every call sends the server key as a bearer token. */
object ServerApi {
    /** Files larger than this are refused by the server. */
    const val MAX_BYTES = 500L * 1024 * 1024
    private val route = HomeAway()

    private fun headers(p: Prefs) = mapOf(
        "Authorization" to "Bearer ${p.serverKey}",
        "Accept" to "application/json",
    )

    private fun get(p: Prefs, pathAndQuery: String): HttpResult =
        route.call(p.serverHome, p.serverAway) { base, connectMs ->
            Http.call(base + pathAndQuery, headers = headers(p), connectMs = connectMs, readMs = 20_000)
        }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    private fun fail(r: HttpResult): Nothing {
        val code = r.errorCode()
        val msg = r.error() ?: when {
            code == "BAD_KEY" || r.code == 401 || r.code == 403 -> "Wrong server key"
            code == "TOO_LARGE" || r.code == 413 -> "Too large for your server (max 500 MB)"
            r.code == 404 -> "Not found on your server"
            else -> "Server error (HTTP ${r.code})"
        }
        throw ServerException(r.code, code, msg)
    }

    private fun okJson(r: HttpResult): JSONObject {
        if (!r.ok) fail(r)
        return r.json() ?: throw ServerException(r.code, null, "Unexpected answer from your server")
    }

    private fun optLongOrNull(o: JSONObject?, k: String): Long? =
        if (o == null || !o.has(k) || o.isNull(k)) null else o.optLong(k)

    fun status(p: Prefs): ServerStatus {
        val o = okJson(get(p, "/api/status"))
        val arr = o.optJSONArray("gadgets") ?: JSONArray()
        val gadgets = (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }.map { g ->
            val rec = g.optJSONObject("recording")
            GadgetInfo(
                name = g.str("name"),
                seenSecondsAgo = optLongOrNull(g, "seen_seconds_ago"),
                recording = rec?.let { GadgetRecordingNow(it.str("id"), it.optLong("seconds")) },
            )
        }
        return ServerStatus(o.str("server"), o.optInt("api"), o.optBoolean("transcription"), gadgets,
            transcriber = o.str("transcriber"), waitingForPhone = o.optInt("waiting_for_phone"))
    }

    private fun parseRecording(o: JSONObject): ServerRecording {
        val bm = o.optJSONArray("bookmarks") ?: JSONArray()
        return ServerRecording(
            id = o.str("id"),
            source = o.str("source"),
            gadget = o.str("gadget"),
            title = o.str("title"),
            startedAt = o.str("started_at"),
            seconds = o.optLong("seconds"),
            bookmarks = (0 until bm.length()).map { bm.optLong(it) },
            status = o.str("status"),
            hasTranscript = o.optBoolean("has_transcript"),
            transcript = o.str("transcript"),
        )
    }

    /** Newest first. [source] is "gadget", "phone" or null for both. */
    fun recordings(p: Prefs, source: String? = null, limit: Int = 100): RecordingList {
        val query = buildString {
            append("/api/recordings?limit=").append(limit)
            if (!source.isNullOrBlank()) append("&source=").append(enc(source))
        }
        val o = okJson(get(p, query))
        val arr = o.optJSONArray("recordings") ?: JSONArray()
        val now = o.optJSONArray("recording_now") ?: JSONArray()
        return RecordingList(
            (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }.map { parseRecording(it) },
            (0 until now.length()).mapNotNull { now.optJSONObject(it) }
                .map { RecordingNow(it.str("id"), it.str("gadget"), it.optLong("seconds")) },
        )
    }

    /** One recording, with its transcript. */
    fun recording(p: Prefs, id: String): ServerRecording =
        parseRecording(okJson(get(p, "/api/recordings/" + enc(id))))

    /** Upload one audio file with its form fields. Sending the same client_id again is safe. */
    fun upload(p: Prefs, audio: File, fields: List<Pair<String, String>>): UploadResult {
        val boundary = "----baktraq" + System.nanoTime()
        val head = StringBuilder()
        for ((k, v) in fields) {
            head.append("--$boundary\r\nContent-Disposition: form-data; name=\"$k\"\r\n\r\n$v\r\n")
        }
        val mime = when (audio.extension.lowercase()) {
            "m4a", "mp4" -> "audio/mp4"
            "mp3" -> "audio/mpeg"
            else -> "audio/wav"
        }
        head.append("--$boundary\r\nContent-Disposition: form-data; name=\"audio\"; filename=\"${audio.name}\"\r\n")
        head.append("Content-Type: $mime\r\n\r\n")
        val pre = head.toString().toByteArray(Charsets.UTF_8)
        val post = "\r\n--$boundary--\r\n".toByteArray()
        val body = Body("multipart/form-data; boundary=$boundary", pre.size + audio.length() + post.size) { out ->
            out.write(pre)
            audio.inputStream().use { it.copyTo(out, 64 * 1024) }
            out.write(post)
        }
        val r = route.call(p.serverHome, p.serverAway) { base, connectMs ->
            Http.call("$base/api/upload", "POST", headers(p), body, connectMs = connectMs, readMs = 120_000)
        }
        val o = okJson(r)
        val id = o.str("id")
        if (id.isBlank()) throw ServerException(r.code, null, "Unexpected answer from your server")
        return UploadResult(id, o.str("status"))
    }

    private fun post(p: Prefs, path: String, body: JSONObject): HttpResult =
        route.call(p.serverHome, p.serverAway) { base, connectMs ->
            Http.call(base + path, "POST", headers(p), Body.json(body), connectMs = connectMs, readMs = 30_000)
        }

    /** Choose who turns the gadget's recordings into text: "phone" or "server". Returns the server's answer. */
    fun setTranscriber(p: Prefs, mode: String): String =
        okJson(post(p, "/api/transcriber", JSONObject().put("mode", mode))).str("transcriber")

    /** Gadget recordings waiting for this phone to turn them into text. */
    fun waitingForPhone(p: Prefs): List<WaitingItem> {
        val r = get(p, "/api/recordings?status=waiting_for_phone&limit=100")
        if (!r.ok) fail(r)
        return try { PickupParse.waiting(r.body) } catch (e: IllegalArgumentException) {
            throw ServerException(r.code, null, "Unexpected answer from your server")
        }
    }

    /** Download a recording's audio (Ogg Opus) into [dest]. */
    fun downloadAudio(p: Prefs, id: String, dest: File) {
        val r = route.call(p.serverHome, p.serverAway) { base, connectMs ->
            Http.download(base + "/api/recordings/" + enc(id) + "/audio", dest, headers(p) - "Accept",
                connectMs = connectMs, readMs = 60_000, maxBytes = MAX_BYTES)
        }
        if (!r.ok) fail(r)
    }

    /**
     * Hand in the text this phone made. Safe to repeat. Throws a [ServerException] with code
     * [ALREADY_DONE] when the server got there first.
     */
    fun handInTranscript(p: Prefs, id: String, transcript: String) {
        okJson(post(p, "/api/recordings/" + enc(id) + "/transcript", JSONObject().put("transcript", transcript)))
    }

    const val ALREADY_DONE = "ALREADY_DONE"

    /** One line for the Settings "Test" button. */
    fun test(p: Prefs): String = try {
        when {
            !p.hasServerAddress() -> "No address set"
            p.serverKey.isBlank() -> "Add the server key first"
            else -> {
                val st = status(p)
                if (st.server != "baktraq") "Reached, but it is not a baktraq server"
                else "Reached (" + (if (route.lastWasHome) "home" else "away") + ")"
            }
        }
    } catch (e: ServerException) {
        if (e.badKey) "Wrong key" else "Reached, but: " + e.message
    } catch (e: UnreachableException) {
        "Not reachable"
    } catch (e: Exception) {
        "Not reachable (" + (e.message ?: e.javaClass.simpleName) + ")"
    }

    /** A server status in plain words. */
    fun statusWords(status: String?): String = when (status) {
        "recorded" -> "waiting to be turned into text"
        "transcribed" -> "turned into text"
        "saved" -> "saved (no transcription set up)"
        "failed" -> "could not be turned into text"
        "waiting_for_phone" -> "waiting for this phone to turn it into text"
        null, "" -> "received"
        else -> status
    }
}
