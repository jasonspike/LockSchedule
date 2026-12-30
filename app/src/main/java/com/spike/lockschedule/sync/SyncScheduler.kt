package com.spike.lockschedule.sync

import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.ComponentName
import android.content.Context
import com.spike.lockschedule.data.PrefsStore

object SyncScheduler {
    private const val JOB_PERIODIC_SYNC = 2001
    private const val JOB_UPLOAD_PENDING = 2002

    fun updatePeriodicSchedule(context: Context) {
        val prefs = PrefsStore(context)
        val js = context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as JobScheduler
        if (!prefs.isSyncConfigured(context) || prefs.syncIntervalMinutes <= 0) {
            js.cancel(JOB_PERIODIC_SYNC)
            return
        }
        val periodMs = (prefs.syncIntervalMinutes.coerceAtLeast(15) * 60_000L)
        val component = ComponentName(context, SyncJobService::class.java)
        val info = JobInfo.Builder(JOB_PERIODIC_SYNC, component)
            .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
            .setPeriodic(periodMs)
            .setPersisted(true)
            .build()
        runCatching { js.schedule(info) }
    }

    fun schedulePendingUpload(context: Context, delayMs: Long = -1L) {
        val prefs = PrefsStore(context)
        if (!prefs.isSyncConfigured(context)) return
        val effectiveDelay = if (delayMs >= 0L) {
            delayMs
        } else if (prefs.syncTransportMode == PrefsStore.SYNC_MODE_BRIDGE) {
            2_500L
        } else {
            12_000L
        }
        val js = context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as JobScheduler
        val component = ComponentName(context, SyncJobService::class.java)
        val info = JobInfo.Builder(JOB_UPLOAD_PENDING, component)
            .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
            .setMinimumLatency(effectiveDelay)
            .setOverrideDeadline((effectiveDelay + 5 * 60_000L).coerceAtLeast(60_000L))
            .build()
        runCatching { js.schedule(info) }
    }

    fun cancelAll(context: Context) {
        val js = context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as JobScheduler
        js.cancel(JOB_PERIODIC_SYNC)
        js.cancel(JOB_UPLOAD_PENDING)
    }
}
