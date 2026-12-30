package com.spike.lockschedule.lockscreen

import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Bundle
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.spike.lockschedule.R
import com.spike.lockschedule.notification.NotificationActionReceiver
import java.time.DayOfWeek
import java.time.LocalDate

class LockScreenActivity : AppCompatActivity() {

    private var cardBinder: LockCardBinder? = null
    private var touchStartY = 0f

    private val systemCloseReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_USER_PRESENT, Intent.ACTION_SCREEN_OFF -> finishSafely()
            }
        }
    }

    private val dataChangedReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == NotificationActionReceiver.ACTION_DATA_CHANGED) {
                cardBinder?.bind(isPreview = false, compact = false)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            // Intentionally NEVER call setTurnScreenOn(true)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED)
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_SHOW_WALLPAPER)

        setContentView(R.layout.activity_lock_screen)

        val root: View = findViewById(R.id.lockScreenRoot)
        val content: View = findViewById(R.id.lockScreenContent)
        val tvDate: TextView = findViewById(R.id.tvLockDate)
        val btnUnlock: TextView = findViewById(R.id.btnLockUnlock)
        val cardView: View = findViewById(R.id.glassCard)

        val today = LocalDate.now()
        val week = when (today.dayOfWeek) {
            DayOfWeek.MONDAY -> "周一"
            DayOfWeek.TUESDAY -> "周二"
            DayOfWeek.WEDNESDAY -> "周三"
            DayOfWeek.THURSDAY -> "周四"
            DayOfWeek.FRIDAY -> "周五"
            DayOfWeek.SATURDAY -> "周六"
            DayOfWeek.SUNDAY -> "周日"
            else -> ""
        }
        tvDate.text = "${today.monthValue}月${today.dayOfMonth}日 · $week"

        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            val density = resources.displayMetrics.density
            content.setPadding(
                content.paddingLeft,
                bars.top + (44 * density).toInt(),
                content.paddingRight,
                bars.bottom + (32 * density).toInt()
            )
            insets
        }

        val binder = LockCardBinder(
            context = this,
            rootView = cardView,
            onUserDismiss = { finishSafely() },
            onAllDoneDismiss = { finishSafely() },
            onRequestUnlock = { requestUnlock() }
        )
        cardBinder = binder
        binder.bind(isPreview = false, compact = false)

        btnUnlock.setOnClickListener { requestUnlock() }
        root.setOnTouchListener { _, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    touchStartY = ev.rawY
                    false
                }
                MotionEvent.ACTION_UP -> {
                    if (touchStartY - ev.rawY > 120 * resources.displayMetrics.density) {
                        requestUnlock()
                        true
                    } else {
                        false
                    }
                }
                else -> false
            }
        }
    }

    override fun onStart() {
        super.onStart()
        val sysFilter = IntentFilter().apply {
            addAction(Intent.ACTION_USER_PRESENT)
            addAction(Intent.ACTION_SCREEN_OFF)
        }
        ContextCompat.registerReceiver(this, systemCloseReceiver, sysFilter, ContextCompat.RECEIVER_EXPORTED)
        ContextCompat.registerReceiver(
            this,
            dataChangedReceiver,
            IntentFilter(NotificationActionReceiver.ACTION_DATA_CHANGED),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
    }

    override fun onResume() {
        super.onResume()
        val km = getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
        if (!km.isKeyguardLocked) {
            finishSafely()
            return
        }
        cardBinder?.bind(isPreview = false, compact = false)
    }

    override fun onStop() {
        super.onStop()
        runCatching { unregisterReceiver(systemCloseReceiver) }
        runCatching { unregisterReceiver(dataChangedReceiver) }
    }

    override fun onDestroy() {
        cardBinder?.release()
        cardBinder = null
        super.onDestroy()
    }

    private fun requestUnlock() {
        val km = getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
        km.requestDismissKeyguard(this, object : KeyguardManager.KeyguardDismissCallback() {
            override fun onDismissSucceeded() {
                finishSafely()
            }

            override fun onDismissCancelled() {
                // Keep card visible
            }
        })
    }

    private fun finishSafely() {
        finish()
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)
    }
}
