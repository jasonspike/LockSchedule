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
import com.spike.lockschedule.lockscreen.LockDisplayCoordinator
import com.spike.lockschedule.notification.LockNotificationManager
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
            LockDisplayCoordinator.setMasterEnabled(requireContext(), checked)
            refreshDiagnostics()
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

        binding.btnEditMotto.setOnClickListener {
            showMottoDialog()
        }

        binding.btnNotifSettings.setOnClickListener {
            onOpenNotifSettings()
        }

        binding.btnRefreshNotif.setOnClickListener {
            if (!prefs.lockCardEnabled) {
                LockDisplayCoordinator.revokeAll(requireContext())
                onRefreshNow()
                return@setOnClickListener
            }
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

    private fun showMottoDialog() {
        val ctx = requireContext()
        val input = EditText(ctx).apply {
            setText(prefs.lockCardMotto)
            hint = getString(R.string.lock_motto_hint)
            setSingleLine(true)
        }
        val padH = (20 * resources.displayMetrics.density).toInt()
        val container = FrameLayout(ctx).apply {
            setPadding(padH, padH / 2, padH, 0)
            addView(input)
        }
        MaterialAlertDialogBuilder(ctx)
            .setTitle(R.string.motto_dialog_title)
            .setMessage(R.string.lock_motto_helper)
            .setView(container)
            .setNeutralButton(R.string.clear_time) { _, _ ->
                prefs.lockCardMotto = ""
                LockDisplayCoordinator.sync(ctx)
                onMessage(R.string.motto_cleared)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.save) { _, _ ->
                prefs.lockCardMotto = input.text?.toString().orEmpty()
                LockDisplayCoordinator.sync(ctx)
                onMessage(
                    if (prefs.lockCardMotto.isEmpty()) R.string.motto_cleared else R.string.motto_saved
                )
            }
            .show()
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
        val masterOn = prefs.lockCardEnabled
        binding.btnRefreshNotif.isEnabled = masterOn
        binding.btnRefreshNotif.alpha = if (masterOn) 1f else 0.5f
        if (!masterOn) {
            binding.tvDiagPerm.setText(R.string.diag_master_off)
            binding.tvDiagPerm.setTextColor(ContextCompat.getColor(ctx, R.color.text_secondary))
            binding.tvDiagChannel.setText(R.string.diag_widget_active)
            binding.tvDiagChannel.setTextColor(ContextCompat.getColor(ctx, R.color.text_secondary))
        } else {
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
        }

        if (prefs.isSyncConfigured(ctx)) {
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
                val modeTag = if (prefs.syncTransportMode == PrefsStore.SYNC_MODE_BRIDGE) {
                    prefs.syncBridgeHost.ifBlank { "电脑直连" }
                } else {
                    "GitHub"
                }
                binding.tvSyncStatusBadge.text = getString(R.string.sync_status_ok_mode, modeTag, timeStr)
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
