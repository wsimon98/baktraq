package io.github.wsimon98.baktraq.ui

import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.TextButton
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.launch
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.wsimon98.baktraq.data.Prefs
import io.github.wsimon98.baktraq.data.Recording
import io.github.wsimon98.baktraq.data.RecordingQuestions
import io.github.wsimon98.baktraq.data.RecordingStore
import io.github.wsimon98.baktraq.server.SendState
import io.github.wsimon98.baktraq.server.ServerSendStore
import io.github.wsimon98.baktraq.util.Fmt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
fun LibraryScreen(go: (Screen) -> Unit) {
    val p = Bk.colors
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var ask by remember { mutableStateOf(false) }
    var question by remember { mutableStateOf("") }
    var answer by remember { mutableStateOf("") }
    val version by RecordingStore.version.collectAsStateWithLifecycle()
    var all by remember { mutableStateOf<List<Recording>>(emptyList()) }
    LaunchedEffect(version) { all = withContext(Dispatchers.IO) { RecordingStore.list() } }
    val sendVersion by ServerSendStore.version.collectAsStateWithLifecycle()
    val sendOn = remember { Prefs(ctx).serverSend }
    var q by remember { mutableStateOf("") }
    val shown = remember(all, q) {
        if (q.isBlank()) all else all.filter {
            it.fullText.contains(q, true) || it.title.contains(q, true) || (it.summary?.contains(q, true) == true)
        }
    }

    Column(Modifier.fillMaxSize().padding(horizontal = 20.dp, vertical = 14.dp)) {
        ScreenTitle("Library")
        Pill("Ask recordings") { ask = true }
        Spacer(Modifier.height(8.dp))
        if (ask) AlertDialog(onDismissRequest = { ask = false }, title = { Text("Ask saved recordings") }, text = {
            Column {
                OutlinedTextField(question, { question = it }, label = { Text("Question") }, colors = fieldColors())
                Text(answer, color = p.ink, fontSize = 15.sp, modifier = Modifier.padding(top = 8.dp))
            }
        }, confirmButton = { TextButton({
            answer = "Processing..."
            scope.launch { answer = withContext(Dispatchers.IO) {
                runCatching { RecordingQuestions.ask(Prefs(ctx), question) }.getOrElse { it.message ?: "Failed" }
            } }
        }) { Text("Ask") } }, dismissButton = { TextButton({ ask = false }) { Text("Close") } })
        OutlinedTextField(q, { q = it }, Modifier.fillMaxWidth(), singleLine = true,
            label = { Text("Search transcripts") }, colors = fieldColors(),
            shape = RoundedCornerShape(14.dp))
        Spacer(Modifier.height(12.dp))
        if (shown.isEmpty()) {
            Text(if (all.isEmpty()) "Nothing recorded yet. Recordings you save appear here." else "No matches.",
                color = p.text2, fontSize = 15.sp, modifier = Modifier.padding(top = 24.dp))
        }
        LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            items(shown, key = { it.id }) { r ->
                Column(
                    Modifier.fillMaxWidth().card(p).clip(RoundedCornerShape(14.dp))
                        .clickable { go(Screen.Detail(r.id)) }.padding(14.dp)
                ) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text(r.title, color = p.ink, fontWeight = FontWeight.SemiBold, fontSize = 16.sp, modifier = Modifier.weight(1f))
                        Text(Fmt.dur(r.durationMs) + if (r.bookmarks.isNotEmpty()) "  ★${r.bookmarks.size}" else "",
                            color = p.text2, fontSize = 13.sp)
                    }
                    if (r.fromGadget || r.problem != null) {
                        Row(Modifier.padding(top = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            if (r.fromGadget) GadgetTag()
                            r.problem?.let { Text(it, color = p.redText, fontSize = 12.sp) }
                        }
                    }
                    val send = remember(sendVersion, r.id) { ServerSendStore.get(r.id).state }
                    if (sendOn || send != SendState.NONE) {
                        Text("Your server: " + send.label, fontSize = 12.sp, modifier = Modifier.padding(top = 2.dp),
                            color = when (send) { SendState.FAILED -> p.redText; SendState.SENT -> p.ink; else -> p.text2 })
                    }
                    val snippet = snippet(r, q)
                    if (snippet.isNotEmpty()) {
                        Spacer(Modifier.height(6.dp))
                        Text(buildAnnotatedString {
                            if (q.isBlank()) append(snippet) else {
                                var i = 0
                                while (true) {
                                    val j = snippet.indexOf(q, i, true)
                                    if (j < 0) { append(snippet.substring(i)); break }
                                    append(snippet.substring(i, j))
                                    withStyle(SpanStyle(color = p.redText, fontWeight = FontWeight.Bold)) { append(snippet.substring(j, j + q.length)) }
                                    i = j + q.length
                                }
                            }
                        }, color = p.text2, fontSize = 14.sp, maxLines = 3, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
    }
}

/** The small "gadget" tag on recordings that came from the gadget. */
@Composable
fun GadgetTag() {
    val p = Bk.colors
    Text("gadget", color = p.text2, fontSize = 11.sp, fontWeight = FontWeight.Medium,
        modifier = Modifier.border(1.dp, p.line, RoundedCornerShape(50)).padding(horizontal = 8.dp, vertical = 1.dp))
}

private fun snippet(r: Recording, q: String): String {
    val text = r.fullText
    if (q.isBlank() || text.isEmpty()) return text.take(220)
    val i = text.indexOf(q, ignoreCase = true)
    if (i < 0) return text.take(220)
    val a = (i - 60).coerceAtLeast(0)
    return (if (a > 0) "…" else "") + text.substring(a, (i + 160).coerceAtMost(text.length))
}
