package io.github.wsimon98.baktraq.ui

import android.app.Activity
import android.view.WindowManager
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.core.view.WindowCompat

/** The logo's colours. Everything in the app is drawn with these. */
@Immutable
data class Palette(
    val background: Color,
    /** Text, the record disc, primary buttons. */
    val ink: Color,
    /** Text or ring on an ink surface. */
    val onInk: Color,
    /** The dot, recording state, the selected tab. */
    val red: Color,
    /** Red used for text (errors, the selected tab's word); darker in light mode so it stays readable on white. */
    val redText: Color,
    val text2: Color,
    val line: Color,
    val card: Color,
)

private val LightPalette = Palette(
    background = Color(0xFFFFFFFF), ink = Color(0xFF050B1F), onInk = Color(0xFFFFFFFF),
    red = Color(0xFFFF5148), redText = Color(0xFFC8251C),
    text2 = Color(0xFF4A5068), line = Color(0xFFE3E5EC), card = Color(0xFFF3F4F8),
)

private val DarkPalette = Palette(
    background = Color(0xFF050B1F), ink = Color(0xFFFFFFFF), onInk = Color(0xFF050B1F),
    red = Color(0xFFFF5148), redText = Color(0xFFFF5148),
    text2 = Color(0xFFB6BACB), line = Color(0xFF232A44), card = Color(0xFF0E1530),
)

val LocalPalette = staticCompositionLocalOf { LightPalette }

object Bk {
    val colors: Palette
        @Composable @ReadOnlyComposable get() = LocalPalette.current
}

private fun scheme(p: Palette, dark: Boolean): ColorScheme {
    val build = if (dark) ::darkScheme else ::lightScheme
    return build(p)
}

private fun lightScheme(p: Palette) = lightColorScheme(
    primary = p.ink, onPrimary = p.onInk, primaryContainer = p.card, onPrimaryContainer = p.ink,
    secondary = p.ink, onSecondary = p.onInk, secondaryContainer = p.card, onSecondaryContainer = p.ink,
    tertiary = p.red, onTertiary = p.onInk, tertiaryContainer = p.card, onTertiaryContainer = p.ink,
    background = p.background, onBackground = p.ink, surface = p.background, onSurface = p.ink,
    surfaceVariant = p.card, onSurfaceVariant = p.text2, surfaceTint = p.background,
    inverseSurface = p.ink, inverseOnSurface = p.onInk, inversePrimary = p.onInk,
    error = p.redText, onError = p.onInk, errorContainer = p.card, onErrorContainer = p.redText,
    outline = p.line, outlineVariant = p.line,
    surfaceBright = p.background, surfaceDim = p.card,
    surfaceContainerLowest = p.background, surfaceContainerLow = p.background, surfaceContainer = p.background,
    surfaceContainerHigh = p.card, surfaceContainerHighest = p.card,
)

private fun darkScheme(p: Palette) = darkColorScheme(
    primary = p.ink, onPrimary = p.onInk, primaryContainer = p.card, onPrimaryContainer = p.ink,
    secondary = p.ink, onSecondary = p.onInk, secondaryContainer = p.card, onSecondaryContainer = p.ink,
    tertiary = p.red, onTertiary = p.onInk, tertiaryContainer = p.card, onTertiaryContainer = p.ink,
    background = p.background, onBackground = p.ink, surface = p.background, onSurface = p.ink,
    surfaceVariant = p.card, onSurfaceVariant = p.text2, surfaceTint = p.background,
    inverseSurface = p.ink, inverseOnSurface = p.onInk, inversePrimary = p.onInk,
    error = p.redText, onError = p.onInk, errorContainer = p.card, onErrorContainer = p.redText,
    outline = p.line, outlineVariant = p.line,
    surfaceBright = p.background, surfaceDim = p.card,
    surfaceContainerLowest = p.background, surfaceContainerLow = p.background, surfaceContainer = p.background,
    surfaceContainerHigh = p.card, surfaceContainerHighest = p.card,
)

/** Light or dark, following the phone's setting. */
@Composable
fun BaktraqTheme(content: @Composable () -> Unit) {
    val dark = isSystemInDarkTheme()
    val p = if (dark) DarkPalette else LightPalette
    CompositionLocalProvider(LocalPalette provides p) {
        MaterialTheme(colorScheme = scheme(p, dark)) {
            CompositionLocalProvider(LocalContentColor provides p.ink, content = content)
        }
    }
}

object SystemBars {
    /**
     * Draw edge to edge behind normal status and navigation bars (their colours come from the theme);
     * screens keep their content out from under them with insets.
     */
    fun apply(a: Activity, keepScreenOn: Boolean = false) {
        WindowCompat.setDecorFitsSystemWindows(a.window, false)
        if (keepScreenOn) a.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else a.window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }
}
