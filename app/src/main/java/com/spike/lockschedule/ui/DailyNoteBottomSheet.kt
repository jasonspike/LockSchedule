package com.spike.lockschedule.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.spike.lockschedule.R
import com.spike.lockschedule.data.DailyNote
import com.spike.lockschedule.databinding.DialogDailyNoteBinding
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter

class DailyNoteBottomSheet(
    private val date: LocalDate,
    private val initialNote: DailyNote,
    private val onSaveNote: (String) -> Unit,
    private val onMessage: (Int) -> Unit
) : BottomSheetDialogFragment() {

    private var _binding: DialogDailyNoteBinding? = null
    private val binding get() = _binding!!
    private val handler = Handler(Looper.getMainLooper())
    private var lastSavedText: String = initialNote.userNote
    private var pendingSave: Runnable? = null

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = DialogDailyNoteBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        val today = LocalDate.now()
        val label = when {
            date == today -> getString(R.string.diary_title_today)
            date.isAfter(today) -> getString(R.string.diary_title_future)
            else -> getString(R.string.diary_title_other)
        }
        binding.tvDiarySheetTitle.text = "${date.monthValue}月${date.dayOfMonth}日 · $label"
        binding.etUserNote.setText(initialNote.userNote)
        binding.etUserNote.setSelection(initialNote.userNote.length)
        updateCharCount(initialNote.userNote.length)
        binding.tvSaveStatus.setText(R.string.diary_saved)

        binding.etUserNote.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                val text = s?.toString().orEmpty()
                updateCharCount(text.length)
                binding.tvSaveStatus.setText(R.string.diary_saving)
                pendingSave?.let { handler.removeCallbacks(it) }
                val r = Runnable { persistIfChanged(text) }
                pendingSave = r
                handler.postDelayed(r, 600L)
            }
        })

        binding.btnSaveNote.setOnClickListener {
            flushNow()
            dismiss()
        }

        if (initialNote.agentSummary.isNotBlank()) {
            binding.layoutFullAgentSummary.visibility = View.VISIBLE
            val agentLabel = initialNote.agentName.ifBlank { "Agent" }
            val timeStr = if (initialNote.agentUpdatedAt > 0L) {
                Instant.ofEpochMilli(initialNote.agentUpdatedAt)
                    .atZone(ZoneId.systemDefault())
                    .format(DateTimeFormatter.ofPattern("MM-dd HH:mm"))
            } else {
                ""
            }
            binding.tvFullAgentHeader.text = if (timeStr.isNotEmpty()) {
                "✦ $agentLabel 复盘 · $timeStr"
            } else {
                "✦ $agentLabel 复盘"
            }
            binding.tvFullAgentSummary.text = initialNote.agentSummary
            binding.btnCopySummary.setOnClickListener {
                val cm = requireContext().getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("agent_summary", initialNote.agentSummary))
                onMessage(R.string.diary_summary_copied)
            }
        } else {
            binding.layoutFullAgentSummary.visibility = View.GONE
        }
    }

    private fun updateCharCount(len: Int) {
        binding.tvCharCount.text = getString(R.string.diary_char_count, len)
    }

    private fun persistIfChanged(text: String) {
        if (text != lastSavedText) {
            lastSavedText = text
            onSaveNote(text)
        }
        _binding?.tvSaveStatus?.setText(R.string.diary_saved)
    }

    private fun flushNow() {
        pendingSave?.let { handler.removeCallbacks(it) }
        pendingSave = null
        val text = _binding?.etUserNote?.text?.toString() ?: return
        persistIfChanged(text)
    }

    override fun onPause() {
        super.onPause()
        flushNow()
    }

    override fun onDestroyView() {
        pendingSave?.let { handler.removeCallbacks(it) }
        pendingSave = null
        super.onDestroyView()
        _binding = null
    }
}
