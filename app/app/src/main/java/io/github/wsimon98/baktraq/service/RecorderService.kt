package io.github.wsimon98.baktraq.service

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import io.github.wsimon98.baktraq.R
import io.github.wsimon98.baktraq.audio.SegmentRing
import io.github.wsimon98.baktraq.data.Engine
import io.github.wsimon98.baktraq.data.Line
import io.github.wsimon98.baktraq.data.Prefs
import io.github.wsimon98.baktraq.data.Recording
import io.github.wsimon98.baktraq.data.RecordingStore
import io.github.wsimon98.baktraq.data.loopLabel
import io.github.wsimon98.baktraq.server.ServerSend
import io.github.wsimon98.baktraq.transcribe.CloudTranscriber
import io.github.wsimon98.baktraq.transcribe.DeviceModel
import io.github.wsimon98.baktraq.transcribe.DeviceTranscriber
import io.github.wsimon98.baktraq.transcribe.TranscriptListener
import io.github.wsimon98.baktraq.transcribe.Transcriber
import io.github.wsimon98.baktraq.transcribe.rms
import io.github.wsimon98.baktraq.ui.MainActivity
import io.github.wsimon98.baktraq.util.Fmt
import io.github.wsimon98.baktraq.widget.RecordTileService
import io.github.wsimon98.baktraq.widget.RecordWidget
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class LiveLine(val epochMs: Long, val text: String)

data class RecState(
    val recording: Boolean = false,
    val finishing: Boolean = false,
    val loopMinutes: Int = 5,
    val sessionStart: Long = 0,
    val heldMs: Long = 0,
    val level: Float = 0f,
    val partial: String = "",
    val lines: List<LiveLine> = emptyList(),
    val bookmarks: List<Long> = emptyList(),
    val engine: Engine = Engine.OFF,
    val message: String? = null,
)

/** Public entry points; anything (UI, widget, tile, notification) talks to the service through these. */
object Recorder {
    private val _state = MutableStateFlow(RecState())
    val state: StateFlow<RecState> = _state
    internal fun update(f: (RecState) -> RecState) = _state.update(f)

    const val ACTION_TOGGLE = "toggle"
    const val ACTION_START = "start"
    const val ACTION_STOP = "stop"
    const val ACTION_DISCARD = "discard"
    const val ACTION_SAVE = "save"
    const val ACTION_BOOKMARK = "bookmark"
    const val ACTION_MARK_KEEP = "mark_keep"
    const val EXTRA_SECONDS = "seconds"
    const val EXTRA_LOOP = "loop"

    fun intent(ctx: Context, action: String, loop: Int? = null, seconds: Int? = null) =
        Intent(ctx, RecorderService::class.java).setAction(action).apply {
            loop?.let { putExtra(EXTRA_LOOP, it) }
            seconds?.let { putExtra(EXTRA_SECONDS, it) }
        }

    /** Must be called while the app has a visible activity (Android 14 mic restrictions). */
    fun send(ctx: Context, action: String, loop: Int? = null, seconds: Int? = null) {
        val starting = action == ACTION_START || (action == ACTION_TOGGLE && !state.value.recording)
        if (starting && !hasMic(ctx)) {
            // No microphone yet (widget, tile, shortcut): open the app on the Record screen, which asks for it,
            // instead of starting a foreground service that cannot record.
            ctx.startActivity(MainActivity.needMic(ctx))
            return
        }
        val i = intent(ctx, action, loop, seconds)
        if (action == ACTION_START || action == ACTION_TOGGLE) ContextCompat.startForegroundService(ctx, i)
        else ctx.startService(i)
    }

    fun clearMessage() = update { it.copy(message = null) }

    fun hasMic(ctx: Context) =
        ContextCompat.checkSelfPermission(ctx, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
}

class RecorderService : Service() {

    private val rate = 16_000
    private val main = Handler(Looper.getMainLooper())
    private lateinit var prefs: Prefs

    @Volatile private var running = false
    private var thread: Thread? = null
    @Volatile private var microphone: AudioRecord? = null
    private val io = java.util.concurrent.Executors.newSingleThreadExecutor()
    private val transcriptLock = Any()
    private var failedSave = false
    private data class Mark(val from: Long, val until: Long, val at: Long)
    private val pendingMarks = mutableListOf<Mark>()
    private var ring: SegmentRing? = null
    private var transcriber: Transcriber? = null
    private var sessionStart = 0L
    private var loopMin = 5

