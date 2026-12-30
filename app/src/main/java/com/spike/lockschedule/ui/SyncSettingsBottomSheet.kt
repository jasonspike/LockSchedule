package com.spike.lockschedule.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.spike.lockschedule.R
import com.spike.lockschedule.data.PrefsStore
import com.spike.lockschedule.data.ScheduleDbHelper
import com.spike.lockschedule.databinding.DialogSyncSettingsBinding
import com.spike.lockschedule.security.TokenStore
import com.spike.lockschedule.sync.LocalBridgeClient
import com.spike.lockschedule.sync.OversizedInfo
import com.spike.lockschedule.sync.SyncEngine
import com.spike.lockschedule.sync.SyncProtocol
import com.spike.lockschedule.sync.SyncScheduler
import com.spike.lockschedule.sync.SyncStatus
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.concurrent.Executors

class SyncSettingsBottomSheet(
    private val onSyncCompleted: (String) -> Unit
) : BottomSheetDialogFragment() {

    private var _binding: DialogSyncSettingsBinding? = null
    private val binding get() = _binding!!
    private var pendingExportInfo: OversizedInfo? = null
    private var isExporting = false
    private var isSyncing = false
    private var isDiscovering = false
    private val bgExecutor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())

    private val exportLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/x-ndjson")
    ) { uri ->
        val info = pendingExportInfo
        pendingExportInfo = null
        if (uri == null || info == null) return@registerForActivityResult
        startExport(info, uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState != null) {
            val sha = savedInstanceState.getString(STATE_EXPORT_SHA).orEmpty()
            val repo = savedInstanceState.getString(STATE_EXPORT_REPO).orEmpty()
            val branch = savedInstanceState.getString(STATE_EXPORT_BRANCH).orEmpty()
            val path = savedInstanceState.getString(STATE_EXPORT_PATH).orEmpty()
            if (sha.isNotEmpty() && repo.isNotEmpty()) {
                pendingExportInfo = OversizedInfo(
                    repo = repo,
                    branch = branch,
                    path = path,
                    sha = sha,
                    size = savedInstanceState.getLong(STATE_EXPORT_SIZE, 0L),
                    reason = savedInstanceState.getString(STATE_EXPORT_REASON).orEmpty(),
                    detectedAt = savedInstanceState.getLong(STATE_EXPORT_DETECTED_AT, 0L)
                )
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        pendingExportInfo?.let { info ->
            outState.putString(STATE_EXPORT_REPO, info.repo)
            outState.putString(STATE_EXPORT_BRANCH, info.branch)
            outState.putString(STATE_EXPORT_PATH, info.path)
            outState.putString(STATE_EXPORT_SHA, info.sha)
            outState.putLong(STATE_EXPORT_SIZE, info.size)
            outState.putString(STATE_EXPORT_REASON, info.reason)
            outState.putLong(STATE_EXPORT_DETECTED_AT, info.detectedAt)
        }
    }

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

        val isBridge = prefs.syncTransportMode == PrefsStore.SYNC_MODE_BRIDGE
        if (isBridge) {
            binding.chipModeBridge.isChecked = true
        } else {
            binding.chipModeGithub.isChecked = true
        }
        updateModePanels(isBridge)

        if (prefs.syncBridgeUrl.isNotBlank()) {
            binding.etBridgeUrl.setText(prefs.syncBridgeUrl)
        }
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
            15 -> binding.chipFreq15.isChecked = true
            60 -> binding.chipFreq60.isChecked = true
            else -> binding.chipFreq30.isChecked = true
        }

        binding.btnDisconnectSync.visibility = if (prefs.syncEnabled || hasToken) View.VISIBLE else View.GONE
        refreshStatusPanel(prefs)
        refreshOversizedCard(prefs)

        binding.chipGroupTransport.setOnCheckedStateChangeListener { _, checkedIds ->
            val bridgeSelected = checkedIds.contains(R.id.chipModeBridge)
            updateModePanels(bridgeSelected)
            refreshStatusPanel(prefs)
        }

        binding.btnDiscoverBridge.setOnClickListener {
            if (isDiscovering) return@setOnClickListener
            discoverBridge()
        }

        binding.etPairConfig.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                _binding?.layoutInitConfirm?.visibility = View.GONE
            }
        })

        binding.btnCreatePat.setOnClickListener {
            val uri = Uri.parse(
                "https://github.com/settings/personal-access-tokens/new?name=LockSchedule&contents=write&expires_in=90"
            )
            runCatching { startActivity(Intent(Intent.ACTION_VIEW, uri)) }
        }

        binding.btnDisconnectSync.setOnClickListener {
            prefs.syncEnabled = false
            prefs.syncEtag = ""
            prefs.syncEtagScope = ""
            prefs.syncSpaceId = ""
            prefs.syncBridgeHost = ""
            prefs.lastSyncError = ""
            prefs.clearOversizedState()
            TokenStore.clearToken(ctx)
            SyncScheduler.cancelAll(ctx)
            binding.layoutInitConfirm.visibility = View.GONE
            binding.layoutOversizedWarning.visibility = View.GONE
            onSyncCompleted(getString(R.string.sync_disconnected))
            dismiss()
        }

        binding.btnConfirmInitRemote.setOnClickListener {
            if (isSyncing) return@setOnClickListener
            if (!saveGithubInputsToPrefs(prefs)) return@setOnClickListener
            runSync(prefs, allowInitializeRemote = true)
        }

        binding.btnExportOversized.setOnClickListener {
            if (isExporting) return@setOnClickListener
            val info = currentOversizedInfo(prefs) ?: return@setOnClickListener
            if (!info.hasRemoteBlob) return@setOnClickListener
            pendingExportInfo = info
            exportLauncher.launch("lockschedule-backup-${info.sha.take(8)}.jsonl")
        }

        binding.btnCopyArchiveGuide.setOnClickListener {
            val info = currentOversizedInfo(prefs) ?: return@setOnClickListener
            val guide = SyncProtocol.formatOversizedArchiveGuide(
                repo = info.repo,
                branch = info.branch,
                path = info.path,
                sha = info.sha,
                sizeBytes = info.size,
                reason = info.reason
            )
            val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("lockschedule_archive_guide", guide))
            binding.tvOversizedExportStatus.visibility = View.VISIBLE
            binding.tvOversizedExportStatus.text = "已复制保留原件归档指引（不含 Token 或日程内容）"
            binding.tvOversizedExportStatus.setTextColor(ContextCompat.getColor(ctx, R.color.accent))
        }

        binding.btnSaveSync.setOnClickListener {
            if (isSyncing) return@setOnClickListener
            if (binding.chipModeBridge.isChecked) {
                handleSaveBridge(prefs)
            } else {
                if (!saveGithubInputsToPrefs(prefs)) return@setOnClickListener
                binding.layoutInitConfirm.visibility = View.GONE
                runSync(prefs, allowInitializeRemote = false)
            }
        }
    }

    private fun updateModePanels(isBridge: Boolean) {
        binding.layoutBridgeConfig.visibility = if (isBridge) View.VISIBLE else View.GONE
        binding.layoutGithubConfig.visibility = if (isBridge) View.GONE else View.VISIBLE
    }

    private fun discoverBridge() {
        val ctx = requireContext()
        isDiscovering = true
        binding.btnDiscoverBridge.isEnabled = false
        binding.tvDiscoverResult.setText(R.string.sync_bridge_discovering)
        binding.tvDiscoverResult.setTextColor(ContextCompat.getColor(ctx, R.color.text_secondary))

        bgExecutor.execute {
            val found = LocalBridgeClient.discoverOnLan(timeoutMs = 1_600)
            mainHandler.post {
                isDiscovering = false
                if (_binding == null || !isAdded) return@post
                binding.btnDiscoverBridge.isEnabled = true
                if (found.isEmpty()) {
                    binding.tvDiscoverResult.setText(R.string.sync_bridge_not_found)
                    binding.tvDiscoverResult.setTextColor(ContextCompat.getColor(requireContext(), R.color.text_secondary))
                } else {
                    val best = found.firstOrNull { it.pairingOpen } ?: found.first()
                    binding.etBridgeUrl.setText(best.url)
                    binding.tvDiscoverResult.text = getString(R.string.sync_bridge_found, best.host)
                    binding.tvDiscoverResult.setTextColor(ContextCompat.getColor(requireContext(), R.color.done_green))
                }
            }
        }
    }

    private fun handleSaveBridge(prefs: PrefsStore) {
        val ctx = requireContext()
        val rawUrl = binding.etBridgeUrl.text?.toString()?.trim().orEmpty()
        val validUrl = LocalBridgeClient.validateBridgeUrl(rawUrl).getOrElse { err ->
            showError(err.message ?: getString(R.string.sync_bridge_need_url))
            return
        }
        val code = binding.etBridgePairCode.text?.toString()?.trim().orEmpty()
        val alreadyPairedSameUrl = prefs.syncTransportMode == PrefsStore.SYNC_MODE_BRIDGE &&
            prefs.syncBridgeUrl == validUrl &&
            prefs.syncSpaceId.isNotBlank() &&
            TokenStore.hasToken(ctx)

        saveCommonPrefs(prefs)

        if (code.isNotEmpty() || !alreadyPairedSameUrl) {
            if (code.length != 6 || !code.all { it in '0'..'9' }) {
                showError(getString(R.string.sync_bridge_need_code))
                return
            }
            isSyncing = true
            binding.btnSaveSync.isEnabled = false
            binding.tvSyncStatusPanel.setText(R.string.sync_bridge_pairing)
            binding.tvSyncStatusPanel.setTextColor(ContextCompat.getColor(ctx, R.color.text_secondary))
            val deviceId = prefs.syncDeviceId
            val deviceName = "${Build.MANUFACTURER} ${Build.MODEL}".trim().ifBlank { "Android" }

            bgExecutor.execute {
                val pairResult = LocalBridgeClient.pair(validUrl, code, deviceId, deviceName)
                mainHandler.post {
                    if (_binding == null || !isAdded) return@post
                    pairResult.onSuccess { res ->
                        if (prefs.syncTransportMode != PrefsStore.SYNC_MODE_BRIDGE ||
                            prefs.syncBridgeUrl != validUrl ||
                            prefs.syncSpaceId != res.spaceId
                        ) {
                            prefs.resetPairingStateForScopeChange()
                        }
                        prefs.syncTransportMode = PrefsStore.SYNC_MODE_BRIDGE
                        prefs.syncBridgeUrl = validUrl
                        prefs.syncBridgeHost = res.serverName
                        prefs.syncSpaceId = res.spaceId
                        prefs.syncEnabled = true
                        TokenStore.saveToken(requireContext(), res.token)
                        binding.etBridgePairCode.setText("")
                        SyncScheduler.updatePeriodicSchedule(requireContext())
                        runSync(prefs, allowInitializeRemote = false)
                    }.onFailure { err ->
                        isSyncing = false
                        binding.btnSaveSync.isEnabled = true
                        showError(err.message ?: "配对失败")
                    }
                }
            }
        } else {
            prefs.syncTransportMode = PrefsStore.SYNC_MODE_BRIDGE
            prefs.syncBridgeUrl = validUrl
            prefs.syncEnabled = true
            SyncScheduler.updatePeriodicSchedule(ctx)
            runSync(prefs, allowInitializeRemote = false)
        }
    }

    private fun saveGithubInputsToPrefs(prefs: PrefsStore): Boolean {
        val ctx = requireContext()
        val rawCfg = binding.etPairConfig.text?.toString()?.trim().orEmpty()
        val rawToken = binding.etSyncToken.text?.toString()?.trim().orEmpty()

        if (rawCfg.startsWith("LS2:")) {
            val parsed = SyncEngine.parsePairingConfig(rawCfg)
            if (parsed.isFailure) {
                showError(parsed.exceptionOrNull()?.message ?: getString(R.string.sync_need_config))
                return false
            }
            val cfg = parsed.getOrThrow()
            if (prefs.syncTransportMode != PrefsStore.SYNC_MODE_GITHUB ||
                cfg.repo != prefs.syncRepo || cfg.branch != prefs.syncBranch || cfg.path != prefs.syncPath
            ) {
                prefs.resetPairingStateForScopeChange()
                binding.layoutInitConfirm.visibility = View.GONE
                binding.layoutOversizedWarning.visibility = View.GONE
            }
            prefs.syncRepo = cfg.repo
            prefs.syncBranch = cfg.branch
            prefs.syncPath = cfg.path
        } else if (rawCfg.isNotEmpty() && rawCfg != encodeDisplayHint(prefs) && rawCfg != legacyDisplayHint(prefs)) {
            showError(getString(R.string.sync_need_config))
            return false
        } else if (prefs.syncRepo.isBlank()) {
            showError(getString(R.string.sync_need_config))
            return false
        }

        if (rawToken.isNotEmpty()) {
            TokenStore.saveToken(ctx, rawToken)
        } else if (!TokenStore.hasToken(ctx) || prefs.syncTransportMode != PrefsStore.SYNC_MODE_GITHUB) {
            showError(getString(R.string.sync_need_token))
            return false
        }

        saveCommonPrefs(prefs)
        prefs.syncTransportMode = PrefsStore.SYNC_MODE_GITHUB
        prefs.syncEnabled = true
        SyncScheduler.updatePeriodicSchedule(ctx)
        return true
    }

    private fun saveCommonPrefs(prefs: PrefsStore) {
        prefs.syncTasksEnabled = binding.switchSyncTasks.isChecked
        prefs.syncNotesEnabled = binding.switchSyncNotes.isChecked
        prefs.syncAgentSummaryEnabled = binding.switchSyncSummary.isChecked
        prefs.syncIntervalMinutes = when {
            binding.chipFreqManual.isChecked -> 0
            binding.chipFreqOpen.isChecked -> -1
            binding.chipFreq15.isChecked -> 15
            binding.chipFreq60.isChecked -> 60
            else -> 30
        }
    }

    private fun showError(message: String) {
        val ctx = context ?: return
        binding.tvSyncStatusPanel.text = message
        binding.tvSyncStatusPanel.setTextColor(ContextCompat.getColor(ctx, R.color.danger))
    }

    private fun runSync(prefs: PrefsStore, allowInitializeRemote: Boolean) {
        val ctx = requireContext()
        isSyncing = true
        binding.btnSaveSync.isEnabled = false
        binding.btnConfirmInitRemote.isEnabled = false
        binding.tvSyncStatusPanel.setText(R.string.sync_running)
        binding.tvSyncStatusPanel.setTextColor(ContextCompat.getColor(ctx, R.color.text_secondary))

        SyncEngine.syncAsync(ctx, allowInitializeRemote = allowInitializeRemote) { res ->
            isSyncing = false
            if (_binding == null || !isAdded) return@syncAsync
            binding.btnSaveSync.isEnabled = true
            binding.btnConfirmInitRemote.isEnabled = true
            if (res.success) {
                binding.layoutInitConfirm.visibility = View.GONE
                binding.layoutOversizedWarning.visibility = View.GONE
                val msg = if (res.pulledCount == 0 && res.pushedCount == 0) {
                    res.message.ifBlank { getString(R.string.sync_done_up_to_date) }
                } else {
                    getString(R.string.sync_done_summary, res.pulledCount, res.pushedCount)
                }
                onSyncCompleted(msg)
                dismiss()
            } else {
                refreshStatusPanel(prefs)
                refreshOversizedCard(prefs)
                when (res.status) {
                    SyncStatus.NEEDS_INIT -> {
                        binding.layoutInitConfirm.visibility = View.VISIBLE
                        binding.tvInitConfirmBody.text =
                            "目标仓库 ${prefs.syncRepo}（分支 ${prefs.syncBranch}，路径 ${prefs.syncPath}）返回 404。\n" +
                                "请先确认仓库、分支、路径与 Token 权限无误；仅在首次创建时点击下方按钮初始化，不会覆盖已有文件。"
                    }
                    else -> {
                        binding.layoutInitConfirm.visibility = View.GONE
                    }
                }
                binding.tvSyncStatusPanel.text = getString(R.string.sync_failed, res.message)
                binding.tvSyncStatusPanel.setTextColor(ContextCompat.getColor(ctx, R.color.danger))
            }
        }
    }

    private fun startExport(info: OversizedInfo, uri: Uri) {
        val ctx = context ?: return
        if (_binding != null) {
            isExporting = true
            binding.btnExportOversized.isEnabled = false
            binding.tvOversizedExportStatus.visibility = View.VISIBLE
            binding.tvOversizedExportStatus.text = "正在按 Blob SHA ${info.sha.take(8)}… 只读拉取并校验 SHA-1…"
            binding.tvOversizedExportStatus.setTextColor(ContextCompat.getColor(ctx, R.color.text_secondary))
        }
        SyncEngine.exportOversizedBlobAsync(ctx, info, uri) { res ->
            isExporting = false
            if (_binding == null || !isAdded) return@exportOversizedBlobAsync
            binding.btnExportOversized.isEnabled = true
            binding.tvOversizedExportStatus.visibility = View.VISIBLE
            binding.tvOversizedExportStatus.text = res.message
            binding.tvOversizedExportStatus.setTextColor(
                ContextCompat.getColor(
                    requireContext(),
                    when {
                        res.success && res.utf8Valid -> R.color.done_green
                        else -> R.color.danger
                    }
                )
            )
        }
    }

    private fun currentOversizedInfo(prefs: PrefsStore): OversizedInfo? {
        if (prefs.syncTransportMode != PrefsStore.SYNC_MODE_GITHUB) return null
        if (prefs.syncOversizedScope.isBlank() || prefs.syncOversizedScope != prefs.currentSyncScope()) {
            return null
        }
        if (prefs.syncOversizedReason.isBlank()) return null
        return OversizedInfo(
            repo = prefs.syncRepo,
            branch = prefs.syncBranch,
            path = prefs.syncPath,
            sha = prefs.syncOversizedSha,
            size = prefs.syncOversizedSize,
            reason = prefs.syncOversizedReason,
            detectedAt = prefs.syncOversizedDetectedAt
        )
    }

    private fun refreshOversizedCard(prefs: PrefsStore) {
        val info = currentOversizedInfo(prefs)
        if (info == null) {
            binding.layoutOversizedWarning.visibility = View.GONE
            return
        }
        binding.layoutOversizedWarning.visibility = View.VISIBLE
        binding.tvOversizedTitle.text = if (info.reason == SyncProtocol.REASON_APPEND_WOULD_EXCEED) {
            "追加后将超过 1 MiB（已禁止写入）"
        } else {
            "远端文件超过 1 MiB（只读保护，已禁写）"
        }
        val shaSummary = if (info.hasRemoteBlob) info.sha else "暂无（远端尚未创建）"
        binding.tvOversizedMeta.text =
            "原件大小：${SyncProtocol.formatSizeBytes(info.size)}\nBlob SHA：$shaSummary"
        binding.tvOversizedGuide.text =
            "保留原件归档指引：\n" +
                "1. 先点「导出完整旧原文」按同一 Blob SHA 只读保存并校验 SHA-1。\n" +
                "2. 在仓库中完整保留原件并归档（如另存为 sync/archive/head-YYYYMMDD.jsonl），切勿清空或覆盖原件。\n" +
                "3. 确认备份无误后再新建同步路径重新配对；本地待上传队列已保留。"
        binding.btnExportOversized.isEnabled = info.hasRemoteBlob && !isExporting
    }

    private fun refreshStatusPanel(prefs: PrefsStore) {
        val ctx = requireContext()
        val pending = ScheduleDbHelper.getInstance(ctx).getPendingOutboxCount()
        val lines = mutableListOf<String>()
        if (prefs.isSyncConfigured(ctx)) {
            val timeText = if (prefs.lastSyncAt > 0L) {
                Instant.ofEpochMilli(prefs.lastSyncAt)
                    .atZone(ZoneId.systemDefault())
                    .format(DateTimeFormatter.ofPattern("MM-dd HH:mm"))
            } else {
                "尚未同步"
            }
            if (prefs.syncTransportMode == PrefsStore.SYNC_MODE_BRIDGE) {
                val hostLabel = prefs.syncBridgeHost.ifBlank { prefs.syncBridgeUrl }
                lines.add("电脑直连：$hostLabel (${prefs.syncBridgeUrl})")
            } else {
                lines.add("GitHub：${prefs.syncRepo} (${prefs.syncBranch}:${prefs.syncPath})")
            }
            lines.add("上次同步：$timeText  ·  待上传：$pending 条")
            if (prefs.lastSyncError.isNotBlank()) {
                lines.add("最近状态：${prefs.lastSyncError}")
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
        return "${prefs.syncRepo} (${prefs.syncBranch}:${prefs.syncPath})"
    }

    private fun legacyDisplayHint(prefs: PrefsStore): String {
        return "${prefs.syncRepo} (${prefs.syncPath})"
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }

    override fun onDestroy() {
        super.onDestroy()
        bgExecutor.shutdownNow()
    }

    companion object {
        private const val STATE_EXPORT_REPO = "state_export_repo"
        private const val STATE_EXPORT_BRANCH = "state_export_branch"
        private const val STATE_EXPORT_PATH = "state_export_path"
        private const val STATE_EXPORT_SHA = "state_export_sha"
        private const val STATE_EXPORT_SIZE = "state_export_size"
        private const val STATE_EXPORT_REASON = "state_export_reason"
        private const val STATE_EXPORT_DETECTED_AT = "state_export_detected_at"
    }
}
