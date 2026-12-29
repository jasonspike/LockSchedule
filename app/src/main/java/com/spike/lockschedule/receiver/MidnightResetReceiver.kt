package com.spike.lockschedule.receiver

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.spike.lockschedule.data.ScheduleRepository
import com.spike.lockschedule.notification.LockNotificationManager
import java.time.LocalDate
import java.time.ZoneId

class MidnightResetReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val repo = ScheduleRepository(context)
        repo.prefs.notifPage = 0
        LockNotificationManager.refresh(context)
        com.spike.lockschedule.lockscreen.LockScreenMonitorService.syncState(context)
        scheduleNextMidnight(context)
    }

    companion object {
        const val ACTION_MIDNIGHT_REFRESH = "com.spike.lockschedule.ACTION_MIDNIGHT_REFRESH"
        private const val REQUEST_CODE = 9001

        fun scheduleNextMidnight(context: Context) {
            val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            val nextMidnight = LocalDate.now()
                .plusDays(1)
                .atStartOfDay(ZoneId.systemDefault())
                .plusMinutes(1)
                .toInstant()
                .toEpochMilli()

            val intent = Intent(context, MidnightResetReceiver::class.java).apply {
                action = ACTION_MIDNIGHT_REFRESH
            }
            val pi = PendingIntent.getBroadcast(
                context,
                REQUEST_CODE,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            am.setAndAllowWhileIdle(AlarmManager.RTC, nextMidnight, pi)
        }
    }
}