    /** Recordings saved during this session, so late transcript lines can be attached. */
    private data class Saved(val id: String, val start: Long, val end: Long)
    private val savedThisSession = mutableListOf<Saved>()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        prefs = Prefs(this)
        ensureChannels(this)
        // Recovery runs at process startup. Never erase unsaved buffers here.
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        if (Recorder.state.value.finishing) return START_NOT_STICKY
        val wantsRecording = action == Recorder.ACTION_START ||
            (action == Recorder.ACTION_TOGGLE && !running)
        // Anything started via startForegroundService must promote, even if it is about to stop.
        if (!promote(if (wantsRecording) intent?.getIntExtra(Recorder.EXTRA_LOOP, prefs.loopMinutes) ?: prefs.loopMinutes else loopMin)) {
            stopSelf(); return START_NOT_STICKY
        }
        when (action) {
            Recorder.ACTION_START -> if (!running) start(intent.getIntExtra(Recorder.EXTRA_LOOP, prefs.loopMinutes))
            Recorder.ACTION_TOGGLE -> if (running) stop(save = true)
                else start(intent.getIntExtra(Recorder.EXTRA_LOOP, prefs.loopMinutes))
            Recorder.ACTION_STOP -> if (running) stop(save = true)
            Recorder.ACTION_DISCARD -> if (running) stop(save = false)
            Recorder.ACTION_SAVE -> if (running) saveNow(intent?.getIntExtra(Recorder.EXTRA_SECONDS, 0) ?: 0)
            Recorder.ACTION_BOOKMARK -> if (running) bookmark()
            Recorder.ACTION_MARK_KEEP -> if (running) markKeep()
        }
        if (!running && !Recorder.state.value.finishing) shutdown()
        return START_NOT_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) { /* keep recording when swiped from recents */ }

    override fun onDestroy() {
        if (running) stop(save = true)
        io.shutdown()
        super.onDestroy()
    }

    // ------------------------------------------------------------ session

    private fun start(loopMinutes: Int) {
        if (!hasMic()) { toast("Microphone permission needed"); return }
        loopMin = loopMinutes
        prefs.loopMinutes = loopMinutes
        sessionStart = System.currentTimeMillis()
        synchronized(transcriptLock) { savedThisSession.clear() }
        pendingMarks.clear()
        failedSave = false
        val loopSamples = if (loopMinutes == 0) 0L else loopMinutes * 60L * rate
        ring = try { SegmentRing(File(filesDir, "ring/$sessionStart"), rate, loopSamples) }
        catch (t: Throwable) { toast("Cannot create recording: " + t.message); return }

        val engine = when {
            prefs.engine == Engine.DEVICE && !DeviceModel.installed(this) -> Engine.OFF
            prefs.engine == Engine.CLOUD && !prefs.allowsApi() -> Engine.OFF
            else -> prefs.engine
        }
        transcriber = when (engine) {
            Engine.DEVICE -> DeviceTranscriber(this, rate, listener(sessionStart))
            Engine.CLOUD -> CloudTranscriber(prefs, rate, listener(sessionStart))
            Engine.OFF -> null
        }
        val note = when {
            prefs.engine == Engine.DEVICE && engine == Engine.OFF -> "On-device model not downloaded. Recording without transcript."
            prefs.engine == Engine.CLOUD && engine == Engine.OFF -> "API disabled or key missing. Recording without transcript."
            else -> null
        }
        Recorder.update {
            RecState(recording = true, loopMinutes = loopMinutes, sessionStart = sessionStart, engine = engine, message = note)
        }
        running = true
        thread = Thread(::captureLoop, "capture").apply { priority = Thread.MAX_PRIORITY; start() }
        notifyOngoing()
        refreshSurfaces()
    }

    @SuppressLint("MissingPermission")
    private fun captureLoop() {
        val min = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val rec = try {
            AudioRecord(MediaRecorder.AudioSource.MIC, rate, AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT, maxOf(min * 4, rate * 2))
        } catch (t: Throwable) { null }
        if (rec == null || rec.state != AudioRecord.STATE_INITIALIZED) {
            rec?.release()
            main.post { toast("Could not open the microphone"); if (running) stop(save = false) }
            return
        }
        microphone = rec
        val buf = ShortArray(rate / 10) // 100 ms
        var readErrors = 0
        var lastPublish = 0L
        try {
            rec.startRecording()
            while (running) {
                val n = rec.read(buf, 0, buf.size)
                if (n <= 0) {
                    if (++readErrors >= 10) error("Microphone read failed ($n)")
                    Thread.sleep(20); continue
                }
                readErrors = 0
                val r = ring ?: break
                val first = r.totalSamples
                r.write(buf, n)
                transcriber?.accept(buf, n, first)
                val now = System.currentTimeMillis()
                if (now - lastPublish > 200) {
                    lastPublish = now
                    val lvl = (rms(buf, 0, n) / 6000.0).coerceIn(0.0, 1.0).toFloat()
                    val held = r.availableSamples() * 1000 / rate
                    Recorder.update { it.copy(heldMs = held, level = lvl) }
                }
            }
        } catch (t: Throwable) {
            Log.e(TAG, "capture", t)
            main.post {
                if (running) {
                    Recorder.update { it.copy(message = "Recording interrupted: " + t.message) }
                    toast("Recording interrupted; preserving captured audio")
                    stop(save = true)
                }
            }
        } finally {
            microphone = null
            runCatching { rec.stop() }
            rec.release()
        }
    }

