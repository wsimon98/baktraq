package io.github.wsimon98.baktraq.service

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import io.github.wsimon98.baktraq.R
import io.github.wsimon98.baktraq.data.Prefs
import io.github.wsimon98.baktraq.data.RecordingStore
import io.github.wsimon98.baktraq.gadget.GadgetImport
import io.github.wsimon98.baktraq.gadget.PhoneTranscription
import io.github.wsimon98.baktraq.receiver.Finished
import io.github.wsimon98.baktraq.receiver.LiveRecording
import io.github.wsimon98.baktraq.receiver.LoopPiece
import io.github.wsimon98.baktraq.receiver.RecordReceiver
import io.github.wsimon98.baktraq.server.ServerSend
import io.github.wsimon98.baktraq.ui.MainActivity
import io.github.wsimon98.baktraq.util.Fmt
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import java.io.File
import java.io.IOException
import java.util.concurrent.Executors

data class ReceiverState(
    /** The service is up and the port is open. */
    val listening: Boolean = false,
    val recordings: List<LiveRecording> = emptyList(),
    val heldMs: Long = 0,
    val loopNote: String? = null,
    val lines: List<String> = emptyList(),
    val partial: String = "",
    val captionsAvailable: Boolean = false,
    val discoveryFailed: Boolean = false,
    val error: String? = null,
    /** The last thing that happened, in plain words ("Saved 1:15 from the gadget"). */
    val note: String? = null,
) {
    val receiving: Int? get() = recordings.maxOfOrNull { it.seconds }
}

/** "Receive on this phone": anything (screen, boot) talks to [ReceiverService] through this. */
object GadgetReceiver {
    private val _state = MutableStateFlow(ReceiverState())
    val state: StateFlow<ReceiverState> = _state
    internal fun update(f: (ReceiverState) -> ReceiverState) = _state.update(f)

    const val ACTION_START = "start"
    const val ACTION_RESTART = "restart"

    /** Start or stop the service to match the switch. Call from a visible screen or at boot. */
    fun apply(ctx: Context) {
        if (Prefs(ctx).receiverOn) send(ctx, ACTION_START)
        else {
            ctx.stopService(Intent(ctx, ReceiverService::class.java))
            update { it.copy(listening = false, recordings = emptyList(), discoveryFailed = false, error = null) }
        }
    }

    /** The port or key changed. */
    fun restart(ctx: Context) {
        if (Prefs(ctx).receiverOn) send(ctx, ACTION_RESTART)
    }

    private fun send(ctx: Context, action: String) {
        try {
            ContextCompat.startForegroundService(ctx, Intent(ctx, ReceiverService::class.java).setAction(action))
        } catch (e: Exception) {
            // Android refuses to start it from the background; it starts the next time the app is opened.
            update { it.copy(listening = false, error = "Could not start. Open baktraq to start receiving.") }
        }
    }
}

/**
 * Where received recordings wait until they are in the library. Conversions run one at a time on their own
 * thread, so stopping the receiver never cuts one off.
 */
object GadgetInbox {
    private val exec = Executors.newSingleThreadExecutor { r -> Thread(r, "gadget-inbox") }

    fun dir(ctx: Context) = File(ctx.filesDir, "gadget-in")

    fun accept(ctx: Context, rec: Finished) {
        val app = ctx.applicationContext
        exec.execute { runCatching { save(app, rec) }.onFailure { Log.e("baktraq", "Gadget recording kept for later", it) } }
    }

    /**
     * At process start, nothing is writing into the inbox yet: anything there was cut off by a crash, or
     * finished but not yet saved. Check packet counts before files can be moved into the library.
     */
    fun recoverAtStart(ctx: Context) {
        val inbox = dir(ctx)
        runCatching { RecordReceiver.checkpointLeftovers(inbox) }.onFailure {
            Log.e("baktraq", "Could not check received packets", it)
            return
        }
        val files = RecordReceiver.leftovers(inbox)
        val app = ctx.applicationContext
        GadgetLoops.recover(app, files) { f ->
            exec.execute {
                runCatching { RecordReceiver.recover(f)?.let { save(app, it) } }
                    .onFailure { Log.e("baktraq", "Gadget recording kept for later", it) }
            }
        }
    }

