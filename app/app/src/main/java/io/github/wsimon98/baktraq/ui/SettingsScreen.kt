package io.github.wsimon98.baktraq.ui

import android.os.Build
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.wsimon98.baktraq.data.Engine
import io.github.wsimon98.baktraq.data.Prefs
import io.github.wsimon98.baktraq.data.Processing
import io.github.wsimon98.baktraq.data.Provider
import io.github.wsimon98.baktraq.data.cleanKey
import io.github.wsimon98.baktraq.pickup.GadgetPickup
import io.github.wsimon98.baktraq.server.ServerApi
import io.github.wsimon98.baktraq.server.ServerSend
import io.github.wsimon98.baktraq.service.Recorder
import io.github.wsimon98.baktraq.transcribe.CloudApi
import io.github.wsimon98.baktraq.transcribe.DeviceModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SettingsScreen(prefs: Prefs, onScreenOn: (Boolean) -> Unit) {
    val ctx = LocalContext.current
    val p = Bk.colors
    val scope = rememberCoroutineScope()
    var localOnly by remember { mutableStateOf(prefs.localOnly) }
    var summaryBase by remember { mutableStateOf(prefs.summaryBaseUrl) }
    var autoProcess by remember { mutableStateOf(prefs.autoProcess) }
    var engine by remember { mutableStateOf(prefs.engine) }
    var provider by remember { mutableStateOf(prefs.provider) }
    // Re-read provider-scoped values when the provider changes.
    var key by remember(provider) { mutableStateOf(prefs.apiKey) }
    var stt by remember(provider) { mutableStateOf(prefs.sttModel) }
    var chat by remember(provider) { mutableStateOf(prefs.chatModel) }
    var base by remember { mutableStateOf(prefs.customBaseUrl) }
    var showKey by remember { mutableStateOf(false) }
    var chunk by remember { mutableIntStateOf(prefs.chunkSeconds) }
    var autoDel by remember { mutableIntStateOf(prefs.autoDeleteDays) }
    var screenOn by remember { mutableStateOf(prefs.keepScreenOn) }
    var installed by remember { mutableStateOf(DeviceModel.installed(ctx)) }
    var dl by remember { mutableStateOf<Float?>(null) }
    var dlErr by remember { mutableStateOf<String?>(null) }
    var test by remember { mutableStateOf<String?>(null) }
    val rec by Recorder.state.collectAsStateWithLifecycle()
    val recording = rec.recording

    Column(Modifier.fillMaxSize().padding(horizontal = 20.dp, vertical = 12.dp).verticalScroll(rememberScrollState())) {
        ScreenTitle("Settings")

        PermissionsSection()

        Spacer(Modifier.height(22.dp))
        SectionLabel("Gadget loop")
        GadgetOptions("Loop length", prefs.loopWindowMinutes, listOf(30 to "30 min", 60 to "1 hour",
            240 to "4 hours", 1440 to "24 hours", 0 to "Everything")) { prefs.loopWindowMinutes = it }
        GadgetOptions("Keep button keeps the last", prefs.keepMinutes,
            listOf(5, 15, 30).map { it to "$it minutes" }) { prefs.keepMinutes = it }
        GadgetOptions("Gadget sounds", prefs.gadgetSounds,
            listOf("off" to "Off", "low" to "Low", "high" to "High")) { prefs.gadgetSounds = it }
        Text("The gadget picks this up the next time it connects", color = p.text2, fontSize = 13.sp)

        Spacer(Modifier.height(22.dp))
        SectionLabel("Privacy and processing")
        SwitchRow("Device only", localOnly,
            detail = "Blocks every cloud API call. Your own server has its own switches below.") {
            localOnly = it; prefs.localOnly = it
        }
        SwitchRow("Process saved audio while charging on Wi-Fi", autoProcess,
            detail = "Transcribes saved recordings in the background, and summarizes them if a cloud API is allowed.") {
            autoProcess = it; prefs.autoProcess = it; Processing.schedule(ctx)
        }

        Spacer(Modifier.height(18.dp))
        SectionLabel("Transcription")
        if (recording) Text("Changes apply to the next recording.", color = p.text2, fontSize = 13.sp)
        Spacer(Modifier.height(8.dp))
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf(Engine.OFF to "Off", Engine.DEVICE to "On device", Engine.CLOUD to "Cloud API").forEach { (e, l) ->
                Pill(l, selected = engine == e) { engine = e; prefs.engine = e }
            }
        }
        Spacer(Modifier.height(6.dp))
        Text(when (engine) {
            Engine.OFF -> "Audio only. You can still transcribe saved recordings later."
            Engine.DEVICE -> "Live, word by word, fully offline. English only. Uses some battery."
            Engine.CLOUD -> "More accurate. Sends ${chunk}s clips to your provider while recording, so text appears in bursts."
        }, color = p.text2, fontSize = 14.sp)

        Spacer(Modifier.height(22.dp))
        SectionLabel("On-device model")
        Spacer(Modifier.height(8.dp))
        when {
            dl != null -> {
                LinearProgressIndicator(progress = { dl ?: 0f }, color = p.ink, trackColor = p.line, modifier = Modifier.fillMaxWidth())
                Text("Downloading… ${((dl ?: 0f) * 100).toInt()}%", color = p.text2, fontSize = 14.sp)
            }
            installed -> Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Installed (Zipformer English, about 70 MB)", color = p.ink, fontSize = 14.sp, modifier = Modifier.weight(1f))
                Pill("Remove", style = PillStyle.Quiet) { DeviceModel.dir(ctx).deleteRecursively(); installed = false }
            }
            else -> Pill("Download (about 70 MB)", style = PillStyle.Primary) {
                dl = 0f; dlErr = null
                scope.launch {
                    val err = withContext(Dispatchers.IO) {
                        runCatching { DeviceModel.download(ctx) { f -> dl = f } }.exceptionOrNull()?.message
                    }
                    dl = null; dlErr = err; installed = DeviceModel.installed(ctx)
                }
            }
        }
        dlErr?.let { Text(it, color = p.redText, fontSize = 14.sp) }

        Spacer(Modifier.height(22.dp))
        SectionLabel("Cloud API (transcription and summaries)")
        Spacer(Modifier.height(8.dp))
        FlowRowSimple(Provider.entries.map { it }) { pr ->
            Pill(pr.label.substringBefore(" ("), selected = provider == pr) { provider = pr; prefs.provider = pr; test = null }
        }
        Spacer(Modifier.height(10.dp))
        if (provider == Provider.CUSTOM) {
            Field("Transcription base URL (.../v1)", base) { base = it; prefs.customBaseUrl = it }
            Field("Separate summary URL (optional)", summaryBase) { summaryBase = it; prefs.summaryBaseUrl = it }
            Text("Custom API key optional. Device only blocks both addresses.", color = p.text2, fontSize = 13.sp)
        }
        OutlinedTextField(
            key, { key = it; prefs.apiKey = it }, Modifier.fillMaxWidth().padding(vertical = 4.dp),
            label = { Text("${provider.label.substringBefore(" (")} API key") }, singleLine = true,
            visualTransformation = if (showKey) VisualTransformation.None else PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
            trailingIcon = { TextButton({ showKey = !showKey }) { Text(if (showKey) "Hide" else "Show", color = p.text2, fontSize = 14.sp) } },
            colors = fieldColors(), shape = RoundedCornerShape(12.dp),
        )
        Field(if (provider.sttViaChat) "Transcription model (must accept audio)" else "Transcription model", stt) { stt = it; prefs.sttModel = it }
        Field("Summary model", chat) { chat = it; prefs.chatModel = it }
        Spacer(Modifier.height(6.dp))
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Pill("Test key") {
                test = "Testing…"
                scope.launch {
                    test = withContext(Dispatchers.IO) {
                        runCatching { "✓ Works: " + CloudApi.chat(prefs, "Reply with exactly: OK", "ping").take(40) }
                            .getOrElse { "✗ " + it.message }
                    }
                }
            }
            PlainButton("Reset models", color = p.text2) {
                stt = provider.defaultSttModel; prefs.sttModel = stt
                chat = provider.defaultChatModel; prefs.chatModel = chat
            }
        }
        test?.let {
            Text(it, color = if (it.startsWith("✗")) p.redText else p.ink, fontSize = 14.sp, modifier = Modifier.padding(top = 6.dp))
        }
        Spacer(Modifier.height(10.dp))
        Text("Live clip length", color = p.ink, fontSize = 15.sp)
        Spacer(Modifier.height(6.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf(8, 15, 30).forEach { s -> Pill("${s}s", selected = chunk == s) { chunk = s; prefs.chunkSeconds = s } }
        }
        Text("Shorter means faster text, slightly less accurate, and more requests. Silent clips are never sent.",
            color = p.text2, fontSize = 13.sp, modifier = Modifier.padding(top = 4.dp))

        Spacer(Modifier.height(22.dp))
        ServerSettings(prefs)

        Spacer(Modifier.height(22.dp))
        SectionLabel("Storage")
        Spacer(Modifier.height(8.dp))
        Text("Delete saved recordings automatically after", color = p.ink, fontSize = 15.sp)
        Spacer(Modifier.height(6.dp))
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf(0 to "Never", 7 to "7 days", 30 to "30 days", 90 to "90 days").forEach { (d, l) ->
                Pill(l, selected = autoDel == d) { autoDel = d; prefs.autoDeleteDays = d }
            }
        }

        Spacer(Modifier.height(22.dp))
        SectionLabel("Display")
        SwitchRow("Keep screen on", screenOn, detail = "While baktraq is open.") {
            screenOn = it; prefs.keepScreenOn = it; onScreenOn(it)
        }

        Spacer(Modifier.height(22.dp))
        SectionLabel("Shortcuts")
        Spacer(Modifier.height(6.dp))
        Text("• Home-screen widget: touch and hold the home screen, then Widgets, then baktraq. Pick its loop length when placing it. Add several for different lengths.\n" +
            "• Quick Settings tile: pull down twice, tap the pencil to edit, and drag \"baktraq\" in. It uses the last loop length you chose.\n" +
            "• Notification: Save, Mark and Stop while recording.",
            color = p.text2, fontSize = 14.sp, lineHeight = 20.sp)
        Spacer(Modifier.height(40.dp))
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun <T> GadgetOptions(label: String, initial: T, options: List<Pair<T, String>>, set: (T) -> Unit) {
    var selected by remember { mutableStateOf(initial) }
    Text(label, color = Bk.colors.ink, modifier = Modifier.padding(vertical = 8.dp))
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        options.forEach { (value, title) ->
            Pill(title, selected = selected == value) { selected = value; set(value) }
        }
    }
}

