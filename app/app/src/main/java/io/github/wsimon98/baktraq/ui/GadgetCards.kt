package io.github.wsimon98.baktraq.ui

import android.os.Build
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.currentStateAsState
import io.github.wsimon98.baktraq.data.Prefs
import io.github.wsimon98.baktraq.gadget.PhoneTranscription
import io.github.wsimon98.baktraq.pickup.GadgetPickup
import io.github.wsimon98.baktraq.receiver.ReceiverAddresses
import io.github.wsimon98.baktraq.server.ServerApi
import io.github.wsimon98.baktraq.server.ServerStatus
import io.github.wsimon98.baktraq.service.GadgetReceiver
import io.github.wsimon98.baktraq.service.GadgetLoops
import io.github.wsimon98.baktraq.util.Fmt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val NOTIFY_WHY = "So you can see when the phone is listening for the gadget."

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun LiveGadgetCard(modifier: Modifier = Modifier) {
    val st by GadgetReceiver.state.collectAsStateWithLifecycle()
    val live = st.recordings.firstOrNull { !it.madeEarlier } ?: st.recordings.firstOrNull()
    if (live == null && st.heldMs == 0L) return
    val ctx = LocalContext.current
    val p = Bk.colors
    var confirm by remember { mutableStateOf(false) }
    val looping = live?.loop == true
    val ms = st.heldMs + (live?.pieceMs ?: 0L)
    val minutes = ms / 60000
    val held = when {
        minutes >= 60 -> "${minutes / 60} h ${minutes % 60} min"
        minutes > 0 -> "$minutes min"
        else -> "${ms / 1000} s"
    }
    Column(modifier.fillMaxWidth().padding(vertical = 8.dp).card(p).padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(5.dp)) {
        if (live != null) {
            SectionLabel(when {
                live.madeEarlier -> "Receiving a recording made earlier"
                looping -> "Gadget is looping"
                else -> "Gadget is recording"
            })
            Text(if (looping) "Loop holds $held" else
                "Time ${Fmt.dur(live.seconds * 1000L)}  ·  Bookmarks ${live.bookmarks}", color = p.ink)
            if (!live.madeEarlier) {
                if (!st.captionsAvailable) Text("Install the on-phone model in Settings for live captions",
                    color = p.text2, fontSize = 13.sp)
                st.lines.takeLast(3).forEach { Text(it, color = p.ink, fontSize = 14.sp) }
                if (st.partial.isNotBlank()) Text(st.partial, color = p.text2, fontSize = 14.sp)
            }
        } else Text("Loop: $held held", color = p.ink)
        if (looping || live == null) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                for (n in listOf(5, 15, 30)) {
                    Pill(if (n == 5) "Keep last 5 min" else "$n min", compact = true,
                        description = "Keep last $n min") { GadgetLoops.keep(ctx, n) }
                }
                Pill("Wipe loop", compact = true, style = PillStyle.Quiet) { confirm = true }
            }
            st.loopNote?.let { Text(it, color = p.text2, fontSize = 13.sp) }
        }
    }
    if (confirm) AlertDialog(onDismissRequest = { confirm = false },
        text = { Text("Delete everything in the loop? Kept recordings stay.") },
        confirmButton = { TextButton(onClick = { confirm = false; GadgetLoops.wipe(ctx) }) { Text("Wipe loop") } },
        dismissButton = { TextButton(onClick = { confirm = false }) { Text("Cancel") } })
}

// ------------------------------------------------------------ receive on this phone

