package io.github.wsimon98.baktraq.pickup

import android.content.Context
import android.util.Log
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import io.github.wsimon98.baktraq.data.Actions
import io.github.wsimon98.baktraq.data.Line
import io.github.wsimon98.baktraq.data.Prefs
import io.github.wsimon98.baktraq.data.RecordingStore
import io.github.wsimon98.baktraq.gadget.GadgetImport
import io.github.wsimon98.baktraq.gadget.PhoneTranscription
import io.github.wsimon98.baktraq.net.UnreachableException
import io.github.wsimon98.baktraq.server.ServerApi
import io.github.wsimon98.baktraq.server.ServerException
import io.github.wsimon98.baktraq.util.Fmt
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * "This phone turns the gadget's recordings into text": fetch the recordings your server holds for the
 * phone, turn them into text here, save them into the library and hand the text back.
 */
object GadgetPickup {
    private const val ONCE = "baktraq-pickup"
    private const val PERIODIC = "baktraq-pickup-periodic"
    private const val TAG = "baktraq"

    private val _state = MutableStateFlow<String?>(null)
    /** What the last pickup did, in plain words. */
    val state: StateFlow<String?> = _state

    private val busy = AtomicBoolean(false)
    @Volatile private var ledger: PickupLedger? = null

    private fun ledger(ctx: Context): PickupLedger =
        ledger ?: synchronized(this) { ledger ?: PickupLedger(File(ctx.filesDir, "pickup.json")).also { ledger = it } }

    private fun wanted(p: Prefs) = p.gadgetTranscriber == "phone" && p.hasServerAddress() && p.serverKey.isNotBlank()

    private fun constraints(p: Prefs) = Constraints.Builder()
        .setRequiredNetworkType(if (p.serverWifiOnly) NetworkType.UNMETERED else NetworkType.CONNECTED).build()

