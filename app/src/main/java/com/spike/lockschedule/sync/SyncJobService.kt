package com.spike.lockschedule.sync

import android.app.job.JobParameters
import android.app.job.JobService
import java.util.concurrent.Executors

class SyncJobService : JobService() {
    private val executor = Executors.newSingleThreadExecutor()
    @Volatile
    private var cancelled = false

    override fun onStartJob(params: JobParameters?): Boolean {
        cancelled = false
        val appCtx = applicationContext
        executor.execute {
            val result = SyncEngine.syncBlocking(appCtx)
            if (!cancelled) {
                val retry = !result.success && result.shouldRetry
                jobFinished(params, retry)
            }
        }
        return true
    }

    override fun onStopJob(params: JobParameters?): Boolean {
        cancelled = true
        return true
    }

    override fun onDestroy() {
        super.onDestroy()
        executor.shutdownNow()
    }
}
