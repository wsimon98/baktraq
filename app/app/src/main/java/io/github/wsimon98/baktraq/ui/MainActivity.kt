package io.github.wsimon98.baktraq.ui

import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.wsimon98.baktraq.R
import io.github.wsimon98.baktraq.data.Prefs
import io.github.wsimon98.baktraq.pickup.GadgetPickup
import io.github.wsimon98.baktraq.service.GadgetReceiver

sealed interface Screen {
    data object Home : Screen
    data object Library : Screen
    data object Settings : Screen
    data class Detail(val id: String) : Screen
    data object Gadget : Screen
    data class GadgetRecording(val id: String, val title: String) : Screen
}

private data class Tab(val screen: Screen, val label: String, val icon: Int)

private val TABS = listOf(
    Tab(Screen.Home, "Record", R.drawable.ic_nav_record),
    Tab(Screen.Library, "Library", R.drawable.ic_nav_library),
    Tab(Screen.Gadget, "Gadget", R.drawable.ic_nav_gadget),
    Tab(Screen.Settings, "Settings", R.drawable.ic_nav_settings),
)

private val Screen.isTab: Boolean get() = TABS.any { it.screen == this }

class MainActivity : ComponentActivity() {
    /** Goes up each time something (widget, tile, shortcut) needed the microphone and sent the user here. */
    private var micAsked by mutableIntStateOf(0)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val prefs = Prefs(this)
        SystemBars.apply(this, prefs.keepScreenOn)
        if (intent?.getBooleanExtra(EXTRA_NEED_MIC, false) == true) micAsked++
        // "Receive on this phone" starts with the app if it is switched on (and at boot), and pickup runs now.
        if (prefs.receiverOn) GadgetReceiver.apply(this)
        runCatching { GadgetPickup.kick(this) }

        setContent {
            BaktraqTheme {
                var shown by remember { mutableStateOf(prefs.consentShown) }
                if (!shown) {
                    Scaffold(containerColor = Bk.colors.background, contentColor = Bk.colors.ink) { padding ->
                        Column(Modifier.fillMaxSize().padding(padding).padding(24.dp).verticalScroll(rememberScrollState()),
                            verticalArrangement = Arrangement.spacedBy(20.dp)) {
                            LogoMark(36.dp)
                            ScreenTitle("Before you record")
                            Text("baktraq records what is said around you. Tell the people you record, and get their consent where the law asks for it.")
                            Pill("Got it", style = PillStyle.Primary) {
                                prefs.consentShown = true
                                shown = true
                            }
                        }
                    }
                } else AppScreens(prefs, micAsked) { SystemBars.apply(this@MainActivity, it) }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.getBooleanExtra(EXTRA_NEED_MIC, false)) micAsked++
    }

    companion object {
        const val EXTRA_NEED_MIC = "need_mic"

        /** Opens the app on the Record screen, which asks for the microphone. */
        fun needMic(ctx: Context): Intent =
            Intent(ctx, MainActivity::class.java).putExtra(EXTRA_NEED_MIC, true)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AppScreens(prefs: Prefs, micAsked: Int, onScreenOn: (Boolean) -> Unit) {
    val p = Bk.colors
    var stack by remember { mutableStateOf(listOf<Screen>(Screen.Home)) }
    LaunchedEffect(micAsked) { if (micAsked > 0) stack = listOf(Screen.Home) }
    // Tabs replace the stack, so switching tabs never piles up a back stack.
    val go: (Screen) -> Unit = { s -> stack = if (s.isTab) listOf(s) else stack + s }
    val back: () -> Unit = { stack = if (stack.size > 1) stack.dropLast(1) else listOf(Screen.Home) }
    val current = stack.last()
    BackHandler(enabled = stack.size > 1 || current != Screen.Home, onBack = back)

    Scaffold(
        containerColor = p.background,
        contentColor = p.ink,
        contentWindowInsets = WindowInsets.safeDrawing,
        bottomBar = {
            if (current.isTab) Column {
                HorizontalDivider(color = p.line)
                NavigationBar(containerColor = p.background, contentColor = p.ink, tonalElevation = 0.dp) {
                    TABS.forEach { t ->
                        NavigationBarItem(
                            selected = current == t.screen,
                            onClick = { go(t.screen) },
                            icon = { Icon(painterResource(t.icon), contentDescription = null) },
                            label = { Text(t.label, fontSize = 12.sp) },
                            colors = NavigationBarItemDefaults.colors(
                                selectedIconColor = p.red, selectedTextColor = p.redText, indicatorColor = p.card,
                                unselectedIconColor = p.text2, unselectedTextColor = p.text2,
                            ),
                        )
                    }
                }
            }
        },
    ) { pad ->
        Box(Modifier.fillMaxSize().padding(pad).consumeWindowInsets(pad).imePadding()) {
            when (val s = current) {
                Screen.Home -> HomeScreen(prefs, micAsked)
                Screen.Library -> LibraryScreen(go)
                Screen.Settings -> SettingsScreen(prefs, onScreenOn)
                is Screen.Detail -> DetailScreen(s.id, prefs, back)
                Screen.Gadget -> GadgetScreen(prefs, go)
                is Screen.GadgetRecording -> GadgetRecordingScreen(s.id, s.title, prefs, back)
            }
        }
    }
}
