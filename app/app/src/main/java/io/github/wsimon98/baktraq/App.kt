package io.github.wsimon98.baktraq

import android.app.Application
import io.github.wsimon98.baktraq.audio.Recovery
import io.github.wsimon98.baktraq.data.Prefs
import io.github.wsimon98.baktraq.data.Processing
import io.github.wsimon98.baktraq.data.RecordingStore
import io.github.wsimon98.baktraq.pickup.GadgetPickup
import io.github.wsimon98.baktraq.server.ServerSendStore
import io.github.wsimon98.baktraq.service.GadgetInbox
import io.github.wsimon98.baktraq.service.ReceiverService
import io.github.wsimon98.baktraq.service.RecorderService

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        RecordingStore.init(this)
        ServerSendStore.init(this)
        RecorderService.ensureChannels(this)
        ReceiverService.ensureChannel(this)
        Processing.schedule(this)
        Recovery.start(this)
        // Before the receiver can start in this process: gadget recordings a crash left behind.
        GadgetInbox.recoverAtStart(this)
        runCatching { GadgetPickup.schedule(this) }
        val days = Prefs(this).autoDeleteDays
        if (days > 0) Thread { RecordingStore.pruneOlderThan(days) }.start()
    }
}