    private fun stop(save: Boolean) {
        if (!running) return
        running = false
        val capture = thread
        thread = null
        val r = ring
        val t = transcriber
        val session = sessionStart
        Recorder.update { it.copy(recording = false, finishing = true, level = 0f) }
        refreshSurfaces()
        // Finish on the same queue as SAVE THAT, so pinned snapshots are never destroyed
        // underneath an in-progress writer. Never block the main/UI thread on IO.
        io.execute {
            try {
                runCatching { microphone?.stop() }
                capture?.join(5_000)
                check(capture?.isAlive != true) { "Microphone worker did not stop" }
                r?.close()
                if (r != null) {
                    // Finish partially collected mark-and-keep clips on an explicit save/stop.
                    val marks = synchronized(pendingMarks) { pendingMarks.toList().also { pendingMarks.clear() } }
                    for (m in marks) {
                        try {
                            if (save) persist(r, r.snapshotRangeAndPin(m.from, m.until), session, "Marked")
                        } finally { r.unpin() }
                    }
                    if (save && r.availableSamples() > 0) persist(r, r.snapshotAndPin(0), session, null)
                }
                t?.finish()
                if (r != null && !failedSave) r.destroy()
            } catch (err: Throwable) {
                failedSave = true
                Log.e(TAG, "finish; audio retained", err)
                main.post { toast("Audio retained for recovery: " + err.message) }
            } finally {
                transcriber = null
                ring = null
                main.post {
                    if (Recorder.state.value.sessionStart == session) {
                        Recorder.update { it.copy(finishing = false, partial = "",
                            message = if (failedSave) "Unsaved audio retained; reopen app after restart to recover" else it.message) }
                    }
                    if (!running) shutdown()
                }
            }
        }
    }

    private fun shutdown() {
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
        refreshSurfaces()
    }

    private fun saveNow(seconds: Int) {
        val r = ring ?: return
        if (r.availableSamples() == 0L) { toast("Nothing to save yet"); return }
        val snap = r.snapshotAndPin(if (seconds > 0) seconds.toLong() * rate else 0)
        queueSnapshot(r, snap, sessionStart, null)
    }

    private fun queueSnapshot(r: SegmentRing, snap: SegmentRing.Snapshot, session: Long, title: String?) {
        io.execute {
            val ok = persist(r, snap, session, title)
            if (!ok) main.post { if (running && sessionStart == session) stop(save = true) }
        }
    }

    /** Save audio atomically, then metadata. On any failure freeze and retain the raw ring. */
    private fun persist(r: SegmentRing, snap: SegmentRing.Snapshot, session: Long, label: String?): Boolean {
        var ok = false
        try {
            if (snap.samples == 0L) { ok = true; return true }
            val start = session + snap.startSample * 1000 / rate
            val dur = snap.samples * 1000 / rate
            val id = java.util.UUID.randomUUID().toString()
            val tmp = RecordingStore.newTempAudio(id)
            SegmentRing.writeWav(snap, rate, tmp)
            RecordingStore.commitAudio(id, tmp)
            synchronized(transcriptLock) {
                val st = Recorder.state.value
                val lines = st.lines.filter { it.epochMs >= start - 2_000 && it.epochMs < start + dur }
                    .map { Line((it.epochMs - start).coerceAtLeast(0), it.text) }
                val bms = st.bookmarks.filter { it in start until start + dur }.map { it - start }
                RecordingStore.save(Recording(id, (label?.let { "$it " } ?: "") + Fmt.title(start), start, dur, lines, bms, null))
                savedThisSession += Saved(id, start, start + dur)
            }
            ok = true
            ServerSend.onSaved(applicationContext, id)
            main.post { toast("Saved " + Fmt.dur(dur)); Recorder.update { it.copy(message = "Saved " + Fmt.dur(dur)) } }
            return true
        } catch (t: Throwable) {
            failedSave = true
            runCatching { File(filesDir, "ring/$session/preserve_all").writeText("1") }
            Log.e(TAG, "save; audio retained", t)
            main.post { toast("Save failed; raw audio retained: " + t.message) }
            return false
        } finally {
            // On failure keep the pin so the oldest retained audio cannot be trimmed.
            if (ok) r.unpin()
        }
    }

