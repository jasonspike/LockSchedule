package com.spike.lockschedule.ui

import android.annotation.SuppressLint
import android.graphics.Paint
import android.view.HapticFeedbackConstants
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.animation.OvershootInterpolator
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.RecyclerView
import com.spike.lockschedule.R
import com.spike.lockschedule.data.ScheduleListRow
import com.spike.lockschedule.data.TodayItem
import com.spike.lockschedule.databinding.ItemCompletedHeaderBinding
import com.spike.lockschedule.databinding.ItemDiaryCardBinding
import com.spike.lockschedule.databinding.ItemScheduleBinding
import java.util.Collections

class TaskAdapter(
    private val onToggle: (TodayItem) -> Unit,
    private val onItemClick: (TodayItem) -> Unit,
    private val onToggleCompletedSection: () -> Unit,
    private val onDiaryClick: (ScheduleListRow.DiaryCardRow) -> Unit,
    private val onStartDrag: (RecyclerView.ViewHolder) -> Unit
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

    private val rows = mutableListOf<ScheduleListRow>()
    private var isDragging = false
    private var pendingRows: List<ScheduleListRow>? = null

    val currentList: List<ScheduleListRow>
        get() = rows

    override fun getItemCount(): Int = rows.size

    fun getItemAt(position: Int): ScheduleListRow? = rows.getOrNull(position)

    fun submitList(newRows: List<ScheduleListRow>) {
        if (isDragging) {
            pendingRows = newRows
            return
        }
        val oldCopy = rows.toList()
        val diffResult = DiffUtil.calculateDiff(object : DiffUtil.Callback() {
            override fun getOldListSize(): Int = oldCopy.size
            override fun getNewListSize(): Int = newRows.size

            override fun areItemsTheSame(oldItemPosition: Int, newItemPosition: Int): Boolean {
                return oldCopy[oldItemPosition].rowId == newRows[newItemPosition].rowId
            }

            override fun areContentsTheSame(oldItemPosition: Int, newItemPosition: Int): Boolean {
                return oldCopy[oldItemPosition] == newRows[newItemPosition]
            }

            override fun getChangePayload(oldItemPosition: Int, newItemPosition: Int): Any? {
                val o = oldCopy[oldItemPosition]
                val n = newRows[newItemPosition]
                if (o is ScheduleListRow.TaskRow && n is ScheduleListRow.TaskRow) {
                    val oi = o.item
                    val ni = n.item
                    if (oi.isCompleted != ni.isCompleted &&
                        oi.title == ni.title &&
                        oi.timeLabel == ni.timeLabel &&
                        oi.isDaily == ni.isDaily &&
                        oi.isFromCalendar == ni.isFromCalendar &&
                        oi.isHistoricalArchive == ni.isHistoricalArchive
                    ) {
                        return PAYLOAD_COMPLETION
                    }
                }
                return null
            }
        })
        rows.clear()
        rows.addAll(newRows)
        diffResult.dispatchUpdatesTo(this)
    }

    fun beginDrag() {
        isDragging = true
    }

    fun moveRow(fromPos: Int, toPos: Int): Boolean {
        if (fromPos !in rows.indices || toPos !in rows.indices || fromPos == toPos) return false
        val moved = rows.removeAt(fromPos)
        rows.add(toPos, moved)
        notifyItemMoved(fromPos, toPos)
        return true
    }

    fun getCurrentActiveSectionKeys(): List<String> {
        val result = mutableListOf<String>()
        for (row in rows) {
            if (row is ScheduleListRow.CompletedHeader || row is ScheduleListRow.DiaryCardRow) break
            if (row is ScheduleListRow.TaskRow) {
                result.add(row.item.key)
            }
        }
        return result
    }

    fun getCurrentActiveLocalSyncIds(): List<String> {
        val result = mutableListOf<String>()
        for (row in rows) {
            if (row is ScheduleListRow.CompletedHeader || row is ScheduleListRow.DiaryCardRow) break
            if (row is ScheduleListRow.TaskRow) {
                val syncId = row.item.syncId
                if (!row.item.isFromCalendar && !row.item.isHistoricalArchive && !syncId.isNullOrBlank()) {
                    result.add(syncId)
                }
            }
        }
        return result
    }

    fun endDrag() {
        isDragging = false
        val deferred = pendingRows
        pendingRows = null
        if (deferred != null) {
            submitList(deferred)
        }
    }

    fun isDraggableTaskRow(position: Int): Boolean {
        val row = rows.getOrNull(position) as? ScheduleListRow.TaskRow ?: return false
        val headerIdx = rows.indexOfFirst { it is ScheduleListRow.CompletedHeader }
        if (headerIdx != -1 && position >= headerIdx) return false
        val item = row.item
        return !item.isCompleted && !item.isFromCalendar && !item.isHistoricalArchive && !item.syncId.isNullOrBlank()
    }

    override fun getItemViewType(position: Int): Int {
        return when (rows[position]) {
            is ScheduleListRow.TaskRow -> TYPE_TASK
            is ScheduleListRow.CompletedHeader -> TYPE_COMPLETED_HEADER
            is ScheduleListRow.DiaryCardRow -> TYPE_DIARY_CARD
        }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return when (viewType) {
            TYPE_COMPLETED_HEADER -> HeaderViewHolder(ItemCompletedHeaderBinding.inflate(inflater, parent, false))
            TYPE_DIARY_CARD -> DiaryViewHolder(ItemDiaryCardBinding.inflate(inflater, parent, false))
            else -> TaskViewHolder(ItemScheduleBinding.inflate(inflater, parent, false))
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (val row = rows[position]) {
            is ScheduleListRow.TaskRow -> (holder as TaskViewHolder).bind(
                row.item,
                animateCheck = false,
                showDragHandle = isDraggableTaskRow(position)
            )
            is ScheduleListRow.CompletedHeader -> (holder as HeaderViewHolder).bind(row)
            is ScheduleListRow.DiaryCardRow -> (holder as DiaryViewHolder).bind(row)
        }
    }

    override fun onBindViewHolder(
        holder: RecyclerView.ViewHolder,
        position: Int,
        payloads: MutableList<Any>
    ) {
        if (payloads.isNotEmpty() && holder is TaskViewHolder && rows.getOrNull(position) is ScheduleListRow.TaskRow) {
            val item = (rows[position] as ScheduleListRow.TaskRow).item
            if (payloads.contains(PAYLOAD_COMPLETION)) {
                holder.applyCompletionStyle(item, animateCheck = true)
                holder.updateDragHandle(isDraggableTaskRow(position))
                return
            }
        }
        super.onBindViewHolder(holder, position, payloads)
    }

    inner class HeaderViewHolder(private val binding: ItemCompletedHeaderBinding) :
        RecyclerView.ViewHolder(binding.root) {

        fun bind(row: ScheduleListRow.CompletedHeader) {
            val ctx = binding.root.context
            binding.tvCompletedCount.text = ctx.getString(R.string.completed_section_title, row.count)
            binding.tvCompletedToggle.setText(
                if (row.expanded) R.string.completed_collapse else R.string.completed_expand
            )
            binding.ivCompletedChevron.rotation = if (row.expanded) 90f else 0f
            binding.root.setOnClickListener { onToggleCompletedSection() }
        }
    }

    inner class TaskViewHolder(private val binding: ItemScheduleBinding) :
        RecyclerView.ViewHolder(binding.root) {

        @SuppressLint("ClickableViewAccessibility")
        fun bind(item: TodayItem, animateCheck: Boolean, showDragHandle: Boolean) {
            val ctx = binding.root.context
            binding.flCheckHit.jumpDrawablesToCurrentState()
            binding.cardRoot.jumpDrawablesToCurrentState()

            binding.tvTitle.text = item.title
            applyCompletionStyle(item, animateCheck = animateCheck)

            val metaParts = mutableListOf<String>()
            if (item.timeLabel.isNotEmpty()) metaParts.add(item.timeLabel)
            when {
                item.isFromCalendar -> metaParts.add(ctx.getString(R.string.tag_calendar))
                item.isHistoricalArchive -> metaParts.add(ctx.getString(R.string.tag_archived))
                item.isDaily -> metaParts.add(ctx.getString(R.string.tag_daily))
            }

            if (metaParts.isNotEmpty()) {
                binding.tvMeta.visibility = View.VISIBLE
                binding.tvMeta.text = metaParts.joinToString(" · ")
            } else {
                binding.tvMeta.visibility = View.GONE
                binding.tvMeta.text = ""
            }

            updateDragHandle(showDragHandle)

            binding.flCheckHit.setOnClickListener { view ->
                view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                onToggle(item)
            }
            binding.root.setOnClickListener { onItemClick(item) }
        }

        @SuppressLint("ClickableViewAccessibility")
        fun updateDragHandle(showDragHandle: Boolean) {
            if (showDragHandle) {
                binding.ivDragHandle.visibility = View.VISIBLE
                binding.ivDragHandle.setOnTouchListener { _, event ->
                    if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                        onStartDrag(this)
                    }
                    false
                }
            } else {
                binding.ivDragHandle.visibility = View.GONE
                binding.ivDragHandle.setOnTouchListener(null)
            }
        }

        fun applyCompletionStyle(item: TodayItem, animateCheck: Boolean) {
            val ctx = binding.root.context
            binding.ivCheck.setImageResource(
                if (item.isCompleted) R.drawable.ic_check_circle_filled else R.drawable.ic_circle_outline
            )
            if (animateCheck) {
                binding.ivCheck.animate().cancel()
                binding.ivCheck.scaleX = 0.80f
                binding.ivCheck.scaleY = 0.80f
                binding.ivCheck.animate()
                    .scaleX(1f)
                    .scaleY(1f)
                    .setDuration(210L)
                    .setInterpolator(OvershootInterpolator(2.2f))
                    .start()
            } else {
                binding.ivCheck.animate().cancel()
                binding.ivCheck.scaleX = 1f
                binding.ivCheck.scaleY = 1f
            }

            if (item.isCompleted) {
                binding.tvTitle.paintFlags = binding.tvTitle.paintFlags or Paint.STRIKE_THRU_TEXT_FLAG
                binding.tvTitle.setTextColor(ContextCompat.getColor(ctx, R.color.text_completed))
                binding.tvMeta.setTextColor(ContextCompat.getColor(ctx, R.color.text_completed))
                binding.cardRoot.animate().cancel()
                if (animateCheck) {
                    binding.cardRoot.animate().alpha(0.68f).setDuration(180L).start()
                } else {
                    binding.cardRoot.alpha = 0.68f
                }
            } else {
                binding.tvTitle.paintFlags = binding.tvTitle.paintFlags and Paint.STRIKE_THRU_TEXT_FLAG.inv()
                binding.tvTitle.setTextColor(ContextCompat.getColor(ctx, R.color.text_primary))
                binding.tvMeta.setTextColor(ContextCompat.getColor(ctx, R.color.text_secondary))
                binding.cardRoot.animate().cancel()
                if (animateCheck) {
                    binding.cardRoot.animate().alpha(1f).setDuration(180L).start()
                } else {
                    binding.cardRoot.alpha = 1f
                }
            }
        }
    }

    inner class DiaryViewHolder(private val binding: ItemDiaryCardBinding) :
        RecyclerView.ViewHolder(binding.root) {

        fun bind(row: ScheduleListRow.DiaryCardRow) {
            val ctx = binding.root.context
            binding.tvDiaryCardTitle.setText(
                when {
                    row.isToday -> R.string.diary_title_today
                    row.isFuture -> R.string.diary_title_future
                    else -> R.string.diary_title_other
                }
            )
            if (row.note.userNote.isNotBlank()) {
                binding.tvDiaryPreview.text = row.note.userNote
                binding.tvDiaryPreview.setTextColor(ContextCompat.getColor(ctx, R.color.text_primary))
            } else {
                binding.tvDiaryPreview.setText(
                    if (row.isFuture) R.string.diary_placeholder_future else R.string.diary_placeholder
                )
                binding.tvDiaryPreview.setTextColor(ContextCompat.getColor(ctx, R.color.text_secondary))
            }

            if (row.note.agentSummary.isNotBlank()) {
                binding.layoutAgentPreview.visibility = View.VISIBLE
                val name = row.note.agentName.ifBlank { "Agent" }
                binding.tvAgentLabel.text = "✦ ${ctx.getString(R.string.diary_agent_title)} · $name"
                binding.tvAgentPreview.text = row.note.agentSummary
            } else {
                binding.layoutAgentPreview.visibility = View.GONE
            }

            binding.cardDiary.setOnClickListener { onDiaryClick(row) }
        }
    }

    companion object {
        private const val TYPE_TASK = 0
        private const val TYPE_COMPLETED_HEADER = 1
        private const val TYPE_DIARY_CARD = 2
        private const val PAYLOAD_COMPLETION = "completion"
    }
}
