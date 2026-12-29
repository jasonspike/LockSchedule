package com.spike.lockschedule.sync

import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.ComponentName
import android.content.Context
import com.spike.lockschedule.data.PrefsStore
import com.spike.lockschedule.security.TokenStore

object SyncScheduler {
    private const val JOB_PERIODIC_SYNC = 2001
    private const val JOB_UPLOAD_PENDING = 2002

    fun updatePeriodicSchedule(context: Context) {
        val prefs = PrefsStore(context)
        val js = context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as JobScheduler
        if (!prefs.syncEnabled || !TokenStore.hasToken(context) || prefs.syncIntervalMinutes <= 0) {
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

    fun schedulePendingUpload(context: Context, delayMs: Long = 12_000L) {
        val prefs = PrefsStore(context)
        if (!prefs.syncEnabled || !TokenStore.hasToken(context)) return
        val js = context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as JobScheduler
        val component = ComponentName(context, SyncJobService::class.java)
        val info = JobInfo.Builder(JOB_UPLOAD_PENDING, component)
            .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
            .setMinimumLatency(delayMs.coerceAtLeast(0L))
            .setOverrideDeadline((delayMs + 5 * 60_000L).coerceAtLeast(60_000L))
            .build()
        runCatching { js.schedule(info) }
    }

    fun cancelAll(context: Context) {
        val js = context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as JobScheduler
        js.cancel(JOB_PERIODIC_SYNC)
        js.cancel(JOB_UPLOAD_PENDING)
    }
}
