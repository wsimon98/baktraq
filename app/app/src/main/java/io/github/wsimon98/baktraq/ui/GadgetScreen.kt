package io.github.wsimon98.baktraq.ui

import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiNetworkSpecifier
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PatternMatcher
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.wsimon98.baktraq.data.Prefs
import io.github.wsimon98.baktraq.gadget.AccessPoint
import io.github.wsimon98.baktraq.gadget.GadgetSetup
import io.github.wsimon98.baktraq.gadget.ReceiverConfig
import io.github.wsimon98.baktraq.net.UnreachableException
import io.github.wsimon98.baktraq.pickup.GadgetPickup
import io.github.wsimon98.baktraq.server.RecordingList
import io.github.wsimon98.baktraq.server.ServerApi
import io.github.wsimon98.baktraq.server.ServerRecording
import io.github.wsimon98.baktraq.server.ServerStatus
import io.github.wsimon98.baktraq.service.GadgetReceiver
import io.github.wsimon98.baktraq.util.Fmt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.OffsetDateTime

private const val NO_SERVER = "Add your server in Settings"
private const val UNREACHABLE = "Could not reach your server"
private const val NEARBY_WHY = "Needed to find the gadget's set-up Wi-Fi. baktraq does not use your location."

private fun friendly(e: Throwable): String = when (e) {
    is UnreachableException -> UNREACHABLE
    else -> e.message ?: e.javaClass.simpleName
}

/** Plain notes are ink; real errors are red. */
@Composable
private fun noteColor(s: String) = if (s == UNREACHABLE || s == NO_SERVER) Bk.colors.ink else Bk.colors.redText

@Composable
fun GadgetScreen(prefs: Prefs, go: (Screen) -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val p = Bk.colors
    var status by remember { mutableStateOf<ServerStatus?>(null) }
    var statusErr by remember { mutableStateOf<String?>(null) }
    var loading by remember { mutableStateOf(false) }
    val hasServer = remember { prefs.hasServerAddress() }
    var receiverOn by remember { mutableStateOf(prefs.receiverOn) }
    val notify = rememberPermission(Perms.notify, Perms.NOTIFY)

    fun setReceiverOn(on: Boolean) {
        if (on == receiverOn) return
        receiverOn = on
        prefs.receiverOn = on
        if (on && Build.VERSION.SDK_INT >= 33 && !notify.granted && !notify.blocked) notify.request()
        GadgetReceiver.apply(ctx)
    }

    fun refresh() {
        if (!prefs.hasServerAddress()) { statusErr = NO_SERVER; return }
        loading = true
        scope.launch {
            val r = withContext(Dispatchers.IO) { runCatching { ServerApi.status(prefs) } }
            r.onSuccess { st ->
                status = st; statusErr = null
                if (st.transcriber.isNotBlank()) prefs.gadgetTranscriber = st.transcriber
                GadgetPickup.schedule(ctx)
                GadgetPickup.kick(ctx)
            }.onFailure { statusErr = friendly(it) }
            loading = false
        }
    }
    LaunchedEffect(Unit) { refresh() }

    Column(Modifier.fillMaxSize().padding(horizontal = 20.dp, vertical = 12.dp).verticalScroll(rememberScrollState())) {
        ScreenTitle("Gadget")
        LiveGadgetCard()
        ReceiveOnPhoneCard(prefs, receiverOn, notify, ::setReceiverOn)
        Spacer(Modifier.height(16.dp))
        if (hasServer) {
            StatusCard(status, statusErr, loading) { refresh() }
            Spacer(Modifier.height(12.dp))
            TranscriberCard(prefs, status, go) { refresh() }
        } else {
            Column(Modifier.fillMaxWidth().card(p).padding(16.dp)) {
                Text("No server set", color = p.ink, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.height(4.dp))
                Text("The gadget can send its recordings to this phone (above) or to your own baktraq server. " +
                    "Add the server's address in Settings to see the gadget and what it recorded there. " +
                    "You can still put the gadget on Wi-Fi below.",
                    color = p.text2, fontSize = 14.sp, lineHeight = 20.sp)
            }
        }
        Spacer(Modifier.height(26.dp))
        WifiSetupSection(prefs) { setReceiverOn(true) }
        if (hasServer) {
            Spacer(Modifier.height(26.dp))
            GadgetRecordings(prefs, go)
        }
        Spacer(Modifier.height(40.dp))
    }
}