    /** Every 15 minutes, only while the mode is "phone" and a server is set. */
    fun schedule(ctx: Context) {
        val p = Prefs(ctx)
        val wm = WorkManager.getInstance(ctx)
        if (!wanted(p)) { wm.cancelUniqueWork(PERIODIC); return }
        val req = PeriodicWorkRequestBuilder<PickupWorker>(15, TimeUnit.MINUTES)
            .setConstraints(constraints(p))
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 60, TimeUnit.SECONDS)
            .build()
        wm.enqueueUniquePeriodicWork(PERIODIC, ExistingPeriodicWorkPolicy.UPDATE, req)
    }

    /** Pick up now (the app or the Gadget screen was opened, or the switch was set to "This phone"). */
    fun kick(ctx: Context) {
        val p = Prefs(ctx)
        if (!wanted(p)) return
        val req = OneTimeWorkRequestBuilder<PickupWorker>()
            .setConstraints(constraints(p))
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 60, TimeUnit.SECONDS)
            .build()
        WorkManager.getInstance(ctx).enqueueUniqueWork(ONCE, ExistingWorkPolicy.KEEP, req)
    }

    enum class Outcome { DONE, RETRY, STOP }

    /** One pickup run. Only one runs at a time; a second one started meanwhile returns at once. */
    fun run(ctx: Context, stopped: () -> Boolean): Outcome {
        if (!busy.compareAndSet(false, true)) return Outcome.DONE
        try {
            return runLocked(ctx, stopped)
        } finally {
            busy.set(false)
        }
    }

    private fun runLocked(ctx: Context, stopped: () -> Boolean): Outcome {
        val p = Prefs(ctx)
        if (!p.hasServerAddress() || p.serverKey.isBlank()) return Outcome.DONE
        val items = try {
            val st = ServerApi.status(p)
            if (st.transcriber.isNotBlank()) { p.gadgetTranscriber = st.transcriber; schedule(ctx) }
            if (st.transcriber != "phone") { _state.value = null; return Outcome.DONE }
            PhoneTranscription.problem(ctx, p)?.let {
                _state.value = "$it, so your server will do it after 30 minutes."
                return Outcome.DONE
            }
            ServerApi.waitingForPhone(p)
        } catch (e: UnreachableException) {
            _state.value = "Could not reach your server. Will try again."
            return Outcome.RETRY
        } catch (e: ServerException) {
            _state.value = if (e.badKey) "Wrong server key" else (e.message ?: "Server error")
            return if (e.permanent) Outcome.STOP else Outcome.RETRY
        } catch (e: Exception) {
            _state.value = "Could not check your server. Will try again."
            return Outcome.RETRY
        }
        if (items.isEmpty()) { _state.value = "Nothing waiting"; return Outcome.DONE }

        val l = ledger(ctx)
        var done = 0
        var failed = 0
        for (item in items) {
            if (stopped()) break
            try {
                if (pickOne(ctx, p, l, item)) done++
            } catch (e: UnreachableException) {
                failed++
                break   // no point trying the others now
            } catch (e: Exception) {
                failed++
                val n = l.failed(item.id)
                Log.w(TAG, "Pickup of one recording failed ($n): " + e.javaClass.simpleName)
            }
        }
        _state.value = when {
            failed > 0 && done > 0 -> "Turned $done into text; $failed will be tried again."
            failed > 0 -> "Could not finish $failed. Will try again."
            done > 0 -> "Turned $done into text"
            else -> "Nothing new waiting"
        }
        return if (failed > 0) Outcome.RETRY else Outcome.DONE
    }

    /** Returns true when the text was handed in for this item now. */
    private fun pickOne(ctx: Context, p: Prefs, l: PickupLedger, item: WaitingItem): Boolean {
        val ref = "server:" + item.id
        val inLibrary = RecordingStore.findGadget(ref)?.id
        val localId = when (val step = l.plan(item.id, inLibrary) { RecordingStore.load(it) != null }) {
            PickupStep.Skip -> return false
            is PickupStep.Finish -> step.localId
            PickupStep.Fetch -> {
                _state.value = "Fetching a recording from your server…"
                val ogg = File(ctx.filesDir, "pickup/${item.id}.ogg")
                try {
                    ServerApi.downloadAudio(p, item.id, ogg)
                    val start = item.startedAtMs ?: (System.currentTimeMillis() - item.seconds * 1000)
                    val title = item.title.ifBlank { "Gadget " + Fmt.title(start) }
                    val res = GadgetImport.import(ogg, title, start, item.seconds, item.bookmarks.map { it * 1000 }, ref)
                    l.picked(item.id, res.id)
                    if (!res.ok) { l.gaveUp(item.id); return false }   // your server will turn it into text
                    res.id
                } finally {
                    ogg.delete()
                }
            }
        }
        val rec = RecordingStore.load(localId) ?: return false
        if (rec.problem != null) { l.gaveUp(item.id); return false }
        if (rec.lines.isEmpty()) {
            _state.value = "Turning a recording into text…"
            Actions.transcribe(ctx, p, localId) {}?.let { throw IOException(it) }
        }
        val lines = RecordingStore.load(localId)?.lines.orEmpty()
        val text = lines.sortedBy { it.offsetMs }.filter { it.text.isNotBlank() }
            .joinToString("\n") { if (it.speaker.isBlank()) it.text.trim() else it.speaker.trim() + ": " + it.text.trim() }
        try {
            ServerApi.handInTranscript(p, item.id, text)
        } catch (e: ServerException) {
            if (e.code != ServerApi.ALREADY_DONE) throw e
            // The server got there first: the library copy keeps the server's text.
            val theirs = ServerApi.recording(p, item.id).transcript
            if (theirs.isNotBlank()) RecordingStore.update(localId) { r ->
                r.copy(lines = theirs.lines().filter { it.isNotBlank() }.map { Line(0, it.trim()) }, summary = null)
            }
        }
        l.done(item.id)
        return true
    }
}

class PickupWorker(ctx: Context, params: WorkerParameters) : Worker(ctx, params) {
    override fun doWork(): Result = when (GadgetPickup.run(applicationContext) { isStopped }) {
        GadgetPickup.Outcome.DONE -> Result.success()
        GadgetPickup.Outcome.RETRY -> if (runAttemptCount < 8) Result.retry() else Result.success()
        GadgetPickup.Outcome.STOP -> Result.failure()
    }
}
