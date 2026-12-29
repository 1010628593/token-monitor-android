package io.github.u1010628593.tokenmonitor.refresh

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import io.github.u1010628593.tokenmonitor.TokenMonitorApp

class RefreshWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val app = applicationContext as TokenMonitorApp
        app.repository.refresh()
        return Result.success()
    }
}
