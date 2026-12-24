package io.github.wsimon98.baktraq.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews
import io.github.wsimon98.baktraq.R
import io.github.wsimon98.baktraq.data.Prefs
import io.github.wsimon98.baktraq.data.loopLabel
import io.github.wsimon98.baktraq.service.Recorder

class RecordWidget : AppWidgetProvider() {

    override fun onUpdate(ctx: Context, mgr: AppWidgetManager, ids: IntArray) {
        ids.forEach { render(ctx, mgr, it) }
    }

    override fun onDeleted(ctx: Context, ids: IntArray) {
        val p = Prefs(ctx); ids.forEach { p.removeWidget(it) }
    }

    companion object {
        fun updateAll(ctx: Context) {
            val mgr = AppWidgetManager.getInstance(ctx)
            mgr.getAppWidgetIds(ComponentName(ctx, RecordWidget::class.java)).forEach { render(ctx, mgr, it) }
        }

        fun render(ctx: Context, mgr: AppWidgetManager, id: Int) {
            val loop = Prefs(ctx).widgetLoop(id)
            val rec = Recorder.state.value.recording
            val v = RemoteViews(ctx.packageName, R.layout.widget_record)
            v.setImageViewResource(R.id.bg, if (rec) R.drawable.widget_rec else R.drawable.widget_idle)
            v.setTextViewText(R.id.label, if (rec) "■" else loopLabel(loop))
            v.setOnClickPendingIntent(R.id.root, ToggleActivity.pending(ctx, id, loop))
            mgr.updateAppWidget(id, v)
        }
    }
}