/** Each permission the app uses, its state, and a button to change it. */
@Composable
private fun PermissionsSection() {
    val ctx = LocalContext.current
    val mic = rememberPermission(Perms.mic, Perms.MIC)
    val notifyPerm = rememberPermission(Perms.notify, Perms.NOTIFY)
    val notifyOn = notificationsOnState()
    val nearby = rememberPermission(Perms.nearby, Perms.NEARBY)

    SectionLabel("Permissions")
    Spacer(Modifier.height(4.dp))
    PermissionRow("Microphone", "To record.", mic.granted,
        if (mic.granted || mic.blocked) "Open settings" else "Allow") {
        if (mic.granted || mic.blocked) Perms.openAppSettings(ctx) else mic.request()
    }
    // Before Android 13 there is no notification permission, only the switch in the system settings.
    val askNotify = Build.VERSION.SDK_INT >= 33 && !notifyPerm.granted && !notifyPerm.blocked
    PermissionRow("Notifications", "To show that recording is on, and stop it from anywhere.", notifyOn,
        if (askNotify) "Allow" else "Open settings") {
        if (askNotify) notifyPerm.request() else Perms.openNotificationSettings(ctx)
    }
    PermissionRow("${Perms.nearbyName} (gadget set-up)",
        "To find the gadget's set-up Wi-Fi. baktraq does not use your location.", nearby.granted,
        if (nearby.granted || nearby.blocked) "Open settings" else "Allow") {
        if (nearby.granted || nearby.blocked) Perms.openAppSettings(ctx) else nearby.request()
    }
}