// ------------------------------------------------------------ 1. status

@Composable
private fun StatusCard(st: ServerStatus?, err: String?, loading: Boolean, refresh: () -> Unit) {
    val p = Bk.colors
    Column(Modifier.fillMaxWidth().card(p).padding(14.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            SectionLabel("Status", Modifier.weight(1f))
            Pill(if (loading) "Loading…" else "Refresh", enabled = !loading, onClick = refresh)
        }
        Spacer(Modifier.height(8.dp))
        when {
            err != null -> Text(err, color = noteColor(err), fontSize = 14.sp)
            st == null -> Text("Loading…", color = p.text2, fontSize = 14.sp)
            st.gadgets.isEmpty() -> Text("Your server does not know any gadget yet.", color = p.text2, fontSize = 14.sp)
            else -> st.gadgets.forEachIndexed { i, g ->
                if (i > 0) Spacer(Modifier.height(8.dp))
                Text(g.name.ifBlank { "Gadget" }, color = p.ink, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                StatusRow("Last seen", g.seenSecondsAgo?.let { ago(it) } ?: "not seen yet")
                g.recording?.let { StatusRow("Recording", "Recording now, " + Fmt.dur(it.seconds * 1000)) }
            }
        }
    }
}

@Composable
private fun StatusRow(k: String, v: String) {
    val p = Bk.colors
    Row(Modifier.padding(vertical = 3.dp)) {
        Text(k, color = p.text2, fontSize = 14.sp, modifier = Modifier.widthIn(min = 96.dp).padding(end = 8.dp))
        Text(v, color = p.ink, fontSize = 14.sp)
    }
}

private fun ago(s: Long): String = when {
    s < 60 -> "$s s ago"
    s < 3600 -> "${s / 60} min ago"
    s < 86_400 -> "${s / 3600} h ago"
    else -> "${s / 86_400} d ago"
}

// ------------------------------------------------------------ 2. put the gadget on a Wi-Fi network

private enum class Phase { IDLE, CONNECTING, CONNECTED }
private enum class ReceiverChoice(val label: String) {
    PHONE("This phone"), OTHER("Another receiver"), KEEP("Leave as it is"),
}

@Composable
private fun WifiSetupSection(prefs: Prefs, enableReceiver: () -> Unit) {
    val ctx = LocalContext.current
    val p = Bk.colors
    val scope = rememberCoroutineScope()
    val cm = remember { ctx.getSystemService(ConnectivityManager::class.java) }
    var phase by remember { mutableStateOf(Phase.IDLE) }
    var net by remember { mutableStateOf<Network?>(null) }
    var callback by remember { mutableStateOf<ConnectivityManager.NetworkCallback?>(null) }
    var note by remember { mutableStateOf<String?>(null) }
    var aps by remember { mutableStateOf<List<AccessPoint>>(emptyList()) }
    var saved by remember { mutableStateOf<List<String>>(emptyList()) }
    var scanning by remember { mutableStateOf(false) }
    var ssid by remember { mutableStateOf("") }
    var typed by remember { mutableStateOf(false) }
    var password by remember { mutableStateOf("") }
    var showPw by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var refused by remember { mutableStateOf(false) }
    var receiver by remember { mutableStateOf(ReceiverChoice.PHONE) }
    var receiverAddress by remember { mutableStateOf("") }
    var receiverKey by remember { mutableStateOf("") }
    var config by remember { mutableStateOf<ReceiverConfig?>(null) }
    var configError by remember { mutableStateOf(false) }
    val address = receiverAddress.trim()
    val validAddress = address.startsWith("ws://") && address.length > 5 ||
        address.startsWith("wss://") && address.length > 6

    LaunchedEffect(net, receiver) {
        config = null
        configError = false
        val network = net ?: return@LaunchedEffect
        if (receiver != ReceiverChoice.KEEP) return@LaunchedEffect
        val result = withContext(Dispatchers.IO) { runCatching { GadgetSetup.config(network) } }
        config = result.getOrNull()
        configError = result.isFailure
    }

    fun release() {
        callback?.let { runCatching { cm.unregisterNetworkCallback(it) } }
        callback = null; net = null; phase = Phase.IDLE
    }
    DisposableEffect(Unit) { onDispose { callback?.let { runCatching { cm.unregisterNetworkCallback(it) } } } }

    fun load(n: Network) {
        scanning = true
        scope.launch {
            val r = withContext(Dispatchers.IO) { runCatching { GadgetSetup.scan(n) to GadgetSetup.saved(n) } }
            r.onSuccess { aps = it.first; saved = it.second; note = null }
                .onFailure { note = "Connected, but the gadget did not answer: " + (it.message ?: "error") }
            scanning = false
        }
    }

    fun connect(prefix: String? = null) {
        release()
        note = (prefix?.let { "$it " } ?: "") + "Looking for the gadget's hotspot. Pick it if the phone asks."
        phase = Phase.CONNECTING
        val spec = WifiNetworkSpecifier.Builder()
            .setSsidPattern(PatternMatcher(GadgetSetup.HOTSPOT_PREFIX, PatternMatcher.PATTERN_PREFIX))
            .build()
        val req = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .setNetworkSpecifier(spec)
            .build()
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                net = network; phase = Phase.CONNECTED; note = "Connected to the gadget."; load(network)
            }
            override fun onUnavailable() {
                callback = null; net = null; phase = Phase.IDLE
                note = "No gadget found. It only shows up after four quick taps on its side button." +
                    if (refused) " Without ${Perms.nearbyName} permission the phone may not see it: allow it in the phone's settings and try again." else ""
            }
            override fun onLost(network: Network) {
                if (net == network) { net = null; phase = Phase.IDLE; note = "The gadget's hotspot went away." }
                callback?.let { runCatching { cm.unregisterNetworkCallback(it) } }; callback = null
            }
        }
        callback = cb
        try {
            cm.requestNetwork(req, cb, Handler(Looper.getMainLooper()))
        } catch (e: Exception) {
            callback = null; phase = Phase.IDLE; note = "Could not ask Android for the hotspot: " + (e.message ?: e.javaClass.simpleName)
        }
    }

    // Asked only here, when the set-up button is pressed. If refused, say so and try anyway, as before.
    val nearby = rememberPermission(Perms.nearby, Perms.NEARBY) { ok ->
        refused = !ok
        connect(if (ok) null else "${Perms.nearbyName} was not allowed, so the phone may not find the gadget. Trying anyway.")
    }

    SectionLabel("Put the gadget on a Wi-Fi network")
    Spacer(Modifier.height(6.dp))
    Text("On the gadget, tap the side button four times quickly first. It then opens its own set-up network.",
        color = p.text2, fontSize = 14.sp, lineHeight = 20.sp)
    Spacer(Modifier.height(10.dp))
    when (phase) {
        Phase.IDLE -> Pill("Set up gadget Wi-Fi", style = PillStyle.Primary) {
            when {
                nearby.granted -> { refused = false; connect() }
                nearby.blocked -> { refused = true; connect("${Perms.nearbyName} is not allowed, so the phone may not find the gadget. Trying anyway.") }
                else -> nearby.request()
            }
        }
        Phase.CONNECTING -> Pill("Cancel", style = PillStyle.Quiet) { release(); note = null }
        Phase.CONNECTED -> Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Pill(if (scanning) "Scanning…" else "Scan again", enabled = !scanning && !busy) { net?.let { load(it) } }
            Pill("Disconnect", style = PillStyle.Quiet, enabled = !busy) { release(); note = null }
        }
    }
    if (!nearby.granted) {
        Text(NEARBY_WHY, color = p.text2, fontSize = 13.sp, modifier = Modifier.padding(top = 6.dp))
        if (nearby.blocked || refused) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("${Perms.nearbyName}: not allowed.", color = p.ink, fontSize = 14.sp, modifier = Modifier.weight(1f))
                PlainButton("Open settings") { Perms.openAppSettings(ctx) }
            }
        }
    }
    note?.let { Text(it, color = p.ink, fontSize = 14.sp, modifier = Modifier.padding(top = 8.dp)) }

    val n = net
    if (phase == Phase.CONNECTED && n != null) {
        if (saved.isNotEmpty()) Text("Already knows: " + saved.joinToString(", "), color = p.text2, fontSize = 14.sp,
            modifier = Modifier.padding(top = 8.dp))
        Spacer(Modifier.height(8.dp))
        aps.forEach { ap ->
            val sel = !typed && ssid == ap.ssid
            Row(Modifier.fillMaxWidth().defaultMinSize(minHeight = 48.dp)
                .selectable(selected = sel, role = Role.RadioButton) { typed = false; ssid = ap.ssid },
                verticalAlignment = Alignment.CenterVertically) {
                RadioButton(selected = sel, onClick = null)
                Spacer(Modifier.width(10.dp))
                Text(ap.ssid, color = p.ink, fontSize = 15.sp, modifier = Modifier.weight(1f))
                Text((if (ap.authmode == 0) "open · " else "") + when {
                    ap.rssi >= -55 -> "strong"; ap.rssi >= -70 -> "ok"; else -> "weak"
                }, color = p.text2, fontSize = 12.sp)
            }
        }
        Row(Modifier.fillMaxWidth().defaultMinSize(minHeight = 48.dp)
            .selectable(selected = typed, role = Role.RadioButton) { typed = true; ssid = "" },
            verticalAlignment = Alignment.CenterVertically) {
            RadioButton(selected = typed, onClick = null)
            Spacer(Modifier.width(10.dp))
            Text("Type a name", color = p.ink, fontSize = 15.sp)
        }
        if (typed) OutlinedTextField(ssid, { ssid = it }, Modifier.fillMaxWidth().padding(vertical = 4.dp),
            label = { Text("Network name") }, singleLine = true, colors = fieldColors(), shape = RoundedCornerShape(12.dp))
        OutlinedTextField(
            password, { password = it }, Modifier.fillMaxWidth().padding(vertical = 4.dp),
            label = { Text("Wi-Fi password") }, singleLine = true,
            visualTransformation = if (showPw) VisualTransformation.None else PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
            trailingIcon = { TextButton({ showPw = !showPw }) { Text(if (showPw) "Hide" else "Show", color = p.text2, fontSize = 14.sp) } },
            colors = fieldColors(), shape = RoundedCornerShape(12.dp),
        )
        Spacer(Modifier.height(12.dp))
        SectionLabel("Where the gadget sends recordings")
        Column(Modifier.selectableGroup()) {
            ReceiverChoice.entries.forEach { choice ->
                val selected = receiver == choice
                Row(Modifier.fillMaxWidth().defaultMinSize(minHeight = 48.dp)
                    .selectable(selected = selected, enabled = !busy, role = Role.RadioButton) { receiver = choice },
                    verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(selected, onClick = null, enabled = !busy)
                    Spacer(Modifier.width(10.dp))
                    Text(choice.label, color = p.ink, fontSize = 15.sp)
                }
            }
        }
        when (receiver) {
            ReceiverChoice.PHONE -> Unit
            ReceiverChoice.OTHER -> {
                OutlinedTextField(receiverAddress, { receiverAddress = it }, Modifier.fillMaxWidth(),
                    label = { Text("Receiver address") }, singleLine = true, enabled = !busy,
                    isError = address.isNotEmpty() && !validAddress,
                    supportingText = { Text("Start with ws:// or wss://") }, colors = fieldColors())
                OutlinedTextField(receiverKey, { receiverKey = it }, Modifier.fillMaxWidth(),
                    label = { Text("Gadget key") }, singleLine = true, enabled = !busy,
                    supportingText = { Text("Leave blank to keep the current key") },
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password), colors = fieldColors())
            }
            ReceiverChoice.KEEP -> {
                val current = config
                if (current != null) {
                    StatusRow("Receiver", when (current.address) {
                        "auto" -> "Finds the phone"
                        "" -> "Nothing set"
                        else -> current.address
                    })
                    StatusRow("Gadget key", if (current.keySet) "Set" else "Not set")
                } else {
                    Text(if (configError) "Could not read the receiver settings" else "Reading receiver settings…",
                        color = p.text2, fontSize = 14.sp)
                }
            }
        }
        Spacer(Modifier.height(6.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Pill(if (busy) "Trying…" else "Send to gadget", style = PillStyle.Primary,
                enabled = !busy && ssid.isNotBlank() && (receiver != ReceiverChoice.OTHER || validAddress)) {
                busy = true
                val name = ssid.trim()
                val pw = password
                val choice = receiver
                val url = if (choice == ReceiverChoice.PHONE) "auto" else address
                val key = if (choice == ReceiverChoice.PHONE) prefs.receiverKey else receiverKey.takeIf { it.isNotBlank() }
                scope.launch {
                    if (choice != ReceiverChoice.KEEP) {
                        note = "Saving the receiver on the gadget…"
                        val err = withContext(Dispatchers.IO) {
                            runCatching { GadgetSetup.setReceiver(n, url, key) }
                                .getOrElse { "Could not save the receiver on the gadget." }
                        }
                        if (err != null) {
                            note = err
                            busy = false
                            return@launch
                        }
                        if (choice == ReceiverChoice.PHONE) enableReceiver()
                    }
                    note = "The gadget is trying \"$name\". This can take a moment…"
                    val err = withContext(Dispatchers.IO) { runCatching { GadgetSetup.submit(n, name, pw) }.getOrElse { it.message ?: it.javaClass.simpleName } }
                    note = if (err == null) "The gadget joined \"$name\" and saved it." else "Did not work: $err"
                    busy = false
                    if (err == null) saved = (saved + name).distinct()
                }
            }
            Pill("Done", enabled = !busy) {
                busy = true
                scope.launch {
                    val ok = withContext(Dispatchers.IO) { GadgetSetup.exit(n) }
                    busy = false; release()
                    note = if (ok) "The gadget left set-up mode." else "Disconnected. The gadget may still be in set-up mode."
                }
            }
        }
        Text("Done takes the gadget out of set-up mode.", color = p.text2, fontSize = 13.sp, modifier = Modifier.padding(top = 4.dp))
    }
}

