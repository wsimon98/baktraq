package io.github.wsimon98.baktraq.ui

import android.os.Build
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.wsimon98.baktraq.data.Engine
import io.github.wsimon98.baktraq.data.LOOP_CHOICES
import io.github.wsimon98.baktraq.data.Prefs
import io.github.wsimon98.baktraq.data.loopLabel
import io.github.wsimon98.baktraq.service.GadgetReceiver
import io.github.wsimon98.baktraq.service.Recorder
import io.github.wsimon98.baktraq.util.Fmt
import kotlinx.coroutines.delay

private const val NOTIFY_WHY = "Allow notifications so you can see that recording is on and stop it from anywhere."

/** Logo proportions: ring and dot radius as a share of the bowl's radius. */
private const val RING = 8.024f / 18.02f
private const val DOT = 4.488f / 18.02f

@Composable
fun HomeScreen(prefs: Prefs, micAsked: Int) {
    val ctx = LocalContext.current
    val p = Bk.colors
    val haptic = LocalHapticFeedback.current
    val st by Recorder.state.collectAsStateWithLifecycle()
    val gadget by GadgetReceiver.state.collectAsStateWithLifecycle()
    var loop by remember { mutableIntStateOf(prefs.loopMinutes) }
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(st.recording) { while (st.recording) { now = System.currentTimeMillis(); delay(500) } }
    LaunchedEffect(st.message) { if (st.message != null) { delay(3500); Recorder.clearMessage() } }

    fun toggle() {
        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
        Recorder.send(ctx, Recorder.ACTION_TOGGLE, loop)
    }

    val mic = rememberPermission(Perms.mic, Perms.MIC)
    var micLater by remember { mutableStateOf(false) }
    LaunchedEffect(micAsked) { if (micAsked > 0) micLater = false }

    // Notifications: asked once, the first time a recording is started. Recording starts either way.
    var notifyLine by remember { mutableStateOf(false) }
    val notify = rememberPermission(Perms.notify, Perms.NOTIFY) { notifyLine = false; toggle() }
    LaunchedEffect(notifyLine) { if (notifyLine) { delay(1500); notify.request() } }
    fun onRecordTap() {
        if (notifyLine) return
        if (!st.recording && !st.finishing && Build.VERSION.SDK_INT >= 33 && !notify.granted && !prefs.wasAsked(Perms.NOTIFY)) {
            notifyLine = true
        } else toggle()
    }

    Column(Modifier.fillMaxSize().padding(horizontal = 20.dp, vertical = 12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.semantics(mergeDescendants = true) { heading() }) {
            LogoMark(28.dp)
            Spacer(Modifier.width(8.dp))
            Text("baktraq", color = p.ink, fontSize = 22.sp, fontWeight = FontWeight.SemiBold)
        }

        gadget.recordings.maxByOrNull { it.seconds }?.let { live ->
            Spacer(Modifier.height(10.dp))
            Column(Modifier.fillMaxWidth().card(p).padding(12.dp)) {
                SectionLabel(if (live.madeEarlier) "Receiving a recording made earlier" else "Gadget is recording")
                Text("Time ${Fmt.dur(live.seconds * 1000L)}  ·  Bookmarks ${live.bookmarks}",
                    color = p.ink, fontSize = 14.sp)
            }
        }

        if (!mic.granted && !st.recording) {
            Spacer(Modifier.height(16.dp))
            if (micLater) MicLine(mic) else MicPanel(mic, Modifier.weight(1f)) { micLater = true }
            if (micLater) LiveTranscript(st.lines.map { it.epochMs to it.text }, st.partial, st.bookmarks,
                show = st.lines.isNotEmpty(), engineOff = false, modifier = Modifier.weight(1f))
            return@Column
        }

        Spacer(Modifier.height(14.dp))
        val engineLabel = when (if (st.recording) st.engine else prefs.engine) {
            Engine.OFF -> "transcript off"; Engine.DEVICE -> "on-device transcript"; Engine.CLOUD -> "cloud transcript"
        }
        val shownLoop = if (st.recording) st.loopMinutes else loop
        val mode = if (shownLoop == 0) "Record until stopped" else "Loop last ${loopLabel(shownLoop)}"
        Text("$mode · $engineLabel", color = p.text2, fontSize = 13.sp, textAlign = TextAlign.Center,
            modifier = Modifier.align(Alignment.CenterHorizontally))

        Spacer(Modifier.height(8.dp))
        RecordButton(
            recording = st.recording,
            level = st.level,
            elapsed = if (st.recording) now - st.sessionStart else 0,
            held = st.heldMs,
            loopMin = st.loopMinutes,
            finishing = st.finishing,
            modifier = Modifier.align(Alignment.CenterHorizontally),
            onClick = ::onRecordTap,
        )

        Spacer(Modifier.height(14.dp))
        if (!st.recording) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                LOOP_CHOICES.forEach { m ->
                    Pill(loopLabel(m), selected = loop == m, modifier = Modifier.weight(1f), compact = true,
                        description = if (m == 0) "Record until stopped" else "Keep the last $m minute${if (m > 1) "s" else ""}") {
                        loop = m; prefs.loopMinutes = m
                    }
                }
            }
        } else {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Pill("Save that", style = PillStyle.Primary, modifier = Modifier.weight(1f)) {
                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                    Recorder.send(ctx, Recorder.ACTION_SAVE)
                }
                Pill("Mark", modifier = Modifier.weight(1f)) {
                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    Recorder.send(ctx, Recorder.ACTION_MARK_KEEP)
                }
                Pill("Discard", style = PillStyle.Quiet) { Recorder.send(ctx, Recorder.ACTION_DISCARD) }
            }
            Spacer(Modifier.height(8.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf(30 to "30s", 120 to "2m", 300 to "5m").forEach { (seconds, label) ->
                    Pill("Save $label", modifier = Modifier.weight(1f), compact = true) {
                        Recorder.send(ctx, Recorder.ACTION_SAVE, seconds = seconds)
                    }
                }
            }
        }
        Spacer(Modifier.height(10.dp))
        val line = if (notifyLine) NOTIFY_WHY else st.message
        Text(line ?: " ", color = if (notifyLine || line?.startsWith("Saved") == true) p.ink else p.text2,
            fontSize = 14.sp, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth())

        Spacer(Modifier.height(8.dp))
        LiveTranscript(st.lines.map { it.epochMs to it.text }, st.partial, st.bookmarks,
            show = st.recording || st.lines.isNotEmpty(), engineOff = st.engine == Engine.OFF && st.recording,
            modifier = Modifier.weight(1f))
    }
}

