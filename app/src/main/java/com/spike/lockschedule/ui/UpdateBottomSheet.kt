package com.spike.lockschedule.ui

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.spike.lockschedule.R
import com.spike.lockschedule.data.PrefsStore
import com.spike.lockschedule.databinding.DialogUpdateBinding
import com.spike.lockschedule.update.ReleaseInfo
import com.spike.lockschedule.update.UpdateManager
import java.io.File

class UpdateBottomSheet(
    private val info: ReleaseInfo,
    private val onReadyToInstall: (File) -> Unit
) : BottomSheetDialogFragment() {

    private var _binding: DialogUpdateBinding? = null
    private val binding get() = _binding!!
    private var isDownloading = false

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = DialogUpdateBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        binding.tvUpdateTitle.text = getString(R.string.update_found_title, info.versionName)
        val sizeText = UpdateManager.formatBytes(info.sizeBytes)
        if (sizeText.isNotEmpty()) {
            binding.tvUpdateSize.visibility = View.VISIBLE
            binding.tvUpdateSize.text = sizeText
        } else {
            binding.tvUpdateSize.visibility = View.GONE
        }

        binding.tvUpdateNotes.text = formatConciseNotes(
            info.notes.ifBlank { getString(R.string.update_default_notes) }
        )

        val maxNotesPx = (160f * resources.displayMetrics.density).toInt()
        binding.tvUpdateNotes.addOnLayoutChangeListener(object : View.OnLayoutChangeListener {
            override fun onLayoutChange(
                v: View, left: Int, top: Int, right: Int, bottom: Int,
                oldLeft: Int, oldTop: Int, oldRight: Int, oldBottom: Int
            ) {
                binding.tvUpdateNotes.removeOnLayoutChangeListener(this)
                val b = _binding ?: return
                val lp = b.scrollUpdateNotes.layoutParams ?: return
                val targetH = if (bottom - top > maxNotesPx) maxNotesPx else LinearLayout.LayoutParams.WRAP_CONTENT
                if (lp.height != targetH) {
                    lp.height = targetH
                    b.scrollUpdateNotes.layoutParams = lp
                }
            }
        })

        binding.btnIgnoreUpdate.setOnClickListener {
            PrefsStore(requireContext()).ignoredVersionCode = info.versionCode
            dismiss()
        }

        binding.btnStartUpdate.setOnClickListener {
            if (isDownloading) return@setOnClickListener
            startDownload()
        }
    }

    override fun onStart() {
        super.onStart()
        val sheet = (dialog as? BottomSheetDialog)
            ?.findViewById<View>(com.google.android.material.R.id.design_bottom_sheet)
            ?: return
        val behavior = BottomSheetBehavior.from(sheet)
        behavior.skipCollapsed = true
        behavior.state = BottomSheetBehavior.STATE_EXPANDED
    }

    private fun formatConciseNotes(raw: String): String {
        val sectionHeaders = setOf("added", "changed", "fixed", "removed", "deprecated", "security")
        val lines = raw.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") && it.lowercase() !in sectionHeaders }
            .map { line ->
                val stripped = line.removePrefix("- ").removePrefix("* ").removePrefix("• ").trim()
                    .replace("**", "")
                    .replace("`", "")
                val short = if (stripped.length > 52) stripped.take(51).trimEnd('，', '；', '。', '、', '：', ' ') + "…" else stripped
                "• $short"
            }
            .toList()
        if (lines.isEmpty()) return raw.replace("**", "").replace("`", "").take(180)
        val shown = lines.take(5)
        val joined = shown.joinToString("\n")
        return if (lines.size > 5 || joined.length > 220) {
            shown.joinToString("\n").take(215).trimEnd() + "\n…（完整日志见 GitHub Release）"
        } else {
            joined
        }
    }

    private fun startDownload() {
        isDownloading = true
        isCancelable = false
        binding.btnStartUpdate.isEnabled = false
        binding.btnStartUpdate.setText(R.string.update_downloading)
        binding.btnIgnoreUpdate.visibility = View.GONE
        binding.layoutDownloadProgress.visibility = View.VISIBLE
        binding.pbDownload.progress = 0
        binding.tvDownloadStatus.setText(R.string.update_connecting)

        UpdateManager.downloadAndVerifyApk(
            context = requireContext(),
            info = info,
            onProgress = { pct, downloaded, total ->
                if (_binding == null) return@downloadAndVerifyApk
                binding.pbDownload.progress = pct
                val d = UpdateManager.formatBytes(downloaded)
                val t = UpdateManager.formatBytes(total)
                binding.tvDownloadStatus.text = if (t.isNotEmpty()) {
                    "$pct%  ($d / $t)"
                } else {
                    "$pct%  ($d)"
                }
            },
            onResult = { result ->
                isDownloading = false
                isCancelable = true
                if (_binding == null) return@downloadAndVerifyApk

                result.onSuccess { apkFile ->
                    binding.tvDownloadStatus.setText(R.string.update_ready_install)
                    onReadyToInstall(apkFile)
                    dismiss()
                }.onFailure { err ->
                    binding.btnStartUpdate.isEnabled = true
                    binding.btnStartUpdate.setText(R.string.update_retry)
                    binding.btnIgnoreUpdate.visibility = View.VISIBLE
                    binding.tvDownloadStatus.text = getString(
                        R.string.update_failed_msg,
                        err.message ?: "网络异常"
                    )
                }
            }
        )
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }
}