// ------------------------------------------------------------ 3. recorded on the gadget

@Composable
private fun GadgetRecordings(prefs: Prefs, go: (Screen) -> Unit) {
    val scope = rememberCoroutineScope()
    val p = Bk.colors
    var list by remember { mutableStateOf<RecordingList?>(null) }
    var err by remember { mutableStateOf<String?>(null) }
    var loading by remember { mutableStateOf(false) }

    fun load() {
        if (!prefs.hasServerAddress()) { err = NO_SERVER; return }
        loading = true
        scope.launch {
            val r = withContext(Dispatchers.IO) { runCatching { ServerApi.recordings(prefs, source = "gadget", limit = 100) } }
            r.onSuccess { list = it; err = null }.onFailure { err = friendly(it) }
            loading = false
        }
    }
    LaunchedEffect(Unit) { load() }

    Row(verticalAlignment = Alignment.CenterVertically) {
        SectionLabel("Recorded on the gadget", Modifier.weight(1f))
        Pill(if (loading) "Loading…" else "Refresh", enabled = !loading) { load() }
    }
    Spacer(Modifier.height(8.dp))
    err?.let { Text(it, color = noteColor(it), fontSize = 14.sp) }
    val l = list
    if (err == null && l != null) {
        l.recordingNow.forEach { n ->
            Text("Recording now" + (if (n.gadget.isNotBlank()) " on ${n.gadget}" else "") + ", " + Fmt.dur(n.seconds * 1000),
                color = p.redText, fontSize = 14.sp, modifier = Modifier.padding(vertical = 4.dp))
        }
        if (l.recordings.isEmpty()) Text("Nothing recorded on the gadget yet.", color = p.text2, fontSize = 14.sp)
        l.recordings.forEach { r ->
            val title = recordingTitle(r)
            Column(Modifier.fillMaxWidth().padding(vertical = 5.dp).card(p).clip(RoundedCornerShape(14.dp))
                .clickable { go(Screen.GadgetRecording(r.id, title)) }.padding(14.dp)) {
                Text(title, color = p.ink, fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
                Text(listOf(r.gadget, dateLabel(r.startedAt), Fmt.dur(r.seconds * 1000), ServerApi.statusWords(r.status))
                    .filter { it.isNotBlank() }.joinToString("  ·  "),
                    color = if (r.status == "failed") p.redText else p.text2, fontSize = 13.sp)
            }
        }
    }
}

private fun recordingTitle(r: ServerRecording): String =
    r.title.ifBlank { dateLabel(r.startedAt).ifBlank { "Recording" } }

private fun dateLabel(s: String): String {
    if (s.isBlank()) return ""
    val inst = runCatching { Instant.parse(s) }.getOrNull()
        ?: runCatching { OffsetDateTime.parse(s).toInstant() }.getOrNull()
    return inst?.let { Fmt.title(it.toEpochMilli()) } ?: s
}

@Composable
fun GadgetRecordingScreen(id: String, title: String, prefs: Prefs, back: () -> Unit) {
    val p = Bk.colors
    var rec by remember { mutableStateOf<ServerRecording?>(null) }
    var err by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(id) {
        val r = withContext(Dispatchers.IO) { runCatching { ServerApi.recording(prefs, id) } }
        r.onSuccess { rec = it }.onFailure { err = friendly(it) }
    }
    Column(Modifier.fillMaxSize().padding(horizontal = 20.dp, vertical = 14.dp).verticalScroll(rememberScrollState())) {
        TopBar("Gadget recording", back)
        val r = rec
        Text(r?.let { recordingTitle(it) } ?: title, color = p.ink, fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
        if (r != null) Text(listOf(r.gadget, Fmt.dur(r.seconds * 1000), ServerApi.statusWords(r.status))
            .filter { it.isNotBlank() }.joinToString("  ·  "), color = p.text2, fontSize = 13.sp)
        Spacer(Modifier.height(10.dp))
        when {
            err != null -> Text(err ?: "", color = noteColor(err ?: ""), fontSize = 14.sp)
            r == null -> Text("Loading…", color = p.text2, fontSize = 14.sp)
            r.transcript.isNotBlank() -> SelectionContainer {
                Column {
                    SectionLabel("Transcript"); Spacer(Modifier.height(6.dp))
                    Text(r.transcript, color = p.ink, fontSize = 16.sp, lineHeight = 22.sp)
                }
            }
            r.status == "recorded" -> Text("Not turned into text yet. Check back soon.", color = p.text2, fontSize = 14.sp)
            else -> Text("No transcript.", color = p.text2, fontSize = 14.sp)
        }
        Spacer(Modifier.height(40.dp))
    }
}
