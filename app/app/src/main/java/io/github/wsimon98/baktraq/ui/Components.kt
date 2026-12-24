package io.github.wsimon98.baktraq.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.wsimon98.baktraq.R

/** Section heading: sentence case, secondary text. */
@Composable
fun SectionLabel(text: String, modifier: Modifier = Modifier) =
    Text(text, color = Bk.colors.text2, fontSize = 14.sp, fontWeight = FontWeight.Medium,
        modifier = modifier.semantics { heading() })

/** Title at the top of a main tab. */
@Composable
fun ScreenTitle(text: String) =
    Text(text, color = Bk.colors.ink, fontSize = 24.sp, fontWeight = FontWeight.SemiBold,
        modifier = Modifier.padding(top = 6.dp, bottom = 14.dp).semantics { heading() })

/** For screens opened from a tab: a back arrow with the word "Back", then the title. */
@Composable
fun TopBar(title: String, back: () -> Unit) {
    val p = Bk.colors
    Row(Modifier.fillMaxWidth().padding(bottom = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        Row(
            Modifier.defaultMinSize(minHeight = 48.dp).clip(RoundedCornerShape(50))
                .clickable(role = Role.Button, onClick = back).padding(start = 4.dp, end = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(painterResource(R.drawable.ic_back), contentDescription = null, tint = p.ink, modifier = Modifier.size(22.dp))
            Spacer(Modifier.width(6.dp))
            Text("Back", color = p.ink, fontSize = 15.sp)
        }
        Spacer(Modifier.width(8.dp))
        Text(title, color = p.ink, fontSize = 18.sp, fontWeight = FontWeight.SemiBold, maxLines = 1,
            overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f).semantics { heading() })
    }
}

/** The logo mark (ink stem and bowl, background ring, red dot). */
@Composable
fun LogoMark(height: Dp, modifier: Modifier = Modifier) =
    Image(painterResource(R.drawable.ic_mark), contentDescription = null,
        modifier = modifier.size(width = height * 44f / 56f, height = height))

enum class PillStyle { Outline, Primary, Quiet }

/** A rounded button. [selected] fills it, for picking one of several choices. */
@Composable
fun Pill(
    text: String,
    modifier: Modifier = Modifier,
    selected: Boolean = false,
    enabled: Boolean = true,
    style: PillStyle = PillStyle.Outline,
    compact: Boolean = false,
    description: String? = null,
    onClick: () -> Unit,
) {
    val p = Bk.colors
    val filled = selected || style == PillStyle.Primary
    val shape = RoundedCornerShape(50)
    val fg = when {
        !enabled && filled -> p.text2
        !enabled -> p.text2.copy(alpha = 0.6f)
        filled -> p.onInk
        style == PillStyle.Quiet -> p.text2
        else -> p.ink
    }
    val bg = when {
        !enabled && filled -> p.line
        filled -> p.ink
        else -> Color.Transparent
    }
    val border = when {
        filled && enabled -> p.ink
        else -> p.line
    }
    Box(
        modifier
            .defaultMinSize(minHeight = 48.dp)
            .clip(shape)
            .background(bg, shape)
            .border(1.dp, border, shape)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .semantics {
                if (selected) this.selected = true
                if (description != null) contentDescription = description
            }
            .padding(horizontal = if (compact) 4.dp else 16.dp, vertical = 10.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(text, color = fg, fontWeight = FontWeight.SemiBold, fontSize = 15.sp, maxLines = 1,
            textAlign = TextAlign.Center)
    }
}

/** A switch with a one-line label and, if the effect is not obvious, a smaller line saying what it does. */
@Composable
fun SwitchRow(title: String, checked: Boolean, detail: String? = null, modifier: Modifier = Modifier,
              onChange: (Boolean) -> Unit) {
    val p = Bk.colors
    Row(
        modifier.fillMaxWidth().defaultMinSize(minHeight = 56.dp)
            .toggleable(value = checked, role = Role.Switch, onValueChange = onChange)
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f).padding(end = 12.dp)) {
            Text(title, color = p.ink, fontSize = 16.sp)
            if (detail != null) Text(detail, color = p.text2, fontSize = 13.sp, lineHeight = 18.sp)
        }
        Switch(checked = checked, onCheckedChange = null)
    }
}

@Composable
fun PrimaryButton(text: String, modifier: Modifier = Modifier, onClick: () -> Unit) =
    Button(onClick, modifier.heightIn(min = 48.dp)) { Text(text, fontSize = 16.sp) }

@Composable
fun PlainButton(text: String, modifier: Modifier = Modifier, color: Color = Bk.colors.ink, onClick: () -> Unit) =
    TextButton(onClick, modifier.heightIn(min = 48.dp)) { Text(text, color = color, fontSize = 15.sp) }

/** A card: the faint fill, rounded. */
fun Modifier.card(p: Palette): Modifier = this.background(p.card, RoundedCornerShape(14.dp))

@Composable
fun fieldColors() = Bk.colors.let { p ->
    OutlinedTextFieldDefaults.colors(
        focusedBorderColor = p.ink, unfocusedBorderColor = p.line,
        focusedTextColor = p.ink, unfocusedTextColor = p.ink, cursorColor = p.ink,
        focusedLabelColor = p.ink, unfocusedLabelColor = p.text2,
        focusedPlaceholderColor = p.text2, unfocusedPlaceholderColor = p.text2,
        focusedTrailingIconColor = p.text2, unfocusedTrailingIconColor = p.text2,
        focusedContainerColor = Color.Transparent, unfocusedContainerColor = Color.Transparent,
    )
}

/** Row of items that wraps onto more lines (two per line). */
@Composable
fun <T> FlowRowSimple(items: List<T>, content: @Composable (T) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        items.chunked(2).forEach { row ->
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) { row.forEach { content(it) } }
        }
    }
}
