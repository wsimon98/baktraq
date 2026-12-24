package io.github.wsimon98.baktraq.widget

import android.app.Activity
import android.appwidget.AppWidgetManager
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.wsimon98.baktraq.data.LOOP_CHOICES
import io.github.wsimon98.baktraq.data.Prefs
import io.github.wsimon98.baktraq.data.loopLabel
import io.github.wsimon98.baktraq.ui.BaktraqTheme
import io.github.wsimon98.baktraq.ui.Bk
import io.github.wsimon98.baktraq.ui.SystemBars
import io.github.wsimon98.baktraq.ui.card

/** Shown when the widget is placed: choose its loop length. */
class WidgetConfigActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        SystemBars.apply(this)
        val id = intent?.extras?.getInt(AppWidgetManager.EXTRA_APPWIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID)
            ?: AppWidgetManager.INVALID_APPWIDGET_ID
        setResult(Activity.RESULT_CANCELED, Intent().putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, id))
        if (id == AppWidgetManager.INVALID_APPWIDGET_ID) { finish(); return }
        val prefs = Prefs(this)
        setContent {
            BaktraqTheme {
                val p = Bk.colors
                Column(
                    Modifier.fillMaxSize().background(p.background)
                        .windowInsetsPadding(WindowInsets.safeDrawing)
                        .verticalScroll(rememberScrollState())
                        .padding(24.dp),
                    verticalArrangement = Arrangement.Center,
                ) {
                    Text("Widget loop length", color = p.ink, fontSize = 22.sp, fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.semantics { heading() })
                    Spacer(Modifier.height(6.dp))
                    Text("Tap the widget to start. Tap again to stop and save.\nLoops keep only the last few minutes. ∞ keeps everything.",
                        color = p.text2, fontSize = 14.sp, lineHeight = 20.sp)
                    Spacer(Modifier.height(20.dp))
                    LOOP_CHOICES.forEach { m ->
                        Box(
                            Modifier.fillMaxWidth().padding(vertical = 5.dp).card(p).clip(RoundedCornerShape(14.dp))
                                .clickable {
                                    prefs.setWidgetLoop(id, m)
                                    RecordWidget.render(this@WidgetConfigActivity, AppWidgetManager.getInstance(this@WidgetConfigActivity), id)
                                    setResult(Activity.RESULT_OK, Intent().putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, id))
                                    finish()
                                }
                                .defaultMinSize(minHeight = 56.dp)
                                .padding(horizontal = 18.dp, vertical = 14.dp),
                            contentAlignment = Alignment.CenterStart,
                        ) {
                            Text(
                                if (m == 0) "∞   Record until stopped" else "${loopLabel(m)}   Keep the last $m minute${if (m > 1) "s" else ""}",
                                color = p.ink, fontSize = 18.sp,
                            )
                        }
                    }
                }
            }
        }
    }
}
