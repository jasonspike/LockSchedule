package com.spike.lockschedule.ui

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import androidx.core.content.ContextCompat
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.spike.lockschedule.BuildConfig
import com.spike.lockschedule.R
import com.spike.lockschedule.data.PrefsStore
import com.spike.lockschedule.data.ScheduleDbHelper
import com.spike.lockschedule.databinding.DialogSettingsBinding
import com.spike.lockschedule.notification.LockNotificationManager
import com.spike.lockschedule.security.TokenStore
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

class SettingsBottomSheet(
    private val prefs: PrefsStore,
    private val hasCalendarPermission: () -> Boolean,
    private val onSettingsChanged: () -> Unit,
    private val onRequestCalendarSync: () -> Unit,
    private val onOpenNotifSettings: () -> Unit,
    private val onRefreshNow: () -> Unit,
    private val onOpenLockMode: () -> Unit,
    private val onOpenSyncSettings: () -> Unit,
    private val onCheckUpdateNow: () -> Unit,
    private val onMessage: (Int) -> Unit
) : BottomSheetDialogFragment() {

    private var _binding: DialogSettingsBinding? = null
    private val binding get() = _binding!!

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = DialogSettingsBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        refreshDiagnostics()

        binding.switchLockCard.isChecked = prefs.lockCardEnabled
        binding.switchAutoHide.isChecked = prefs.autoHideWhenAllDone
        binding.switchPrivacy.isChecked = prefs.privacyMode
        binding.switchCalendar.isChecked = prefs.calendarSyncEnabled && hasCalendarPermission()
        binding.switchAutoUpdate.isChecked = prefs.autoCheckUpdate
        binding.btnCheckUpdate.text = getString(R.string.btn_check_update, BuildConfig.VERSION_NAME)

        binding.switchLockCard.setOnCheckedChangeListener { _, checked ->
            prefs.lockCardEnabled = checked
            onSettingsChanged()
        }

        binding.switchAutoHide.setOnCheckedChangeListener { _, checked ->
            prefs.autoHideWhenAllDone = checked
            onSettingsChanged()
        }

        binding.switchPrivacy.setOnCheckedChangeListener { _, checked ->
            prefs.privacyMode = checked
            onSettingsChanged()
        }

        binding.switchAutoUpdate.setOnCheckedChangeListener { _, checked ->
            prefs.autoCheckUpdate = checked
        }

        binding.switchCalendar.setOnCheckedChangeListener { _, checked ->
            if (checked) {
                if (hasCalendarPermission()) {
                    prefs.calendarSyncEnabled = true
                    onSettingsChanged()
                } else {
                    binding.switchCalendar.isChecked = false
                    onRequestCalendarSync()
                    dismiss()
                }
            } else {
                prefs.calendarSyncEnabled = false
                onSettingsChanged()
            }
        }

        binding.btnOpenLockMode.setOnClickListener {
            dismiss()
            onOpenLockMode()
        }

        binding.btnNotifSettings.setOnClickListener {
            onOpenNotifSettings()
        }

        binding.btnRefreshNotif.setOnClickListener {
            onRefreshNow()
            dismiss()
        }

        binding.btnOpenSyncSettings.setOnClickListener {
            dismiss()
            onOpenSyncSettings()
        }

        binding.btnMirrorConfig.setOnClickListener {
            showMirrorDialog()
        }

        binding.btnCheckUpdate.setOnClickListener {
            dismiss()
            onCheckUpdateNow()
        }
    }

    override fun onResume() {
        super.onResume()
        refreshDiagnostics()
    }

    private fun showMirrorDialog() {
        val ctx = requireContext()
        val input = EditText(ctx).apply {
            setText(prefs.updateMirrorPrefix)
            hint = getString(R.string.mirror_dialog_hint)
            setSingleLine(true)
        }
        val padH = (20 * resources.displayMetrics.density).toInt()
        val container = FrameLayout(ctx).apply {
            setPadding(padH, padH / 2, padH, 0)
            addView(input)
        }
        MaterialAlertDialogBuilder(ctx)
            .setTitle(R.string.mirror_dialog_title)
            .setView(container)
            .setNeutralButton(R.string.clear_time) { _, _ ->
                prefs.updateMirrorPrefix = ""
                onMessage(R.string.mirror_cleared)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.save) { _, _ ->
                prefs.updateMirrorPrefix = input.text?.toString().orEmpty()
                onMessage(
                    if (prefs.updateMirrorPrefix.isEmpty()) R.string.mirror_cleared else R.string.mirror_saved
                )
            }
            .show()
    }

    private fun refreshDiagnostics() {
        val ctx = requireContext()
        val permOk = LockNotificationManager.hasNotificationPermission(ctx)
        val chOk = permOk && LockNotificationManager.isChannelHealthy(ctx)
        binding.tvDiagPerm.text = getString(
            if (permOk) R.string.diag_perm_ok else R.string.diag_perm_missing
        )
        binding.tvDiagPerm.setTextColor(
            ContextCompat.getColor(ctx, if (permOk) R.color.done_green else R.color.danger)
        )
        binding.tvDiagChannel.text = getString(
            if (chOk) R.string.diag_channel_ok else R.string.diag_channel_muted
        )
        binding.tvDiagChannel.setTextColor(
            ContextCompat.getColor(ctx, if (chOk) R.color.done_green else R.color.text_secondary)
        )

        if (prefs.syncEnabled && TokenStore.hasToken(ctx)) {
            val pending = ScheduleDbHelper.getInstance(ctx).getPendingOutboxCount()
            if (pending > 0) {
                binding.tvSyncStatusBadge.text = getString(R.string.sync_status_pending, pending)
                binding.tvSyncStatusBadge.setTextColor(ContextCompat.getColor(ctx, R.color.accent))
            } else {
                val timeStr = if (prefs.lastSyncAt > 0L) {
                    Instant.ofEpochMilli(prefs.lastSyncAt)
                        .atZone(ZoneId.systemDefault())
                        .format(DateTimeFormatter.ofPattern("HH:mm"))
                } else {
                    "刚刚"
                }
                binding.tvSyncStatusBadge.text = getString(R.string.sync_status_ok, timeStr)
                binding.tvSyncStatusBadge.setTextColor(ContextCompat.getColor(ctx, R.color.done_green))
            }
        } else {
            binding.tvSyncStatusBadge.setText(R.string.sync_status_off)
            binding.tvSyncStatusBadge.setTextColor(ContextCompat.getColor(ctx, R.color.text_secondary))
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }
}