    private fun save(ctx: Context, rec: Finished) {
        val ref = "direct:" + rec.file.nameWithoutExtension
        if (RecordingStore.findGadget(ref) != null) { rec.cleanUp(); return }   // already in the library
        val title = "Gadget " + Fmt.title(rec.startedAtMs) + if (rec.continues != null) " (continued)" else ""
        val res = GadgetImport.import(rec.file, title, rec.startedAtMs, rec.seconds.toLong(),
            rec.bookmarksMs, ref, rec.continues, rec.durationMs)
        rec.cleanUp()
        GadgetReceiver.update {
            it.copy(note = if (res.ok) "Saved ${Fmt.dur(rec.durationMs)} from the gadget" else
                "Received ${Fmt.dur(rec.durationMs)} from the gadget, but it could not be opened")
        }
        if (res.ok) {
            val p = Prefs(ctx)
            PhoneTranscription.transcribeIfReady(ctx, p, res.id)
            ServerSend.onSaved(ctx, res.id)
        }
    }
}

/** Runs [RecordReceiver] while "Receive on this phone" is on, with a quiet ongoing notification. */
class ReceiverService : Service() {
    private lateinit var prefs: Prefs
    private val timer = android.os.Handler(android.os.Looper.getMainLooper())
    private val maintenance = object : Runnable {
        override fun run() {
            GadgetLoops.trim(applicationContext)
            timer.postDelayed(this, 60_000)
        }
    }
    private var rx: RecordReceiver? = null
    private lateinit var discovery: ReceiverDiscovery
    private var wake: PowerManager.WakeLock? = null
    private var wifi: WifiManager.WifiLock? = null
    @Volatile private var lastNote = 0L
    @Volatile private var noteText = ""

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        prefs = Prefs(this)
        discovery = ReceiverDiscovery(this) { failed ->
            GadgetReceiver.update { it.copy(discoveryFailed = failed) }
        }
        ensureChannel(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!promote()) { stopSelf(); return START_NOT_STICKY }
        if (!prefs.receiverOn) { shutdown(); return START_NOT_STICKY }
        if (intent?.action == GadgetReceiver.ACTION_RESTART) stopReceiver()
        if (rx == null) startReceiver()
        return START_STICKY
    }

    override fun onDestroy() {
        stopReceiver()
        GadgetReceiver.update { it.copy(listening = false, recordings = emptyList(), discoveryFailed = false) }
        super.onDestroy()
    }

    private fun startReceiver() {
        val port = prefs.receiverPort
        val r = RecordReceiver(GadgetInbox.dir(this), prefs.receiverKey, port, listener, sounds = { prefs.gadgetSounds },
            keepMinutes = { prefs.keepMinutes })
        try {
            r.start()
        } catch (e: IOException) {
            Log.w(TAG, "Receiver could not start: " + e.javaClass.simpleName)
            val message = if (e is java.net.BindException) "Port $port is in use. Pick another port."
                else "Could not start receiving."
            GadgetReceiver.update { it.copy(listening = false, recordings = emptyList(), discoveryFailed = false, error = message) }
            shutdown()
            return
        }
        rx = r
        GadgetLoops.receiver = r
        timer.post(maintenance)
        GadgetReceiver.update { it.copy(listening = true, discoveryFailed = false, error = null) }
        discovery.start(prefs.receiverServiceName, r.localPort)
        notifyNow(force = true)
    }

    private fun stopReceiver() {
        discovery.stop()
        val r = rx ?: return
        rx = null
        timer.removeCallbacks(maintenance)
        r.stop()
        GadgetLoops.receiver = null
        releaseLocks()
    }

    private var captions: GadgetCaptions? = null
    private val listener = object : RecordReceiver.Listener {
        override fun onCaptionPacket(id: String, data: ByteArray) {
            captions?.offer(id, data)
        }

        override fun onLive(recordings: List<LiveRecording>, hasOpenSession: Boolean) {
            runCatching {
                val id = recordings.firstOrNull { !it.madeEarlier }?.id
                if (captions?.id != id) {
                    captions?.close()
                    captions = id?.let { GadgetCaptions(applicationContext, it) }
                }
            }
            val wasReceiving = GadgetReceiver.state.value.recordings.isNotEmpty()
            GadgetReceiver.update { it.copy(recordings = recordings) }
            if (hasOpenSession) runCatching { holdLocks() } else releaseLocks()
            notifyNow(force = wasReceiving != recordings.isNotEmpty())
        }

        override fun onLoopMark(id: String, timeMs: Long, kind: String) =
            GadgetLoops.mark(applicationContext, id, timeMs, kind)

        override fun onLoopPiece(piece: LoopPiece) = GadgetLoops.piece(applicationContext, piece)

        override fun onLoopEnd(id: String, endMs: Long) = GadgetLoops.end(applicationContext, id, endMs)

        override fun onFinished(rec: Finished) {
            GadgetInbox.accept(this@ReceiverService, rec)
        }

        override fun onDropped(id: String, seconds: Int) {
            GadgetReceiver.update { it.copy(note = "A recording under 2 seconds was thrown away") }
        }
    }

    // ------------------------------------------------------------ keep the phone listening while receiving

    @SuppressLint("WakelockTimeout")
    @Synchronized
    private fun holdLocks() {
        if (wake == null) {
            wake = getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "baktraq:receiving").apply {
                    setReferenceCounted(false); acquire()
                }
        }
        if (wifi == null) {
            @Suppress("DEPRECATION")
            wifi = runCatching {
                getSystemService(WifiManager::class.java)
                    .createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "baktraq:receiving").apply {
                        setReferenceCounted(false); acquire()
                    }
            }.getOrNull()
        }
    }

    @Synchronized
    private fun releaseLocks() {
        wake?.let { runCatching { if (it.isHeld) it.release() } }; wake = null
        wifi?.let { runCatching { if (it.isHeld) it.release() } }; wifi = null
    }

    // ------------------------------------------------------------ notification

    private fun promote(): Boolean = try {
        ServiceCompat.startForeground(this, NOTE_ID, buildNote(text()), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        true
    } catch (t: Throwable) {
        Log.e(TAG, "startForeground", t)
        GadgetReceiver.update { it.copy(listening = false, error = "Could not start. Open baktraq to start receiving.") }
        false
    }

    private fun text(): String {
        val s = GadgetReceiver.state.value
        val loop = s.recordings.firstOrNull { it.loop && !it.madeEarlier }
        return when {
            loop != null -> "Gadget is looping, " + Fmt.dur(loop.seconds * 1000L)
            else -> s.receiving?.let { "Receiving from the gadget, " + Fmt.dur(it * 1000L) }
                ?: "Waiting for the gadget"
        }
    }

    /** Updates at most every 5 seconds unless [force]. */
    private fun notifyNow(force: Boolean = false) {
        val t = text()
        val now = System.currentTimeMillis()
        if (!force && (t == noteText || now - lastNote < 5_000)) return
        lastNote = now; noteText = t
        runCatching { getSystemService(NotificationManager::class.java).notify(NOTE_ID, buildNote(t)) }
    }

    private fun buildNote(text: String): Notification {
        val open = PendingIntent.getActivity(this, 10, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return NotificationCompat.Builder(this, CH_RX)
            .setSmallIcon(R.drawable.ic_nav_gadget)
            .setContentTitle(text)
            .setContentText("Receive on this phone is on")
            .setOngoing(true)
            .setSilent(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setContentIntent(open)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    private fun shutdown() {
        stopReceiver()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    companion object {
        private const val TAG = "baktraq"
        private const val NOTE_ID = 8
        const val CH_RX = "receiver"

        fun ensureChannel(ctx: Context) {
            ctx.getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(CH_RX, "Receiving from the gadget", NotificationManager.IMPORTANCE_LOW).apply {
                    setSound(null, null); enableVibration(false); setShowBadge(false)
                })
        }
    }
}

/** Starts the receiver after the phone restarts or the app is updated, if it was on. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED && intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        if (Prefs(ctx).receiverOn) GadgetReceiver.apply(ctx)
    }
}