/** In place of the record button while the microphone is not allowed. */
@Composable
private fun MicPanel(mic: PermissionHandle, modifier: Modifier, notNow: () -> Unit) {
    val ctx = LocalContext.current
    val p = Bk.colors
    Box(modifier.fillMaxWidth(), contentAlignment = Alignment.Center) { Column(
        Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(vertical = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        LogoMark(72.dp)
        Spacer(Modifier.height(20.dp))
        Text("Microphone", color = p.ink, fontSize = 22.sp, fontWeight = FontWeight.SemiBold,
            modifier = Modifier.semantics { heading() })
        Spacer(Modifier.height(8.dp))
        Text("baktraq needs the microphone to record. Audio stays on this phone unless you set up your own server.",
            color = p.text2, fontSize = 16.sp, lineHeight = 22.sp, textAlign = TextAlign.Center)
        Spacer(Modifier.height(24.dp))
        PrimaryButton(if (mic.blocked) "Open settings" else "Allow microphone", Modifier.fillMaxWidth()) {
            if (mic.blocked) Perms.openAppSettings(ctx) else mic.request()
        }
        Spacer(Modifier.height(4.dp))
        PlainButton("Not now", onClick = notNow)
    } }
}

/** After "Not now": one line and a way back. */
@Composable
private fun MicLine(mic: PermissionHandle) {
    val ctx = LocalContext.current
    val p = Bk.colors
    Row(Modifier.fillMaxWidth().card(p).padding(start = 14.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Text("Recording needs the microphone.", color = p.ink, fontSize = 14.sp, modifier = Modifier.weight(1f))
        PlainButton(if (mic.blocked) "Open settings" else "Allow microphone") {
            if (mic.blocked) Perms.openAppSettings(ctx) else mic.request()
        }
    }
    Spacer(Modifier.height(12.dp))
}

/**
 * The logo's bowl: an ink disc, a ring in the background colour, the red dot. While recording the dot
 * becomes a red rounded square (stop), with the level halo and the loop's progress arc around it.
 */
@Composable
private fun RecordButton(
    recording: Boolean, level: Float, elapsed: Long, held: Long, loopMin: Int, finishing: Boolean,
    modifier: Modifier, onClick: () -> Unit,
) {
    val p = Bk.colors
    val lvl by animateFloatAsState(level, tween(180), label = "lvl")
    val stop by animateFloatAsState(if (recording) 1f else 0f, tween(220), label = "stop")
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally) {
        Box(
            Modifier.size(220.dp).clip(CircleShape)
                .clickable(enabled = !finishing, role = Role.Button, onClick = onClick)
                .semantics { contentDescription = if (recording) "Stop recording" else "Start recording" },
            contentAlignment = Alignment.Center,
        ) {
            Canvas(Modifier.fillMaxSize()) {
                val r = size.minDimension / 2
                val disc = r * 0.72f
                if (recording) {
                    drawCircle(p.red.copy(alpha = 0.18f), radius = r * (0.80f + 0.20f * lvl))
                    if (loopMin > 0) {
                        val frac = (held / (loopMin * 60_000f)).coerceIn(0f, 1f)
                        val a = r * 0.88f
                        drawArc(p.red, -90f, 360f * frac, false,
                            topLeft = Offset(center.x - a, center.y - a), size = Size(a * 2, a * 2),
                            style = Stroke(4.dp.toPx()))
                    }
                }
                drawCircle(p.ink, radius = disc)
                val ring = disc * RING
                drawCircle(p.background, radius = ring)
                // Dot (a circle) morphs into the stop square.
                val side = (disc * DOT * 2) + (ring * 1.15f - disc * DOT * 2) * stop
                val corner = side / 2 + (side * 0.22f - side / 2) * stop
                drawRoundRect(p.red, topLeft = Offset(center.x - side / 2, center.y - side / 2),
                    size = Size(side, side), cornerRadius = CornerRadius(corner, corner))
            }
        }
        when {
            recording -> {
                Text(Fmt.dur(elapsed), color = p.ink, fontSize = 32.sp, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold)
                Text(if (loopMin > 0) "Holding ${Fmt.dur(held)}" else "Tap to stop", color = p.text2, fontSize = 14.sp)
            }
            finishing -> Text("Saving…", color = p.text2, fontSize = 15.sp, modifier = Modifier.padding(top = 6.dp))
            else -> Text("Tap to record", color = p.text2, fontSize = 15.sp, modifier = Modifier.padding(top = 6.dp))
        }
    }
}

@Composable
fun LiveTranscript(
    lines: List<Pair<Long, String>>, partial: String, bookmarks: List<Long>,
    show: Boolean, engineOff: Boolean, modifier: Modifier,
) {
    val p = Bk.colors
    val list = rememberLazyListState()
    val rows = remember(lines, bookmarks) {
        (lines.map { Triple(it.first, it.second, false) } + bookmarks.map { Triple(it, "★ Bookmark", true) })
            .sortedBy { it.first }
    }
    LaunchedEffect(rows.size, partial) { if (rows.isNotEmpty() || partial.isNotEmpty()) list.animateScrollToItem(rows.size) }
    Column(modifier.fillMaxWidth()) {
        if (!show) return@Column
        SectionLabel(if (engineOff) "Live transcript is off. Turn it on in Settings." else "Live transcript")
        Spacer(Modifier.height(8.dp))
        LazyColumn(state = list, modifier = Modifier.fillMaxSize()) {
            items(rows) { (t, text, bm) ->
                Row(Modifier.padding(vertical = 4.dp)) {
                    Text(Fmt.clock(t), color = p.text2, fontSize = 12.sp,
                        fontFamily = FontFamily.Monospace, modifier = Modifier.width(66.dp).padding(top = 3.dp))
                    Text(text, color = if (bm) p.redText else p.ink, fontSize = 17.sp, lineHeight = 23.sp)
                }
            }
            item {
                if (partial.isNotEmpty()) Text(partial, color = p.text2, fontSize = 17.sp, fontStyle = FontStyle.Italic,
                    modifier = Modifier.padding(start = 66.dp, top = 4.dp, bottom = 24.dp))
                else Spacer(Modifier.height(24.dp))
            }
        }
    }
}