    private fun bookmark() {
        val r = ring ?: return
        val now = sessionStart + r.totalSamples * 1000 / rate
        Recorder.update { it.copy(bookmarks = it.bookmarks + now, message = "Bookmarked") }
    }

    private fun markKeep() {
        val r = ring ?: return
        bookmark()
        val at = r.totalSamples
        val mark = Mark((at - 60L * rate).coerceAtLeast(0), at + 30L * rate, at)
        r.hold()
        synchronized(pendingMarks) { pendingMarks += mark }
        Recorder.update { it.copy(message = "Keeping 60s before and up to 30s after mark") }
        val session = sessionStart
        main.postDelayed({
            if (running && ring === r && sessionStart == session &&
                synchronized(pendingMarks) { pendingMarks.remove(mark) }) {
                val snap = r.snapshotRangeAndPin(mark.from, mark.until)
                r.unpin()
                queueSnapshot(r, snap, session, "Marked")
            }
        }, 30_000)
    }

    private fun listener(session: Long) = object : TranscriptListener {
        override fun onPartial(text: String) {
            if (Recorder.state.value.sessionStart == session) Recorder.update { it.copy(partial = text) }
        }

        override fun onLine(sampleIndex: Long, text: String) {
            val epoch = session + sampleIndex * 1000 / rate
            synchronized(transcriptLock) {
                if (Recorder.state.value.sessionStart == session) {
                    Recorder.update { s ->
                        val keepFrom = if (loopMin == 0) 0L else System.currentTimeMillis() - loopMin * 60_000L - 30_000
                        val markFrom = synchronized(pendingMarks) {
                            pendingMarks.minOfOrNull { session + it.from * 1000 / rate }
                        }
                        s.copy(lines = (s.lines + LiveLine(epoch, text)).filter { it.epochMs >= minOf(keepFrom, markFrom ?: keepFrom) })
                    }
                    savedThisSession.filter { epoch >= it.start - 2_000 && epoch < it.end }
                        .forEach { RecordingStore.attachLateLine(it.id, epoch, text) }
                }
            }
        }

        override fun onError(msg: String) {
            if (Recorder.state.value.sessionStart == session) Recorder.update { it.copy(message = msg) }
        }
    }

    // ------------------------------------------------------------ foreground + surfaces

    private fun hasMic() =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun promote(loop: Int): Boolean {
        if (!hasMic()) {
            // Normally caught earlier in Recorder.send; this is the fallback.
            startActivity(MainActivity.needMic(this))
            return false
        }
        return try {
            ServiceCompat.startForeground(this, NOTE_ID, buildNote(loop), ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
            true
        } catch (t: Throwable) {
            Log.e(TAG, "startForeground", t)
            toast("Android blocked background mic start. Open baktraq once and retry.")
            false
        }
    }

    private fun notifyOngoing() {
        getSystemService(NotificationManager::class.java).notify(NOTE_ID, buildNote(loopMin))
    }

    private fun buildNote(loop: Int): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        fun act(a: String, code: Int) = PendingIntent.getService(this, code, Recorder.intent(this, a),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val what = if (loop == 0) "Recording" else "Looping last ${loopLabel(loop)}"
        return NotificationCompat.Builder(this, CH_REC)
            .setSmallIcon(R.drawable.ic_rec)
            .setContentTitle(what)
            .setUsesChronometer(true)
            .setWhen(if (sessionStart > 0) sessionStart else System.currentTimeMillis())
            .setOngoing(true)
            .setSilent(true)
            .setContentIntent(open)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .addAction(0, "Save", act(Recorder.ACTION_SAVE, 1))
            .addAction(0, "Mark", act(Recorder.ACTION_BOOKMARK, 2))
            .addAction(0, "Stop", act(Recorder.ACTION_STOP, 3))
            .build()
    }

    private fun refreshSurfaces() {
        RecordWidget.updateAll(this)
        RecordTileService.refresh(this)
    }

    private fun toast(msg: String) = main.post { Toast.makeText(this, msg, Toast.LENGTH_SHORT).show() }

    companion object {
        private const val TAG = "baktraq"
        private const val NOTE_ID = 7
        const val CH_REC = "rec"

        fun ensureChannels(ctx: Context) {
            val nm = ctx.getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(NotificationChannel(CH_REC, "Recording", NotificationManager.IMPORTANCE_LOW).apply {
                setSound(null, null); enableVibration(false); setShowBadge(false)
            })
        }
    }
}
