package io.github.wsimon98.baktraq

import android.app.Application
import io.github.wsimon98.baktraq.audio.Recovery
import io.github.wsimon98.baktraq.data.Prefs
import io.github.wsimon98.baktraq.data.Processing
import io.github.wsimon98.baktraq.data.RecordingStore
import io.github.wsimon98.baktraq.server.ServerSendStore
import io.github.wsimon98.baktraq.service.RecorderService

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        RecordingStore.init(this)
        ServerSendStore.init(this)
        RecorderService.ensureChannels(this)
        Processing.schedule(this)
        Recovery.start(this)
        val days = Prefs(this).autoDeleteDays
        if (days > 0) Thread { RecordingStore.pruneOlderThan(days) }.start()
    }
}