@Composable
private fun PermissionRow(title: String, why: String, allowed: Boolean, button: String, onClick: () -> Unit) {
    val p = Bk.colors
    Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).padding(end = 10.dp)) {
            Text(title, color = p.ink, fontSize = 16.sp)
            Text(why, color = p.text2, fontSize = 13.sp, lineHeight = 18.sp)
            Text(if (allowed) "Allowed" else "Not allowed", color = if (allowed) p.ink else p.redText,
                fontSize = 14.sp, fontWeight = FontWeight.Medium)
        }
        Pill(button, style = if (allowed) PillStyle.Outline else PillStyle.Primary, onClick = onClick)
    }
}

@Composable
private fun ServerSettings(prefs: Prefs) {
    val ctx = LocalContext.current
    val p = Bk.colors
    val scope = rememberCoroutineScope()
    var send by remember { mutableStateOf(prefs.serverSend) }
    var auto by remember { mutableStateOf(prefs.serverAuto) }
    var wifi by remember { mutableStateOf(prefs.serverWifiOnly) }
    var home by remember { mutableStateOf(prefs.serverHome) }
    var away by remember { mutableStateOf(prefs.serverAway) }
    var key by remember { mutableStateOf(prefs.serverKey) }
    var test by remember { mutableStateOf<String?>(null) }

    SectionLabel("Your server")
    Text("Your own baktraq server. \"Device only\" does not cover it; it has its own switches.",
        color = p.text2, fontSize = 13.sp, modifier = Modifier.padding(top = 4.dp))
    Spacer(Modifier.height(4.dp))
    Field("Server address at home", home, "http://192.168.1.50:8750") { home = it; prefs.serverHome = it; test = null }
    Field("Server address away (optional)", away, "an address that works when you are out, for example over a VPN") {
        away = it; prefs.serverAway = it; test = null
    }
    SecretField("Server key (or paste the link)", key) {
        val k = if ('#' in it) cleanKey(it) else it
        key = k; prefs.serverKey = k; test = null
    }
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 4.dp)) {
        Pill("Test") {
            test = "Testing…"
            scope.launch { test = withContext(Dispatchers.IO) { ServerApi.test(prefs) } }
        }
        test?.let { Text(it, color = if (it.startsWith("Reached (")) p.ink else p.text2, fontSize = 14.sp,
            modifier = Modifier.padding(start = 10.dp)) }
    }

    Spacer(Modifier.height(4.dp))
    SwitchRow("Send recordings to your server", send) {
        send = it; prefs.serverSend = it
        if (!it) ServerSend.cancelAll(ctx)
    }
    if (send) {
        SwitchRow("Automatically after each saved recording", auto, modifier = Modifier.padding(start = 16.dp)) {
            auto = it; prefs.serverAuto = it
        }
    }
    SwitchRow("Only on Wi-Fi", wifi,
        detail = "For everything sent to or fetched from your server, including gadget recordings this phone turns into text.") {
        wifi = it; prefs.serverWifiOnly = it
        ServerSend.requeueWaiting(ctx)
        GadgetPickup.schedule(ctx)
    }
}

@Composable
private fun SecretField(label: String, value: String, onChange: (String) -> Unit) {
    var show by remember { mutableStateOf(false) }
    OutlinedTextField(
        value, onChange, Modifier.fillMaxWidth().padding(vertical = 4.dp),
        label = { Text(label) }, singleLine = true,
        visualTransformation = if (show) VisualTransformation.None else PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
        trailingIcon = { TextButton({ show = !show }) { Text(if (show) "Hide" else "Show", color = Bk.colors.text2, fontSize = 14.sp) } },
        colors = fieldColors(), shape = RoundedCornerShape(12.dp),
    )
}

@Composable
private fun Field(label: String, value: String, hint: String? = null, onChange: (String) -> Unit) =
    OutlinedTextField(value, onChange, Modifier.fillMaxWidth().padding(vertical = 4.dp), label = { Text(label) },
        placeholder = hint?.let { h -> { Text(h, fontSize = 14.sp) } },
        singleLine = true, colors = fieldColors(), shape = RoundedCornerShape(12.dp))