/** "Receive on this phone": the gadget sends its recordings straight here, no server needed. */
@Composable
fun ReceiveOnPhoneCard(prefs: Prefs, on: Boolean, notify: PermissionHandle, setOn: (Boolean) -> Unit) {
    val ctx = LocalContext.current
    val p = Bk.colors
    val clip = LocalClipboardManager.current
    val st by GadgetReceiver.state.collectAsStateWithLifecycle()
    var portText by remember { mutableStateOf(prefs.receiverPort.toString()) }
    var key by remember { mutableStateOf(prefs.receiverKey) }
    var showKey by remember { mutableStateOf(false) }
    var confirmNewKey by remember { mutableStateOf(false) }
    var copied by remember { mutableStateOf<String?>(null) }
    val life by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    val port = portText.toIntOrNull()?.takeIf { it in 1024..65535 }
    val addresses = remember(life, st.listening, port) { ReceiverAddresses.urls(port ?: prefs.receiverPort) }
    val notifyOn = notificationsOnState()

    // Apply a new port once typing stops.
    LaunchedEffect(port) {
        if (port == null || port == prefs.receiverPort) return@LaunchedEffect
        delay(900)
        prefs.receiverPort = port
        GadgetReceiver.restart(ctx)
    }

    Column(Modifier.fillMaxWidth().card(p).padding(horizontal = 14.dp, vertical = 6.dp)) {
        SwitchRow("Receive on this phone", on,
            detail = "A gadget set to find this phone needs only the key.", onChange = setOn)
        val (line, bad) = when {
            !on -> "Off" to false
            st.error != null -> (st.error ?: "") to true
            st.receiving != null -> "Receiving from the gadget, " + Fmt.dur((st.receiving ?: 0) * 1000L) to false
            st.listening -> "Waiting for the gadget" to false
            else -> "Starting…" to false
        }
        StatusLine("Now", line, if (bad) p.redText else p.ink)
        st.note?.let { if (on) StatusLine("Last", it, p.text2) }
        if (on && st.discoveryFailed) {
            Text("This phone cannot be found automatically.", color = p.redText, fontSize = 14.sp)
        }

        if (on) {
            if (!notifyOn) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(NOTIFY_WHY, color = p.text2, fontSize = 13.sp, lineHeight = 18.sp, modifier = Modifier.weight(1f))
                    val ask = Build.VERSION.SDK_INT >= 33 && !notify.granted && !notify.blocked
                    PlainButton(if (ask) "Allow" else "Open settings") {
                        if (ask) notify.request() else Perms.openNotificationSettings(ctx)
                    }
                }
            }
            Spacer(Modifier.height(6.dp))
            OutlinedTextField(
                portText, { t -> portText = t.filter { it.isDigit() }.take(5) },
                Modifier.fillMaxWidth().padding(vertical = 4.dp),
                label = { Text("Port") }, singleLine = true,
                isError = port == null,
                supportingText = if (port == null) { { Text("A number from 1024 to 65535") } } else null,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                colors = fieldColors(), shape = RoundedCornerShape(12.dp),
            )

            Spacer(Modifier.height(8.dp))
            SectionLabel("Gadget key")
            Text(if (showKey) key else "•".repeat(16), color = p.ink, fontSize = 15.sp,
                fontFamily = FontFamily.Monospace, modifier = Modifier.padding(vertical = 6.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Pill(if (showKey) "Hide" else "Show", compact = false) { showKey = !showKey }
                Pill("Copy") { clip.setText(AnnotatedString(key)); copied = "Key copied" }
                Pill("Make a new key", style = PillStyle.Quiet) { confirmNewKey = true }
            }

            Spacer(Modifier.height(12.dp))
            SectionLabel("Address to give the gadget")
            if (addresses.isEmpty()) {
                Text("This phone has no network address right now. Join a Wi-Fi network or turn on the hotspot.",
                    color = p.text2, fontSize = 14.sp, modifier = Modifier.padding(vertical = 6.dp))
            }
            addresses.forEach { a ->
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    SelectionContainer(Modifier.weight(1f)) {
                        Text(a, color = p.ink, fontSize = 14.sp, fontFamily = FontFamily.Monospace)
                    }
                    PlainButton("Copy") { clip.setText(AnnotatedString(a)); copied = "Address copied" }
                }
            }
            Text("The gadget and the phone must be on the same Wi-Fi, or the gadget on the phone's hotspot.",
                color = p.text2, fontSize = 13.sp, lineHeight = 18.sp, modifier = Modifier.padding(top = 4.dp, bottom = 8.dp))
            copied?.let { Text(it, color = p.text2, fontSize = 13.sp, modifier = Modifier.padding(bottom = 8.dp)) }
        }
    }

    if (confirmNewKey) AlertDialog(
        onDismissRequest = { confirmNewKey = false },
        title = { Text("Make a new key?", color = p.ink) },
        text = { Text("The gadget stops being able to send until you give it the new key.", color = p.text2) },
        confirmButton = {
            TextButton({
                key = prefs.newReceiverKey(); showKey = true; confirmNewKey = false; copied = null
                GadgetReceiver.restart(ctx)
            }) { Text("Make a new key", color = p.redText) }
        },
        dismissButton = { TextButton({ confirmNewKey = false }) { Text("Cancel", color = p.ink) } },
    )
}

@Composable
private fun StatusLine(k: String, v: String, color: androidx.compose.ui.graphics.Color) {
    val p = Bk.colors
    Row(Modifier.padding(vertical = 3.dp)) {
        Text(k, color = p.text2, fontSize = 14.sp, modifier = Modifier.widthIn(min = 56.dp).padding(end = 8.dp))
        Text(v, color = color, fontSize = 14.sp, fontWeight = FontWeight.Medium)
    }
}

