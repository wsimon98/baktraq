package io.github.wsimon98.baktraq.ui

import android.media.MediaPlayer

import androidx.compose.foundation.background
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import io.github.wsimon98.baktraq.R
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.wsimon98.baktraq.data.Actions
import io.github.wsimon98.baktraq.data.Prefs
import io.github.wsimon98.baktraq.data.Recording
import io.github.wsimon98.baktraq.data.RecordingStore
import io.github.wsimon98.baktraq.gadget.GadgetImport
import io.github.wsimon98.baktraq.server.SendState
import io.github.wsimon98.baktraq.server.ServerApi
import io.github.wsimon98.baktraq.server.ServerSend
import io.github.wsimon98.baktraq.server.ServerSendStore
import io.github.wsimon98.baktraq.util.Fmt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun DetailScreen(id: String, prefs: Prefs, back: () -> Unit) {
    val ctx = LocalContext.current
    val clip = LocalClipboardManager.current
    val p = Bk.colors
    val scope = rememberCoroutineScope()
    val version by RecordingStore.version.collectAsStateWithLifecycle()
    var rec by remember { mutableStateOf<Recording?>(null) }
    LaunchedEffect(version) { rec = withContext(Dispatchers.IO) { RecordingStore.load(id) } }
    var busy by remember { mutableStateOf<String?>(null) }
    var msg by remember { mutableStateOf<String?>(null) }
    var editing by remember { mutableStateOf<Int?>(null) }
    var editText by remember { mutableStateOf("") }
    var editSpeaker by remember { mutableStateOf("") }
    var confirmDelete by remember { mutableStateOf(false) }
    val sendVersion by ServerSendStore.version.collectAsStateWithLifecycle()
    val sent = remember(sendVersion) { ServerSendStore.get(id) }
    var serverNote by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(id) {
        if (ServerSendStore.get(id).serverId != null) {
            serverNote = "Checking your server…"
            serverNote = withContext(Dispatchers.IO) { ServerSend.refresh(ctx, id) }
        }
    }

    // ---- player
    val player = remember {
        MediaPlayer().apply { runCatching { setDataSource(RecordingStore.playableFile(id).path); prepare() } }
    }
    DisposableEffect(Unit) { onDispose { player.release() } }
    var playing by remember { mutableStateOf(false) }
    var pos by remember { mutableIntStateOf(0) }
    LaunchedEffect(playing) {
        while (playing) { pos = runCatching { player.currentPosition }.getOrDefault(0); delay(200)
            if (!player.isPlaying) playing = false }
    }
    fun seek(ms: Long, play: Boolean = true) {
        player.seekTo(ms.toInt()); pos = ms.toInt()
        if (play && !player.isPlaying) { player.start(); playing = true }
    }

    val r = rec ?: run {
        Column(Modifier.padding(horizontal = 20.dp, vertical = 14.dp)) { TopBar("Recording", back); Text("Loading…", color = p.text2, fontSize = 15.sp) }
        return
    }
    val dur = runCatching { player.duration }.getOrDefault(r.durationMs.toInt()).coerceAtLeast(1)

    Column(Modifier.fillMaxSize().padding(horizontal = 20.dp, vertical = 14.dp)) {
        TopBar("Recording", back)
        Text(r.title, color = p.ink, fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(Fmt.dur(r.durationMs) + if (r.bookmarks.isNotEmpty()) "  ·  ★ ${r.bookmarks.size}" else "", color = p.text2, fontSize = 13.sp)
            if (r.fromGadget) GadgetTag()
        }
        r.problem?.let { problem ->
            Spacer(Modifier.height(8.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("$problem. The received file is kept.", color = p.redText, fontSize = 14.sp, modifier = Modifier.weight(1f))
                Pill("Try again", enabled = busy == null) {
                    busy = "Opening…"
                    scope.launch { msg = withContext(Dispatchers.IO) { GadgetImport.retry(id) }; busy = null }
                }
            }
        }

        Spacer(Modifier.height(14.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier.size(48.dp).clip(CircleShape).background(p.ink, CircleShape).clickable(role = Role.Button) {
                    if (player.isPlaying) { player.pause(); playing = false } else { player.start(); playing = true }
                }.semantics { contentDescription = if (playing) "Pause" else "Play" },
                contentAlignment = Alignment.Center,
            ) {
                Icon(painterResource(if (playing) R.drawable.ic_pause else R.drawable.ic_play), contentDescription = null,
                    tint = p.onInk, modifier = Modifier.size(24.dp))
            }
            Spacer(Modifier.width(8.dp))
            Slider(
                value = pos.toFloat() / dur, onValueChange = { seek((it * dur).toLong(), play = false) },
                modifier = Modifier.weight(1f).semantics { contentDescription = "Position" },
                colors = SliderDefaults.colors(thumbColor = p.ink, activeTrackColor = p.ink, inactiveTrackColor = p.line),
            )
            Spacer(Modifier.width(8.dp))
            Text(Fmt.dur(pos.toLong()), color = p.text2, fontSize = 12.sp, fontFamily = FontFamily.Monospace)
        }

        Spacer(Modifier.height(8.dp))
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Pill(if (r.lines.isEmpty()) "Transcribe" else "Transcribe again", enabled = busy == null) {
                busy = "Transcribing…"
                scope.launch {
                    msg = withContext(Dispatchers.IO) {
                        Actions.transcribe(ctx, prefs, id) { p -> busy = "Transcribing… ${(p * 100).toInt()}%" }
                    }
                    busy = null
                }
            }
            Pill("Summarize", enabled = busy == null, style = PillStyle.Primary) {
                busy = "Summarizing…"
                scope.launch { msg = withContext(Dispatchers.IO) { Actions.summarize(prefs, id) }; busy = null }
            }
            Pill(if (sent.state == SendState.SENT) "Send to your server again" else "Send to your server",
                enabled = sent.state != SendState.WAITING) {
                msg = ServerSend.missing(prefs) ?: run { ServerSend.enqueue(ctx, id); null }
            }
            Pill("Save to phone", enabled = busy == null) {
                scope.launch { msg = withContext(Dispatchers.IO) { runCatching { Actions.export(ctx, id) }.getOrElse { it.message } } }
            }
            Pill("Share audio") { Actions.shareAudio(ctx, id) }
            Pill("Share text") { Actions.shareText(ctx, r) }
            Pill("Copy") { clip.setText(AnnotatedString(Actions.transcriptText(r))); msg = "Copied" }
            Pill("Delete", style = PillStyle.Quiet) { confirmDelete = true }
        }
        (busy ?: msg)?.let {
            Spacer(Modifier.height(8.dp)); Text(it, color = if (busy != null) p.ink else p.text2, fontSize = 14.sp)
        }

        val serverLine = when (sent.state) {
            SendState.NONE -> null
            SendState.WAITING -> "Waiting to send to your server" + (if (prefs.serverWifiOnly) " (Wi-Fi only)" else "") +
                (sent.error?.let { ". $it" } ?: "")
            SendState.SENT -> "On your server: " + ServerApi.statusWords(sent.status)
            SendState.FAILED -> "Not sent to your server: " + (sent.error ?: "failed")
        }
        serverLine?.let {
            Spacer(Modifier.height(8.dp))
            Text(it, color = if (sent.state == SendState.FAILED || sent.status == "failed") p.redText else p.ink, fontSize = 14.sp)
            if (sent.state == SendState.SENT) serverNote?.let { n -> Text(n, color = p.text2, fontSize = 12.sp) }
        }

        r.summary?.let {
            Spacer(Modifier.height(12.dp))
            Column(Modifier.fillMaxWidth().card(p).padding(14.dp)) {
                SectionLabel("Summary"); Spacer(Modifier.height(6.dp))
                Text(it, color = p.ink, fontSize = 15.sp, lineHeight = 21.sp)
            }
        }

        Spacer(Modifier.height(12.dp))
        SectionLabel("Transcript: tap a line to jump there, hold it to edit")
        Spacer(Modifier.height(6.dp))
        val rows = remember(r) {
            (r.lines.map { Triple(it.offsetMs, if (it.speaker.isBlank()) it.text else it.speaker + ": " + it.text, false) } + r.bookmarks.map { Triple(it, "★ bookmark", true) })
                .sortedBy { it.first }
        }
        if (rows.isEmpty()) Text("No transcript yet. Tap Transcribe.", color = p.text2, fontSize = 14.sp)
        val list = rememberLazyListState()
        LazyColumn(state = list, modifier = Modifier.weight(1f)) {
            items(rows) { (t, text, bm) ->
                val active = playing && pos >= t && rows.firstOrNull { it.first > t }?.let { pos < it.first } != false
                Row(Modifier.fillMaxWidth().combinedClickable(onClick = { seek((t - 500).coerceAtLeast(0)) }, onLongClick = {
                    if (!bm) {
                        val index = r.lines.indexOfFirst { it.offsetMs == t }
                        if (index >= 0) { editing = index; editText = r.lines[index].text; editSpeaker = r.lines[index].speaker }
                    }
                }).defaultMinSize(minHeight = 48.dp).padding(vertical = 6.dp)) {
                    Text(Fmt.dur(t), color = p.text2, fontSize = 12.sp, fontFamily = FontFamily.Monospace,
                        modifier = Modifier.width(58.dp).padding(top = 3.dp))
                    Text(text, color = when { bm -> p.redText; active || !playing -> p.ink; else -> p.text2 },
                        fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal, fontSize = 16.sp, lineHeight = 22.sp)
                }
            }
        }
    }

    editing?.let { index -> AlertDialog(onDismissRequest = { editing = null }, title = { Text("Edit transcript line") }, text = {
        Column {
            OutlinedTextField(editSpeaker, { editSpeaker = it }, label = { Text("Speaker") }, colors = fieldColors())
            OutlinedTextField(editText, { editText = it }, label = { Text("Transcript") }, colors = fieldColors())
        }
    }, confirmButton = { TextButton({
        RecordingStore.update(id) { current -> current.copy(lines = current.lines.mapIndexed { i, line ->
            if (i == index) line.copy(text = editText, speaker = editSpeaker) else line
        }, summary = null) }; editing = null
    }) { Text("Save") } }, dismissButton = { TextButton({ editing = null }) { Text("Cancel") } }) }

    if (confirmDelete) AlertDialog(
        onDismissRequest = { confirmDelete = false },
        title = { Text("Delete recording?", color = p.ink) },
        text = { Text("Audio, transcript and summary are removed. This cannot be undone.", color = p.text2) },
        confirmButton = { TextButton({ RecordingStore.delete(id); confirmDelete = false; back() }) { Text("Delete", color = p.redText) } },
        dismissButton = { TextButton({ confirmDelete = false }) { Text("Cancel", color = p.ink) } },
    )
}
