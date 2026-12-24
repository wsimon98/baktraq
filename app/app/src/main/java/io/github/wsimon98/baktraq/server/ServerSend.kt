package io.github.wsimon98.baktraq.server

import android.content.Context
import android.content.SharedPreferences
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import io.github.wsimon98.baktraq.audio.M4a
import io.github.wsimon98.baktraq.data.Prefs
import io.github.wsimon98.baktraq.data.Recording
import io.github.wsimon98.baktraq.data.RecordingStore
import io.github.wsimon98.baktraq.net.UnreachableException
import io.github.wsimon98.baktraq.net.str
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONObject
import java.io.File
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.concurrent.TimeUnit

enum class SendState(val label: String) { NONE("not sent"), WAITING("waiting"), SENT("sent"), FAILED("failed") }

/** What we know about one recording's trip to your server. */
data class SendInfo(
    val state: SendState = SendState.NONE,
    /** The server's id for the recording (a string). */
    val serverId: String? = null,
    val error: String? = null,
    /** recorded / transcribed / saved / failed */
    val status: String? = null,
)

/** Per-recording send state, kept apart from the recording files so it survives restarts. */
object ServerSendStore {
    private var sp: SharedPreferences? = null
    private val _version = MutableStateFlow(0)
    val version: StateFlow<Int> = _version

    fun init(ctx: Context) {
        sp = ctx.getSharedPreferences("server_sends", Context.MODE_PRIVATE)
    }

    @Synchronized
    fun get(id: String): SendInfo {
        val s = sp?.getString(id, null) ?: return SendInfo()
        return runCatching {
            val o = JSONObject(s)
            SendInfo(
                state = runCatching { SendState.valueOf(o.getString("state")) }.getOrDefault(SendState.NONE),
                serverId = o.str("server_id").ifBlank { null },
                error = o.str("error").ifBlank { null },
                status = o.str("status").ifBlank { null },
            )
        }.getOrDefault(SendInfo())
    }

    @Synchronized
    fun put(id: String, i: SendInfo) {
        val o = JSONObject().put("state", i.state.name)
        i.serverId?.let { o.put("server_id", it) }
        i.error?.let { o.put("error", it) }
        i.status?.let { o.put("status", it) }
        sp?.edit()?.putString(id, o.toString())?.apply()
        _version.value++
    }

    @Synchronized
    fun update(id: String, f: (SendInfo) -> SendInfo) = put(id, f(get(id)))

    @Synchronized
    fun remove(id: String) {
        sp?.edit()?.remove(id)?.apply()
        _version.value++
    }

    @Synchronized
    fun waitingIds(): List<String> =
        sp?.all?.keys?.filter { get(it).state == SendState.WAITING }.orEmpty()
}

object ServerSend {
    const val TAG = "server-send"
    const val MAX_ATTEMPTS = 6
    /** Auto sends wait a little so late transcript lines can land in the saved recording first. */
    private const val AUTO_DELAY_SEC = 90L

    private fun workName(id: String) = "$TAG-$id"

    fun enqueue(ctx: Context, id: String, delaySec: Long = 0, replace: Boolean = true) {
        val p = Prefs(ctx)
        val req = OneTimeWorkRequestBuilder<ServerUploadWorker>()
            .setInputData(workDataOf("id" to id))
            .setConstraints(Constraints.Builder()
                .setRequiredNetworkType(if (p.serverWifiOnly) NetworkType.UNMETERED else NetworkType.CONNECTED).build())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
            .setInitialDelay(delaySec, TimeUnit.SECONDS)
            .addTag(TAG)
            .build()
        ServerSendStore.update(id) { it.copy(state = SendState.WAITING, error = null) }
        WorkManager.getInstance(ctx).enqueueUniqueWork(workName(id),
            if (replace) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP, req)
    }

    /** Called after every save (stop, SAVE THAT, quick saves, marks, recovery). */
    fun onSaved(ctx: Context, id: String) {
        val p = Prefs(ctx)
        if (p.serverSend && p.serverAuto) runCatching { enqueue(ctx, id, AUTO_DELAY_SEC, replace = false) }
    }

    /** The master switch was turned off: stop pending sends. */
    fun cancelAll(ctx: Context) {
        WorkManager.getInstance(ctx).cancelAllWorkByTag(TAG)
        ServerSendStore.waitingIds().forEach { id -> ServerSendStore.update(id) { it.copy(state = SendState.NONE) } }
    }

