package com.spike.lockschedule.ui

import android.app.TimePickerDialog
import android.content.Context
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.spike.lockschedule.R
import com.spike.lockschedule.data.LocalTask
import com.spike.lockschedule.databinding.DialogAddTaskBinding
import java.time.LocalDate
import java.time.LocalTime
import java.util.Locale

class TaskBottomSheet(
    private val editingTask: LocalTask? = null,
    private val targetDate: LocalDate = LocalDate.now(),
    private val onSave: (title: String, timeLabel: String, isDaily: Boolean, existingId: Long?) -> Unit,
    private val onDelete: ((Long) -> Unit)? = null,
    private val onPostponeTomorrow: ((Long) -> Unit)? = null
) : BottomSheetDialogFragment() {

    private var _binding: DialogAddTaskBinding? = null
    private val binding get() = _binding!!
    private var selectedTime: String = ""
    private var isSubmitting = false

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = DialogAddTaskBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        val today = LocalDate.now()
        binding.chipRepeatOnce.text = if (targetDate == today) {
            getString(R.string.repeat_once)
        } else {
            getString(R.string.repeat_only_date, targetDate.monthValue, targetDate.dayOfMonth)
        }

        val task = editingTask
        if (task != null) {
            binding.tvSheetTitle.setText(R.string.edit_task_title)
            binding.etTitle.setText(task.title)
            binding.etTitle.setSelection(task.title.length)
            selectedTime = task.timeLabel
            if (task.isDaily) {
                binding.chipRepeatDaily.isChecked = true
                binding.btnPostpone.visibility = View.GONE
            } else {
                binding.chipRepeatOnce.isChecked = true
                binding.btnPostpone.visibility = View.VISIBLE
                binding.btnPostpone.setOnClickListener {
                    onPostponeTomorrow?.invoke(task.id)
                    dismiss()
                }
            }
            binding.btnDelete.visibility = View.VISIBLE
            binding.btnDelete.setOnClickListener {
                onDelete?.invoke(task.id)
                dismiss()
            }
        } else {
            binding.tvSheetTitle.setText(R.string.add_task_title)
            binding.chipRepeatOnce.isChecked = true
            binding.btnDelete.visibility = View.GONE
            binding.btnPostpone.visibility = View.GONE
            binding.etTitle.post {
                if (_binding == null) return@post
                binding.etTitle.requestFocus()
                val imm = requireContext().getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
                imm?.showSoftInput(binding.etTitle, InputMethodManager.SHOW_IMPLICIT)
            }
        }

        updateTimeChip()

        binding.chipPickTime.setOnClickListener {
            val parts = selectedTime.split(":")
            val now = LocalTime.now()
            val initHour = parts.getOrNull(0)?.toIntOrNull() ?: now.hour
            val initMinute = parts.getOrNull(1)?.toIntOrNull() ?: (now.minute / 5 * 5)
            TimePickerDialog(
                requireContext(),
                { _, hour, minute ->
                    selectedTime = String.format(Locale.US, "%02d:%02d", hour, minute)
                    updateTimeChip()
                },
                initHour,
                initMinute,
                true
            ).show()
        }

        binding.btnClearTime.setOnClickListener {
            selectedTime = ""
            updateTimeChip()
        }

        binding.chipPreset09.setOnClickListener {
            selectedTime = "09:00"
            updateTimeChip()
        }
        binding.chipPreset14.setOnClickListener {
            selectedTime = "14:00"
            updateTimeChip()
        }
        binding.chipPreset20.setOnClickListener {
            selectedTime = "20:00"
            updateTimeChip()
        }

        binding.etTitle.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                submit()
                true
            } else {
                false
            }
        }

        binding.btnSave.setOnClickListener { submit() }
    }

    private fun submit() {
        if (isSubmitting) return
        val title = binding.etTitle.text?.toString()?.trim().orEmpty()
        if (title.isEmpty()) {
            binding.tilTitle.error = getString(R.string.error_empty_title)
            return
        }
        isSubmitting = true
        binding.tilTitle.error = null
        val isDaily = binding.chipRepeatDaily.isChecked
        onSave(title, selectedTime, isDaily, editingTask?.id)
        dismiss()
    }

    private fun updateTimeChip() {
        if (selectedTime.isEmpty()) {
            binding.chipPickTime.setText(R.string.pick_time_optional)
            binding.btnClearTime.visibility = View.GONE
        } else {
            binding.chipPickTime.text = selectedTime
            binding.btnClearTime.visibility = View.VISIBLE
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }
}
