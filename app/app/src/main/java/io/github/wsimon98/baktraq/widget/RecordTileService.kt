package io.github.wsimon98.baktraq.widget

import android.content.ComponentName
import android.content.Context
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import io.github.wsimon98.baktraq.data.Prefs
import io.github.wsimon98.baktraq.data.loopLabel
import io.github.wsimon98.baktraq.service.Recorder

class RecordTileService : TileService() {
    override fun onStartListening() = paint()

    override fun onClick() {
        val loop = Prefs(this).loopMinutes
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startActivityAndCollapse(ToggleActivity.pending(this, 9_999, loop))
        } else {
            // The PendingIntent overload only exists on Android 14+; older versions take the Intent.
            @Suppress("DEPRECATION", "StartActivityAndCollapseDeprecated")
            startActivityAndCollapse(ToggleActivity.intent(this, loop))
        }
    }

    private fun paint() {
        val t = qsTile ?: return
        val rec = Recorder.state.value.recording
        t.state = if (rec) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        t.label = "baktraq"
        t.subtitle = if (rec) "Recording" else "Loop ${loopLabel(Prefs(this).loopMinutes)}"
        t.updateTile()
    }

    companion object {
        fun refresh(ctx: Context) =
            requestListeningState(ctx, ComponentName(ctx, RecordTileService::class.java))
    }
}