    /** The Wi-Fi-only option changed: re-queue pending sends with the new constraint. */
    fun requeueWaiting(ctx: Context) {
        ServerSendStore.waitingIds().forEach { enqueue(ctx, it) }
    }

    /** What is missing before a send can work, or null. */
    fun missing(p: Prefs): String? = when {
        !p.serverSend -> "Turn on \"Send recordings to your server\" in Settings"
        !p.hasServerAddress() -> "Add your server in Settings"
        p.serverKey.isBlank() -> "Add the server key in Settings"
        else -> null
    }

    /** Ask your server for the current status of a sent recording. Returns an error message or null. */
    fun refresh(ctx: Context, id: String): String? {
        val p = Prefs(ctx)
        val sid = ServerSendStore.get(id).serverId ?: return null
        if (!p.hasServerAddress()) return "Add your server in Settings"
        if (p.serverKey.isBlank()) return "Add the server key in Settings"
        return try {
            val r = ServerApi.recording(p, sid)
            ServerSendStore.update(id) { it.copy(status = r.status.ifBlank { it.status }) }
            null
        } catch (e: UnreachableException) {
            "Could not reach your server to refresh"
        } catch (e: Exception) {
            e.message ?: "Could not refresh"
        }
    }

    fun fields(r: Recording): List<Pair<String, String>> {
        val f = mutableListOf(
            "client_id" to r.id.take(64),
            "started_at" to Instant.ofEpochMilli(r.startEpochMs).truncatedTo(ChronoUnit.SECONDS).toString(),
            "duration_sec" to ((r.durationMs + 500) / 1000).toString(),
        )
        if (r.title.isNotBlank()) f += "title" to r.title
        if (r.bookmarks.isNotEmpty()) f += "bookmarks" to r.bookmarks.sorted().joinToString(",") { (it / 1000).toString() }
        val text = r.lines.sortedBy { it.offsetMs }.filter { it.text.isNotBlank() }
            .joinToString("\n") { if (it.speaker.isBlank()) it.text.trim() else it.speaker.trim() + ": " + it.text.trim() }
        if (text.isNotBlank()) f += "transcript" to text
        return f
    }
}

class ServerUploadWorker(ctx: Context, params: WorkerParameters) : Worker(ctx, params) {
    override fun doWork(): Result {
        val id = inputData.getString("id") ?: return Result.failure()
        val p = Prefs(applicationContext)
        fun failed(msg: String): Result {
            ServerSendStore.update(id) { it.copy(state = SendState.FAILED, error = msg) }
            return Result.failure()
        }
        fun retry(msg: String): Result {
            if (runAttemptCount + 1 >= ServerSend.MAX_ATTEMPTS) return failed(msg)
            ServerSendStore.update(id) { it.copy(state = SendState.WAITING, error = "$msg. Will try again.") }
            return Result.retry()
        }
        if (!p.serverSend) {
            ServerSendStore.update(id) { it.copy(state = SendState.NONE) }
            return Result.success()
        }
        val rec = RecordingStore.load(id)
        val wav = RecordingStore.audioFile(id)
        if (rec == null || !wav.exists()) { ServerSendStore.remove(id); return Result.success() }
        if (!p.hasServerAddress()) return failed("Add your server in Settings")
        if (p.serverKey.isBlank()) return failed("Add the server key in Settings")

        var temp: File? = null
        return try {
            var audio = wav
            if (wav.length() > ServerApi.MAX_BYTES) {
                temp = File(applicationContext.cacheDir, "server-send/$id.m4a").apply { parentFile?.mkdirs(); delete() }
                M4a.fromWav(wav, temp)
                audio = temp
                if (audio.length() > ServerApi.MAX_BYTES) return failed("Too large for your server (max 500 MB)")
            }
            val res = ServerApi.upload(p, audio, ServerSend.fields(rec))
            ServerSendStore.update(id) {
                SendInfo(SendState.SENT, serverId = res.id, status = res.status.ifBlank { null })
            }
            Result.success()
        } catch (e: UnreachableException) {
            retry("Your server is not reachable")
        } catch (e: ServerException) {
            if (e.permanent) failed(e.message ?: "Refused by your server") else retry(e.message ?: "Server error")
        } catch (e: Exception) {
            retry(e.message ?: e.javaClass.simpleName)
        } finally {
            temp?.delete()
        }
    }
}
