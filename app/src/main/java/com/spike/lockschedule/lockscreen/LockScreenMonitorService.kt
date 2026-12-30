package com.spike.lockschedule.lockscreen

import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.media.AudioManager
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.spike.lockschedule.R
import com.spike.lockschedule.data.PrefsStore
import com.spike.lockschedule.data.ScheduleRepository

class LockScreenMonitorService : Service() {

    private var receiverRegistered = false

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != Intent.ACTION_SCREEN_ON) return
            if (!shouldRun(this@LockScreenMonitorService)) {
                stopSelf()
                return
            }
            val prefs = PrefsStore(this@LockScreenMonitorService)
            val km = getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
            if (!km.isKeyguardLocked) return

            val audio = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            if (audio.mode == AudioManager.MODE_RINGTONE ||
                audio.mode == AudioManager.MODE_IN_CALL ||
                audio.mode == AudioManager.MODE_IN_COMMUNICATION
            ) {
                return
            }

            val items = ScheduleRepository(this@LockScreenMonitorService).loadTodayItems()
            val remaining = items.count { !it.isCompleted }
            if (items.isEmpty() || (prefs.autoHideWhenAllDone && remaining == 0)) return

            val launch = Intent(this@LockScreenMonitorService, LockScreenActivity::class.java).apply {
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP or
                        Intent.FLAG_ACTIVITY_NO_ANIMATION
                )
            }
            runCatching { startActivity(launch) }
        }
    }

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
        val notif = NotificationCompat.Builder(this, MONITOR_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notif_check)
            .setContentTitle(getString(R.string.lock_monitor_notif_title))
            .setContentText(getString(R.string.lock_monitor_notif_sub))
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setVisibility(NotificationCompat.VISIBILITY_SECRET)
            .setSilent(true)
            .setOngoing(true)
            .build()

        val started = runCatching {
            val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            } else {
                0
            }
            ServiceCompat.startForeground(this, MONITOR_NOTIF_ID, notif, fgsType)
            true
        }.getOrElse { err ->
            PrefsStore(this).lastLockError = "守护启动失败: ${err.javaClass.simpleName}"
            false
        }

        if (!started) {
            stopSelf()
            return
        }

        if (!receiverRegistered) {
            ContextCompat.registerReceiver(
                this,
                screenReceiver,
                IntentFilter(Intent.ACTION_SCREEN_ON),
                ContextCompat.RECEIVER_EXPORTED
            )
            receiverRegistered = true
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!shouldRun(this)) {
            stopSelf()
            return START_NOT_STICKY
        }
        return START_STICKY
    }

    override fun onDestroy() {
        if (receiverRegistered) {
            runCatching { unregisterReceiver(screenReceiver) }
            receiverRegistered = false
        }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun ensureChannel() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (nm.getNotificationChannel(MONITOR_CHANNEL_ID) != null) return
        val ch = NotificationChannel(
            MONITOR_CHANNEL_ID,
            getString(R.string.lock_monitor_channel_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            setShowBadge(false)
            enableVibration(false)
            setSound(null, null)
            lockscreenVisibility = Notification.VISIBILITY_SECRET
        }
        nm.createNotificationChannel(ch)
    }

    companion object {
        private const val MONITOR_CHANNEL_ID = "lock_monitor_v2"
        private const val MONITOR_NOTIF_ID = 2010

        // Mode A relies on Android's native AccessibilityService lifecycle; no FGS needed.
        fun shouldRun(context: Context): Boolean {
            return PrefsStore(context).lockDisplayMode == PrefsStore.MODE_LOCK_ACTIVITY
        }

        fun syncState(context: Context) {
            val intent = Intent(context, LockScreenMonitorService::class.java)
            if (shouldRun(context)) {
                runCatching { ContextCompat.startForegroundService(context, intent) }
            } else {
                runCatching { context.stopService(intent) }
            }
        }
    }
}
