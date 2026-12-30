package com.spike.lockschedule.ui

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.spike.lockschedule.R
import com.spike.lockschedule.data.PrefsStore
import com.spike.lockschedule.data.ScheduleDbHelper
import com.spike.lockschedule.databinding.DialogSyncSettingsBinding
import com.spike.lockschedule.security.TokenStore
import com.spike.lockschedule.sync.SyncEngine
import com.spike.lockschedule.sync.SyncScheduler
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

class SyncSettingsBottomSheet(
    private val onSyncCompleted: (String) -> Unit
) : BottomSheetDialogFragment() {

    private var _binding: DialogSyncSettingsBinding? = null
    private val binding get() = _binding!!

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = DialogSyncSettingsBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        val ctx = requireContext()
        val prefs = PrefsStore(ctx)
        val hasToken = TokenStore.hasToken(ctx)

        if (prefs.syncRepo.isNotBlank()) {
            binding.etPairConfig.setText(encodeDisplayHint(prefs))
        }
        binding.etSyncToken.hint = getString(
            if (hasToken) R.string.sync_token_hint else R.string.sync_token_label
        )
        binding.switchSyncTasks.isChecked = prefs.syncTasksEnabled
        binding.switchSyncNotes.isChecked = prefs.syncNotesEnabled
        binding.switchSyncSummary.isChecked = prefs.syncAgentSummaryEnabled

        when (prefs.syncIntervalMinutes) {
            0 -> binding.chipFreqManual.isChecked = true
            -1 -> binding.chipFreqOpen.isChecked = true
            30 -> binding.chipFreq30.isChecked = true
            180 -> binding.chipFreq180.isChecked = true
            else -> binding.chipFreq60.isChecked = true
        }

        binding.btnDisconnectSync.visibility = if (prefs.syncEnabled || hasToken) View.VISIBLE else View.GONE
        refreshStatusPanel(prefs)

        binding.btnCreatePat.setOnClickListener {
            val uri = Uri.parse(
                "https://github.com/settings/personal-access-tokens/new?name=LockSchedule-OPPO&contents=write&expires_in=90"
            )
            runCatching { startActivity(Intent(Intent.ACTION_VIEW, uri)) }
        }

        binding.btnDisconnectSync.setOnClickListener {
            prefs.syncEnabled = false
            prefs.syncEtag = ""
            prefs.lastSyncError = ""
            TokenStore.clearToken(ctx)
            SyncScheduler.cancelAll(ctx)
            onSyncCompleted(getString(R.string.sync_disconnected))
            dismiss()
        }

        binding.btnSaveSync.setOnClickListener {
            val rawCfg = binding.etPairConfig.text?.toString()?.trim().orEmpty()
            val rawToken = binding.etSyncToken.text?.toString()?.trim().orEmpty()

            if (rawCfg.startsWith("LS2:")) {
                val parsed = SyncEngine.parsePairingConfig(rawCfg)
                if (parsed.isFailure) {
                    binding.tvSyncStatusPanel.text = parsed.exceptionOrNull()?.message ?: getString(R.string.sync_need_config)
                    binding.tvSyncStatusPanel.setTextColor(ContextCompat.getColor(ctx, R.color.danger))
                    return@setOnClickListener
                }
                val cfg = parsed.getOrThrow()
                if (cfg.repo != prefs.syncRepo || cfg.path != prefs.syncPath) {
                    prefs.syncEtag = ""
                    prefs.lastSyncAt = 0L
                }
                prefs.syncRepo = cfg.repo
                prefs.syncBranch = cfg.branch
                prefs.syncPath = cfg.path
            } else if (prefs.syncRepo.isBlank()) {
                binding.tvSyncStatusPanel.setText(R.string.sync_need_config)
                binding.tvSyncStatusPanel.setTextColor(ContextCompat.getColor(ctx, R.color.danger))
                return@setOnClickListener
            }

            if (rawToken.isNotEmpty()) {
                TokenStore.saveToken(ctx, rawToken)
            } else if (!TokenStore.hasToken(ctx)) {
                binding.tvSyncStatusPanel.setText(R.string.sync_need_token)
                binding.tvSyncStatusPanel.setTextColor(ContextCompat.getColor(ctx, R.color.danger))
                return@setOnClickListener
            }

            prefs.syncTasksEnabled = binding.switchSyncTasks.isChecked
            prefs.syncNotesEnabled = binding.switchSyncNotes.isChecked
            prefs.syncAgentSummaryEnabled = binding.switchSyncSummary.isChecked
            prefs.syncIntervalMinutes = when {
                binding.chipFreqManual.isChecked -> 0
                binding.chipFreqOpen.isChecked -> -1
                binding.chipFreq30.isChecked -> 30
                binding.chipFreq180.isChecked -> 180
                else -> 60
            }
            prefs.syncEnabled = true
            SyncScheduler.updatePeriodicSchedule(ctx)

            binding.btnSaveSync.isEnabled = false
            binding.tvSyncStatusPanel.setText(R.string.sync_running)
            binding.tvSyncStatusPanel.setTextColor(ContextCompat.getColor(ctx, R.color.text_secondary))

            SyncEngine.syncAsync(ctx) { res ->
                if (_binding == null) return@syncAsync
                binding.btnSaveSync.isEnabled = true
                if (res.success) {
                    val msg = if (res.pulledCount == 0 && res.pushedCount == 0) {
                        getString(R.string.sync_done_up_to_date)
                    } else {
                        getString(R.string.sync_done_summary, res.pulledCount, res.pushedCount)
                    }
                    onSyncCompleted(msg)
                    dismiss()
                } else {
                    binding.tvSyncStatusPanel.text = getString(R.string.sync_failed, res.message)
                    binding.tvSyncStatusPanel.setTextColor(ContextCompat.getColor(ctx, R.color.danger))
                }
            }
        }
    }

    private fun refreshStatusPanel(prefs: PrefsStore) {
        val ctx = requireContext()
        val pending = ScheduleDbHelper.getInstance(ctx).getPendingOutboxCount()
        val lines = mutableListOf<String>()
        if (prefs.syncEnabled && TokenStore.hasToken(ctx)) {
            val timeText = if (prefs.lastSyncAt > 0L) {
                Instant.ofEpochMilli(prefs.lastSyncAt)
                    .atZone(ZoneId.systemDefault())
                    .format(DateTimeFormatter.ofPattern("MM-dd HH:mm"))
            } else {
                "尚未同步"
            }
            lines.add("仓库：${prefs.syncRepo}")
            lines.add("上次同步：$timeText  ·  待上传：$pending 条")
            if (prefs.lastSyncError.isNotBlank()) {
                lines.add("最近异常：${prefs.lastSyncError}")
                binding.tvSyncStatusPanel.setTextColor(ContextCompat.getColor(ctx, R.color.danger))
            } else {
                binding.tvSyncStatusPanel.setTextColor(ContextCompat.getColor(ctx, R.color.done_green))
            }
        } else {
            lines.add(getString(R.string.sync_status_off))
            binding.tvSyncStatusPanel.setTextColor(ContextCompat.getColor(ctx, R.color.text_secondary))
        }
        binding.tvSyncStatusPanel.text = lines.joinToString("\n")
    }

    private fun encodeDisplayHint(prefs: PrefsStore): String {
        return "${prefs.syncRepo} (${prefs.syncPath})"
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }
}
