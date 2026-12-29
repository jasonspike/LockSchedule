package com.spike.lockschedule.ui

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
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

        binding.tvUpdateNotes.text = info.notes.ifBlank { getString(R.string.update_default_notes) }

        binding.btnIgnoreUpdate.setOnClickListener {
            PrefsStore(requireContext()).ignoredVersionCode = info.versionCode
            dismiss()
        }

        binding.btnStartUpdate.setOnClickListener {
            if (isDownloading) return@setOnClickListener
            startDownload()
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