// ------------------------------------------------------------ who turns gadget recordings into text

/**
 * "Turn the gadget's recordings into text on": this phone or your server. Shows and changes the server's
 * setting. [changed] is called after a successful change so the screen can refresh its status.
 */
@Composable
fun TranscriberCard(prefs: Prefs, status: ServerStatus?, go: (Screen) -> Unit, changed: () -> Unit) {
    val ctx = LocalContext.current
    val p = Bk.colors
    val scope = rememberCoroutineScope()
    val life by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    val problem = remember(life) { PhoneTranscription.problem(ctx, prefs) }
    val pickup by GadgetPickup.state.collectAsStateWithLifecycle()
    var mode by remember(status) { mutableStateOf(status?.transcriber?.ifBlank { null } ?: prefs.gadgetTranscriber) }
    var saving by remember { mutableStateOf(false) }
    var err by remember { mutableStateOf<String?>(null) }
    var askSettings by remember { mutableStateOf(false) }
    val supported = status == null || status.transcriber.isNotBlank()

    fun set(m: String) {
        if (m == mode || saving) return
        saving = true; err = null
        scope.launch {
            val r = withContext(Dispatchers.IO) { runCatching { ServerApi.setTranscriber(prefs, m) } }
            r.onSuccess { got ->
                mode = got.ifBlank { m }
                prefs.gadgetTranscriber = mode
                GadgetPickup.schedule(ctx)
                if (mode == "phone") GadgetPickup.kick(ctx)
                changed()
            }.onFailure { err = "Could not change it: " + (it.message ?: it.javaClass.simpleName) }
            saving = false
        }
    }

    Column(Modifier.fillMaxWidth().card(p).padding(14.dp)) {
        SectionLabel("Turn the gadget's recordings into text on")
        Spacer(Modifier.height(8.dp))
        if (!supported) {
            Text("Your server is too old to let this phone do it. Update the server to choose.", color = p.text2, fontSize = 14.sp)
            return@Column
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Pill("This phone", selected = mode == "phone", enabled = status != null && !saving) {
                if (problem != null) askSettings = true else set("phone")
            }
            Pill("Your server", selected = mode == "server", enabled = status != null && !saving) { set("server") }
        }
        if (problem != null) {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 4.dp)) {
                Text("This phone: " + problem.replaceFirstChar { it.lowercase() } + ".",
                    color = if (mode == "phone") p.redText else p.text2, fontSize = 13.sp, lineHeight = 18.sp,
                    modifier = Modifier.weight(1f))
                PlainButton("Open settings") { go(Screen.Settings) }
            }
        }
        Spacer(Modifier.height(6.dp))
        Text(when (mode) {
            "phone" -> "This phone fetches each new gadget recording from your server, turns it into text and saves it " +
                "in the library. When the app is closed this can lag by up to about 15 minutes; if the phone has not " +
                "done it after 30 minutes, your server does it itself."
            "server" -> "Your server turns them into text as soon as they arrive."
            else -> if (status == null) "Loading…" else "Choose where the text is made."
        }, color = p.text2, fontSize = 13.sp, lineHeight = 18.sp)
        val waiting = status?.waitingForPhone ?: 0
        if (waiting > 0) {
            Text("$waiting waiting for this phone", color = p.ink, fontSize = 14.sp, fontWeight = FontWeight.Medium,
                modifier = Modifier.padding(top = 6.dp))
        }
        if (mode == "phone") pickup?.let {
            Text(it, color = p.text2, fontSize = 13.sp, modifier = Modifier.padding(top = 4.dp))
        }
        if (saving) Text("Saving…", color = p.text2, fontSize = 13.sp, modifier = Modifier.padding(top = 4.dp))
        err?.let { Text(it, color = p.redText, fontSize = 13.sp, modifier = Modifier.padding(top = 4.dp)) }
    }

    if (askSettings) AlertDialog(
        onDismissRequest = { askSettings = false },
        title = { Text("Transcription is not ready on this phone", color = p.ink) },
        text = {
            Text((problem ?: "") + ". Set it up in Settings first; otherwise your server waits 30 minutes for the " +
                "phone and then does it itself.", color = p.text2)
        },
        confirmButton = { TextButton({ askSettings = false; go(Screen.Settings) }) { Text("Open settings", color = p.ink) } },
        dismissButton = { TextButton({ askSettings = false }) { Text("Cancel", color = p.ink) } },
    )
}
