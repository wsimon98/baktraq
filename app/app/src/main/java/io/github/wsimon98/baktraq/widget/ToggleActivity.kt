package io.github.wsimon98.baktraq.widget

import android.app.Activity
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Bundle
import io.github.wsimon98.baktraq.service.Recorder

/**
 * Invisible trampoline. Android 14+ only lets an app start a microphone foreground service while it
 * has a visible activity, so widget and tile taps briefly open this, start/stop, and vanish.
 */
class ToggleActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val loop = intent.getIntExtra(Recorder.EXTRA_LOOP, -1)
        Recorder.send(this, Recorder.ACTION_TOGGLE, if (loop >= 0) loop else null)
        finish()
        @Suppress("DEPRECATION") overridePendingTransition(0, 0)
    }

    companion object {
        fun intent(ctx: Context, loop: Int): Intent =
            Intent(ctx, ToggleActivity::class.java)
                .putExtra(Recorder.EXTRA_LOOP, loop)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)

        fun pending(ctx: Context, requestCode: Int, loop: Int): PendingIntent =
            PendingIntent.getActivity(
                ctx, requestCode, intent(ctx, loop),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
    }
}
