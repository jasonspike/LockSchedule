package com.spike.lockschedule.ui

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.SeekBar
import androidx.core.content.ContextCompat
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.spike.lockschedule.R
import com.spike.lockschedule.data.PrefsStore
import com.spike.lockschedule.databinding.DialogLockModeBinding
import com.spike.lockschedule.lockscreen.LockNotifObserverService
import com.spike.lockschedule.lockscreen.LockOverlayAccessibilityService
import com.spike.lockschedule.lockscreen.LockScreenMonitorService
import com.spike.lockschedule.notification.LockNotificationManager

class LockModeBottomSheet(
    private val onChanged: (String) -> Unit
) : BottomSheetDialogFragment() {

    private var _binding: DialogLockModeBinding? = null
    private val binding get() = _binding!!

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = DialogLockModeBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        val ctx = requireContext()
        val prefs = PrefsStore(ctx)

        when (prefs.lockDisplayMode) {
            PrefsStore.MODE_ACCESSIBILITY_OVERLAY -> binding.rbModeA11y.isChecked = true
            PrefsStore.MODE_LOCK_ACTIVITY -> binding.rbModeActivity.isChecked = true
            else -> binding.rbModeNotif.isChecked = true
        }

        if (prefs.lockCardGlassStyle == PrefsStore.GLASS_LIGHT) {
            binding.chipGlassLight.isChecked = true
        } else {
            binding.chipGlassDark.isChecked = true
        }

        if (prefs.lockCardPositionPolicy == PrefsStore.POSITION_SMART_AVOID) {
            binding.chipPosSmartAvoid.isChecked = true
            binding.tvPosPolicyHint.setText(R.string.lock_pos_smart_avoid_hint)
        } else {
            binding.chipPosPinTop.isChecked = true
            binding.tvPosPolicyHint.setText(R.string.lock_pos_pin_top_hint)
        }

        binding.etLockMotto.setText(prefs.lockCardMotto)
        binding.etLockMotto.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                prefs.lockCardMotto = s?.toString().orEmpty()
                LockOverlayAccessibilityService.activeInstance?.refreshLayoutPosition()
            }
        })

        binding.switchNotifFallback.isChecked = prefs.lockCardAllowNotifFallback
        binding.seekPosition.progress = (prefs.lockCardTopPercent - 18).coerceIn(0, 44)
        binding.seekOpacity.progress = (prefs.lockCardOpacityPercent - 55).coerceIn(0, 41)
        updatePositionLabel(prefs.lockCardTopPercent)
        updateOpacityLabel(prefs.lockCardOpacityPercent)

        binding.rgLockMode.setOnCheckedChangeListener { _, checkedId ->
            prefs.lockDisplayMode = when (checkedId) {
                R.id.rbModeA11y -> PrefsStore.MODE_ACCESSIBILITY_OVERLAY
                R.id.rbModeActivity -> PrefsStore.MODE_LOCK_ACTIVITY
                else -> PrefsStore.MODE_NOTIFICATION
            }
            LockScreenMonitorService.syncState(ctx)
            LockNotificationManager.refresh(ctx)
            LockOverlayAccessibilityService.activeInstance?.reconcile()
            onChanged(getString(R.string.lock_mode_saved))
        }

        binding.chipGroupGlass.setOnCheckedStateChangeListener { _, checkedIds ->
            prefs.lockCardGlassStyle = if (checkedIds.contains(R.id.chipGlassLight)) {
                PrefsStore.GLASS_LIGHT
            } else {
                PrefsStore.GLASS_DARK
            }
            LockOverlayAccessibilityService.activeInstance?.refreshLayoutPosition()
        }

        binding.chipGroupPosPolicy.setOnCheckedStateChangeListener { _, checkedIds ->
            val smartAvoid = checkedIds.contains(R.id.chipPosSmartAvoid)
            prefs.lockCardPositionPolicy = if (smartAvoid) {
                PrefsStore.POSITION_SMART_AVOID
            } else {
                PrefsStore.POSITION_PIN_TOP
            }
            binding.tvPosPolicyHint.setText(
                if (smartAvoid) R.string.lock_pos_smart_avoid_hint else R.string.lock_pos_pin_top_hint
            )
            LockOverlayAccessibilityService.activeInstance?.refreshLayoutPosition()
            refreshPermissionStatus()
        }

        binding.seekPosition.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                val pct = (18 + progress).coerceIn(18, 62)
                prefs.lockCardTopPercent = pct
                updatePositionLabel(pct)
                LockOverlayAccessibilityService.activeInstance?.refreshLayoutPosition()
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        })

        binding.seekOpacity.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                val pct = (55 + progress).coerceIn(55, 96)
                prefs.lockCardOpacityPercent = pct
                updateOpacityLabel(pct)
                LockOverlayAccessibilityService.activeInstance?.refreshLayoutPosition()
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        })

        binding.btnPreviewGlass.setOnClickListener {
            val svc = LockOverlayAccessibilityService.activeInstance
            if (svc != null) {
                svc.showPreview(8000L)
            } else {
                onChanged(getString(R.string.lock_preview_need_a11y))
                runCatching { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
            }
        }

        binding.switchNotifFallback.setOnCheckedChangeListener { _, checked ->
            prefs.lockCardAllowNotifFallback = checked
            LockNotificationManager.refresh(ctx)
        }

        binding.btnPermA11y.setOnClickListener {
            runCatching { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
        }

        binding.btnPermNotifListener.setOnClickListener {
            runCatching { startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)) }
        }

        binding.btnPermUsageAccess.setOnClickListener {
            runCatching { startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS)) }
        }

        binding.btnPermBattery.setOnClickListener {
            requestIgnoreBatteryOptimizations(ctx)
        }

        binding.btnPermAppDetails.setOnClickListener {
            val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.parse("package:${ctx.packageName}")
            }
            runCatching { startActivity(intent) }
        }

        refreshPermissionStatus()
    }

    override fun onResume() {
        super.onResume()
        refreshPermissionStatus()
    }

    private fun updatePositionLabel(pct: Int) {
        binding.tvPositionLabel.text = getString(R.string.lock_position_label, pct)
    }

    private fun updateOpacityLabel(pct: Int) {
        binding.tvOpacityLabel.text = getString(R.string.lock_opacity_label, pct)
    }

    private fun refreshPermissionStatus() {
        val ctx = requireContext()
        val permEnabled = LockOverlayAccessibilityService.isAccessibilityPermissionEnabled(ctx)
        val svcRunning = LockOverlayAccessibilityService.isRunning()
        val attached = LockOverlayAccessibilityService.isOverlayAttached()
        val prefs = PrefsStore(ctx)
        val avoidPart = when {
            prefs.lockCardPositionPolicy == PrefsStore.POSITION_PIN_TOP -> " · 位置:永远置顶"
            LockNotifObserverService.isRunning() -> " · 避让:已连(${LockNotifObserverService.otherNotifCount}条)"
            LockNotifObserverService.isPermissionGranted(ctx) -> " · 避让:等待连接"
            else -> " · 避让:未开"
        }
        val usageOk = LockOverlayAccessibilityService.hasUsageStatsPermission(ctx)
        val fastPart = if (usageOk) " · 秒隐:已开" else ""
        val statusLine = getString(
            R.string.lock_diag_status,
            if (permEnabled) "已开" else "未开",
            if (svcRunning) "已连" else "未连",
            if (attached) "已挂载" else "隐藏"
        ) + avoidPart + fastPart
        val err = PrefsStore(ctx).lastLockError
        binding.tvDiag3State.text = if (err.isNotBlank()) "$statusLine\n最近异常：$err" else statusLine
        binding.btnPermA11y.setText(if (svcRunning) R.string.lock_perm_a11y_ok else R.string.lock_perm_a11y_off)
        binding.btnPermA11y.setTextColor(
            ContextCompat.getColor(ctx, if (svcRunning) R.color.done_green else R.color.accent)
        )

        val notifListenerOk = LockNotifObserverService.isPermissionGranted(ctx)
        binding.btnPermNotifListener.setText(
            if (notifListenerOk) R.string.lock_perm_notif_listener_ok else R.string.lock_perm_notif_listener_off
        )
        binding.btnPermNotifListener.setTextColor(
            ContextCompat.getColor(ctx, if (notifListenerOk) R.color.done_green else R.color.text_primary)
        )

        binding.btnPermUsageAccess.setText(
            if (usageOk) R.string.lock_perm_usage_ok else R.string.lock_perm_usage_off
        )
        binding.btnPermUsageAccess.setTextColor(
            ContextCompat.getColor(ctx, if (usageOk) R.color.done_green else R.color.text_primary)
        )

        val pm = ctx.getSystemService(Context.POWER_SERVICE) as PowerManager
        val batOk = pm.isIgnoringBatteryOptimizations(ctx.packageName)
        binding.btnPermBattery.setText(if (batOk) R.string.lock_perm_battery_ok else R.string.lock_perm_battery_off)
        binding.btnPermBattery.setTextColor(
            ContextCompat.getColor(ctx, if (batOk) R.color.done_green else R.color.text_primary)
        )
    }

    @SuppressLint("BatteryLife")
    private fun requestIgnoreBatteryOptimizations(ctx: Context) {
        val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
            data = Uri.parse("package:${ctx.packageName}")
        }
        try {
            startActivity(intent)
        } catch (_: Exception) {
            runCatching { startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }
}
