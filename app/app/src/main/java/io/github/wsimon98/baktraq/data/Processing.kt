package io.github.wsimon98.baktraq.data

import android.content.Context
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import java.util.concurrent.TimeUnit

object Processing {
    fun schedule(ctx: Context) {
        val wm = WorkManager.getInstance(ctx)
        if (!Prefs(ctx).autoProcess) { wm.cancelUniqueWork("baktraq-process"); return }
        val req = PeriodicWorkRequestBuilder<ProcessingWorker>(1, TimeUnit.HOURS)
            .setConstraints(Constraints.Builder().setRequiresCharging(true)
                .setRequiredNetworkType(NetworkType.UNMETERED).build()).build()
        wm.enqueueUniquePeriodicWork("baktraq-process", ExistingPeriodicWorkPolicy.KEEP, req)
    }
}
class ProcessingWorker(ctx: Context, params: WorkerParameters) : Worker(ctx, params) {
    override fun doWork(): Result {
        val prefs = Prefs(applicationContext)
        if (!prefs.autoProcess) return Result.success()
        var failed = false
        for (r in RecordingStore.list()) {
            if (isStopped || !prefs.autoProcess) break
            try {
                if (r.problem != null) continue
                if (r.lines.isEmpty() && Actions.transcribe(applicationContext, prefs, r.id) {} != null) {
                    failed = true; continue
                }
                if (prefs.allowsApi() && RecordingStore.load(r.id)?.summary == null &&
                    Actions.summarize(prefs, r.id) != null) failed = true
            } catch (e: Exception) { failed = true }
        }
        // One recording that never works must not keep the job retrying; the next hourly run tries again.
        return if (failed && runAttemptCount < 2) Result.retry() else Result.success()
    }
}
