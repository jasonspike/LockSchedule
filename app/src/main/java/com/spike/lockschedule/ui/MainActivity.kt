package com.spike.lockschedule.ui

import android.Manifest
import android.animation.ObjectAnimator
import android.app.DatePickerDialog
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.view.animation.DecelerateInterpolator
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.recyclerview.widget.DefaultItemAnimator
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.recyclerview.widget.SimpleItemAnimator
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.BaseTransientBottomBar
import com.google.android.material.snackbar.Snackbar
import com.spike.lockschedule.BuildConfig
import com.spike.lockschedule.R
import com.spike.lockschedule.data.LocalTask
import com.spike.lockschedule.data.ScheduleDbHelper
import com.spike.lockschedule.data.ScheduleListRow
import com.spike.lockschedule.data.ScheduleRepository
import com.spike.lockschedule.data.TodayItem
import com.spike.lockschedule.databinding.ActivityMainBinding
import com.spike.lockschedule.lockscreen.LockDisplayCoordinator
import com.spike.lockschedule.notification.LockNotificationManager
import com.spike.lockschedule.notification.NotificationActionReceiver
import com.spike.lockschedule.receiver.MidnightResetReceiver
import com.spike.lockschedule.data.PrefsStore
import com.spike.lockschedule.sync.SyncEngine
import com.spike.lockschedule.sync.SyncScheduler
import com.spike.lockschedule.update.ReleaseInfo
import com.spike.lockschedule.update.UpdateManager
import java.io.File
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.temporal.ChronoUnit

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var repo: ScheduleRepository
    private lateinit var adapter: TaskAdapter
    private lateinit var itemTouchHelper: ItemTouchHelper
    private var didMoveDuringDrag = false
    private var draggingViewHolder: RecyclerView.ViewHolder? = null

    private var activeSectionKeys = arrayListOf<String>()
    private var completedSectionKeys = arrayListOf<String>()
    private var completedSectionExpanded = true
    private var hasSessionOrder = false
    private var leftAppInStop = false
    private var lastKnownToday: LocalDate = LocalDate.now()
    private var selectedDate: LocalDate = LocalDate.now()
    private var lastProgressAllDone: Boolean? = null

    private val archivedUndoBatch = mutableListOf<LocalTask>()
    private var hasCheckedUpdateThisSession = false
    private var lastAutoSyncAttemptAt = 0L
    private var isSyncRunning = false
    private var pendingInstallApkPath: String? = null

    private val dataChangedReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val nowToday = LocalDate.now()
            val dateChanged = nowToday != lastKnownToday
            if (dateChanged) {
                val wasViewingToday = selectedDate == lastKnownToday
                lastKnownToday = nowToday
                if (wasViewingToday) selectedDate = nowToday
                setupDateHeader()
                refreshUi(syncNotification = false, regroup = true)
            } else {
                refreshUi(syncNotification = false, regroup = false)
            }
        }
    }

    private val timeChangedReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val nowToday = LocalDate.now()
            if (nowToday != lastKnownToday) {
                val wasViewingToday = selectedDate == lastKnownToday
                lastKnownToday = nowToday
                if (wasViewingToday) selectedDate = nowToday
                setupDateHeader()
                MidnightResetReceiver.scheduleNextMidnight(this@MainActivity)
                refreshUi(syncNotification = true, regroup = true)
            }
        }
    }

    private val notifPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            LockDisplayCoordinator.sync(this, forceRepost = true, allowStartForeground = true)
            updateLockBanner()
            val msg = if (repo.prefs.lockCardEnabled) {
                getString(R.string.msg_notif_enabled)
            } else {
                "已开启通知权限（锁屏总开关仍为关闭）"
            }
            Snackbar.make(binding.root, msg, Snackbar.LENGTH_SHORT).show()
        } else {
            updateLockBanner()
            Snackbar.make(binding.root, R.string.msg_notif_denied, Snackbar.LENGTH_LONG)
                .setAction(R.string.action_go_settings) { openNotificationChannelSettings() }
                .show()
        }
    }

    private val calendarPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            repo.prefs.calendarSyncEnabled = true
            refreshUi(syncNotification = true, regroup = true)
            Snackbar.make(binding.root, R.string.msg_calendar_enabled, Snackbar.LENGTH_SHORT).show()
        } else {
            repo.prefs.calendarSyncEnabled = false
            Snackbar.make(binding.root, R.string.msg_calendar_denied, Snackbar.LENGTH_SHORT).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        repo = ScheduleRepository(this)
        LockNotificationManager.ensureChannel(this)
        MidnightResetReceiver.scheduleNextMidnight(this)
        LockDisplayCoordinator.sync(this, forceRepost = false, allowStartForeground = true)
        SyncScheduler.updatePeriodicSchedule(this)
        UpdateManager.cleanupOldApks(this)

        val nowToday = LocalDate.now()
        lastKnownToday = nowToday
        selectedDate = nowToday

        if (savedInstanceState != null) {
            activeSectionKeys = savedInstanceState.getStringArrayList(STATE_ACTIVE_KEYS) ?: arrayListOf()
            completedSectionKeys = savedInstanceState.getStringArrayList(STATE_COMPLETED_KEYS) ?: arrayListOf()
            completedSectionExpanded = savedInstanceState.getBoolean(STATE_COMPLETED_EXPANDED, true)
            val savedSelected = savedInstanceState.getString(STATE_SELECTED_DATE)
                ?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
            val savedToday = savedInstanceState.getString(STATE_LAST_TODAY)
                ?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
            if (savedToday != null && savedToday == nowToday && savedSelected != null) {
                selectedDate = savedSelected
                hasSessionOrder = true
            }
        }

        applyInsets()
        setupDateHeader()
        setupRecyclerView()
        setupActions()

        if (LockDisplayCoordinator.shouldRequestNotificationPermissionOnLaunch(
                masterEnabled = repo.prefs.lockCardEnabled,
                sdkInt = Build.VERSION.SDK_INT,
                tiramisuSdkInt = Build.VERSION_CODES.TIRAMISU,
                hasNotificationPermission = LockNotificationManager.hasNotificationPermission(this)
            )
        ) {
            notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }

        refreshUi(syncNotification = true, regroup = !hasSessionOrder)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putStringArrayList(STATE_ACTIVE_KEYS, activeSectionKeys)
        outState.putStringArrayList(STATE_COMPLETED_KEYS, completedSectionKeys)
        outState.putBoolean(STATE_COMPLETED_EXPANDED, completedSectionExpanded)
        outState.putString(STATE_SELECTED_DATE, selectedDate.toString())
        outState.putString(STATE_LAST_TODAY, lastKnownToday.toString())
    }

    override fun onStart() {
        super.onStart()
        ContextCompat.registerReceiver(
            this,
            dataChangedReceiver,
            IntentFilter(NotificationActionReceiver.ACTION_DATA_CHANGED),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        val timeFilter = IntentFilter().apply {
            addAction(Intent.ACTION_DATE_CHANGED)
            addAction(Intent.ACTION_TIME_CHANGED)
            addAction(Intent.ACTION_TIMEZONE_CHANGED)
        }
        ContextCompat.registerReceiver(
            this,
            timeChangedReceiver,
            timeFilter,
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
    }

    override fun onResume() {
        super.onResume()
        val nowToday = LocalDate.now()
        val dateChanged = nowToday != lastKnownToday
        if (dateChanged) {
            val wasViewingToday = selectedDate == lastKnownToday
            lastKnownToday = nowToday
            if (wasViewingToday) selectedDate = nowToday
            setupDateHeader()
            MidnightResetReceiver.scheduleNextMidnight(this)
        }
        val returningFromStop = leftAppInStop
        val shouldRegroup = !hasSessionOrder || returningFromStop || dateChanged
        leftAppInStop = false
        refreshUi(syncNotification = true, regroup = shouldRegroup)

        val pendingPath = pendingInstallApkPath
        if (pendingPath != null && UpdateManager.canInstallPackages(this)) {
            pendingInstallApkPath = null
            launchApkInstaller(File(pendingPath))
        } else {
            val nowMs = System.currentTimeMillis()
            if (repo.prefs.isSyncConfigured(this) &&
                repo.prefs.syncIntervalMinutes != 0 &&
                nowMs - lastAutoSyncAttemptAt >= 20_000L
            ) {
                lastAutoSyncAttemptAt = nowMs
                runSync(manual = false)
            }
            if (!hasCheckedUpdateThisSession && UpdateManager.shouldAutoCheck(repo.prefs)) {
                hasCheckedUpdateThisSession = true
                checkForUpdates(manual = false)
            }
        }
    }

    override fun onStop() {
        super.onStop()
        leftAppInStop = true
        runCatching { unregisterReceiver(dataChangedReceiver) }
        runCatching { unregisterReceiver(timeChangedReceiver) }
    }

    private fun applyInsets() {
        val baseTop = binding.rootContainer.paddingTop
        val baseBottom = binding.fabAdd.marginBottomCompat()
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            binding.rootContainer.setPadding(
                binding.rootContainer.paddingLeft,
                baseTop + bars.top,
                binding.rootContainer.paddingRight,
                binding.rootContainer.paddingBottom
            )
            binding.rvTasks.setPadding(
                binding.rvTasks.paddingLeft,
                binding.rvTasks.paddingTop,
                binding.rvTasks.paddingRight,
                bars.bottom + resources.getDimensionPixelSize(R.dimen.list_bottom_padding)
            )
            val lp = binding.fabAdd.layoutParams as androidx.coordinatorlayout.widget.CoordinatorLayout.LayoutParams
            lp.bottomMargin = baseBottom + bars.bottom
            binding.fabAdd.layoutParams = lp
            insets
        }
    }

    private fun View.marginBottomCompat(): Int {
        return (layoutParams as? android.view.ViewGroup.MarginLayoutParams)?.bottomMargin ?: 0
    }

    private fun setupDateHeader() {
        val weekText = when (selectedDate.dayOfWeek) {
            DayOfWeek.MONDAY -> "周一"
            DayOfWeek.TUESDAY -> "周二"
            DayOfWeek.WEDNESDAY -> "周三"
            DayOfWeek.THURSDAY -> "周四"
            DayOfWeek.FRIDAY -> "周五"
            DayOfWeek.SATURDAY -> "周六"
            DayOfWeek.SUNDAY -> "周日"
            else -> ""
        }
        val yearPrefix = if (selectedDate.year != lastKnownToday.year) "${selectedDate.year}年" else ""
        binding.tvDateTitle.text = "${yearPrefix}${selectedDate.monthValue}月${selectedDate.dayOfMonth}日"
        binding.tvDateWeek.text = weekText

        val diff = ChronoUnit.DAYS.between(lastKnownToday, selectedDate).toInt()
        when (diff) {
            0 -> {
                binding.tvDateBadge.setText(R.string.date_badge_today)
                binding.tvDateBadge.setTextColor(ContextCompat.getColor(this, R.color.accent))
                binding.tvDateBadge.setBackgroundResource(R.drawable.bg_tag_daily)
            }
            -1 -> {
                binding.tvDateBadge.setText(R.string.date_yesterday)
                binding.tvDateBadge.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
                binding.tvDateBadge.setBackgroundResource(R.drawable.bg_tag_time)
            }
            1 -> {
                binding.tvDateBadge.setText(R.string.date_tomorrow)
                binding.tvDateBadge.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
                binding.tvDateBadge.setBackgroundResource(R.drawable.bg_tag_time)
            }
            else -> {
                binding.tvDateBadge.text = if (diff < 0) {
                    getString(R.string.date_days_ago, -diff)
                } else {
                    getString(R.string.date_days_later, diff)
                }
                binding.tvDateBadge.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
                binding.tvDateBadge.setBackgroundResource(R.drawable.bg_tag_time)
            }
        }
    }

    private fun switchDate(newDate: LocalDate) {
        if (newDate == selectedDate) return
        selectedDate = newDate
        hasSessionOrder = false
        setupDateHeader()
        refreshUi(syncNotification = false, regroup = true)
    }

    private fun setupRecyclerView() {
        adapter = TaskAdapter(
            onToggle = { item ->
                if (selectedDate.isAfter(lastKnownToday)) {
                    Snackbar.make(binding.root, R.string.msg_future_no_check, Snackbar.LENGTH_SHORT).show()
                    return@TaskAdapter
                }
                repo.toggleItem(item, selectedDate)
                refreshUi(syncNotification = selectedDate == lastKnownToday, regroup = false)
                SyncScheduler.schedulePendingUpload(this)
            },
            onItemClick = { item ->
                if (item.isFromCalendar || item.localTaskId == null || item.isHistoricalArchive) {
                    if (selectedDate.isAfter(lastKnownToday)) {
                        Snackbar.make(binding.root, R.string.msg_future_no_check, Snackbar.LENGTH_SHORT).show()
                    } else if (!item.isHistoricalArchive) {
                        repo.toggleItem(item, selectedDate)
                        refreshUi(syncNotification = selectedDate == lastKnownToday, regroup = false)
                        SyncScheduler.schedulePendingUpload(this)
                    }
                } else {
                    val existing = repo.db.getTaskById(item.localTaskId) ?: return@TaskAdapter
                    TaskBottomSheet(
                        editingTask = existing,
                        targetDate = selectedDate,
                        onSave = { title, timeLabel, isDaily, existingId ->
                            if (existingId != null) {
                                repo.updateLocalTask(existingId, title, timeLabel, isDaily)
                            }
                            refreshUi(syncNotification = true, regroup = false)
                            SyncScheduler.schedulePendingUpload(this)
                        },
                        onDelete = { id ->
                            confirmArchiveOrDelete(id)
                        },
                        onPostponeTomorrow = { id ->
                            if (repo.postponeLocalTaskToNextDay(id, selectedDate)) {
                                val task = repo.db.getTaskById(id)
                                if (task != null) {
                                    val key = ScheduleDbHelper.taskSyncKey(task.syncId)
                                    activeSectionKeys.remove(key)
                                    completedSectionKeys.remove(key)
                                }
                                refreshUi(syncNotification = true, regroup = false)
                                SyncScheduler.schedulePendingUpload(this)
                                Snackbar.make(binding.root, R.string.msg_postponed, Snackbar.LENGTH_SHORT).show()
                            }
                        }
                    ).show(supportFragmentManager, "edit_task")
                }
            },
            onToggleCompletedSection = {
                completedSectionExpanded = !completedSectionExpanded
                refreshUi(syncNotification = false, regroup = false)
            },
            onDiaryClick = { row ->
                val date = selectedDate
                DailyNoteBottomSheet(
                    date = date,
                    initialNote = row.note,
                    onSaveNote = { text ->
                        repo.saveUserNote(date, text)
                        refreshUi(syncNotification = false, regroup = false)
                        if (repo.prefs.syncNotesEnabled) {
                            SyncScheduler.schedulePendingUpload(this)
                        }
                    },
                    onMessage = { resId ->
                        Snackbar.make(binding.root, resId, Snackbar.LENGTH_SHORT).show()
                    }
                ).show(supportFragmentManager, "daily_note")
            },
            onStartDrag = { holder ->
                itemTouchHelper.startDrag(holder)
            }
        )

        binding.rvTasks.layoutManager = LinearLayoutManager(this)
        binding.rvTasks.adapter = adapter
        val animator = DefaultItemAnimator().apply {
            moveDuration = 220L
            removeDuration = 180L
            addDuration = 180L
        }
        (animator as? SimpleItemAnimator)?.supportsChangeAnimations = false
        binding.rvTasks.itemAnimator = animator

        itemTouchHelper = ItemTouchHelper(object : ItemTouchHelper.Callback() {
            override fun isLongPressDragEnabled(): Boolean = true
            override fun isItemViewSwipeEnabled(): Boolean = true

            override fun getMovementFlags(
                recyclerView: RecyclerView,
                viewHolder: RecyclerView.ViewHolder
            ): Int {
                val pos = viewHolder.bindingAdapterPosition
                val row = adapter.getItemAt(pos) ?: return 0
                if (row !is ScheduleListRow.TaskRow) return 0
                val item = row.item
                if (item.isFromCalendar || item.localTaskId == null || item.isHistoricalArchive) {
                    return 0
                }
                val dragFlags = if (adapter.isDraggableTaskRow(pos)) {
                    ItemTouchHelper.UP or ItemTouchHelper.DOWN
                } else {
                    0
                }
                val swipeFlags = ItemTouchHelper.LEFT or ItemTouchHelper.RIGHT
                return makeMovementFlags(dragFlags, swipeFlags)
            }

            override fun onMove(
                recyclerView: RecyclerView,
                viewHolder: RecyclerView.ViewHolder,
                target: RecyclerView.ViewHolder
            ): Boolean {
                val from = viewHolder.bindingAdapterPosition
                val to = target.bindingAdapterPosition
                if (!adapter.isDraggableTaskRow(from) || !adapter.isDraggableTaskRow(to)) {
                    return false
                }
                val moved = adapter.moveRow(from, to)
                if (moved) {
                    didMoveDuringDrag = true
                    viewHolder.itemView.performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK)
                }
                return moved
            }

            override fun onSelectedChanged(viewHolder: RecyclerView.ViewHolder?, actionState: Int) {
                super.onSelectedChanged(viewHolder, actionState)
                if (actionState == ItemTouchHelper.ACTION_STATE_DRAG && viewHolder != null) {
                    didMoveDuringDrag = false
                    draggingViewHolder = viewHolder
                    adapter.beginDrag()
                    viewHolder.itemView.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
                    viewHolder.itemView.animate().scaleX(1.025f).scaleY(1.025f).translationZ(14f).setDuration(120L).start()
                }
            }

            override fun clearView(recyclerView: RecyclerView, viewHolder: RecyclerView.ViewHolder) {
                super.clearView(recyclerView, viewHolder)
                viewHolder.itemView.animate().scaleX(1f).scaleY(1f).translationZ(0f).setDuration(140L).start()
                if (viewHolder !== draggingViewHolder) return
                draggingViewHolder = null
                if (didMoveDuringDrag) {
                    didMoveDuringDrag = false
                    val newActiveKeys = adapter.getCurrentActiveSectionKeys()
                    val newSyncIds = adapter.getCurrentActiveLocalSyncIds()
                    activeSectionKeys = ArrayList(newActiveKeys)
                    val switchedFromTime = repo.prefs.taskSortMode == PrefsStore.SORT_BY_TIME
                    if (switchedFromTime) {
                        repo.prefs.taskSortMode = PrefsStore.SORT_MANUAL
                        updateSortModePill()
                    }
                    repo.saveManualOrder(newSyncIds)
                    adapter.endDrag()
                    refreshUi(syncNotification = true, regroup = false)
                    SyncScheduler.schedulePendingUpload(this@MainActivity)
                    if (switchedFromTime) {
                        Snackbar.make(binding.root, R.string.msg_switched_manual_sort, Snackbar.LENGTH_SHORT).show()
                    }
                } else {
                    adapter.endDrag()
                }
            }

            override fun onSwiped(viewHolder: RecyclerView.ViewHolder, direction: Int) {
                val pos = viewHolder.bindingAdapterPosition
                val row = adapter.getItemAt(pos) as? ScheduleListRow.TaskRow ?: return
                val id = row.item.localTaskId ?: return
                val task = repo.db.getTaskById(id) ?: return
                if (task.isDaily) {
                    adapter.notifyItemChanged(pos)
                    confirmArchiveOrDelete(id)
                } else {
                    archiveWithUndo(task, selectedDate)
                }
            }
        })
        itemTouchHelper.attachToRecyclerView(binding.rvTasks)
    }

    private fun setupActions() {
        binding.btnPrevDate.setOnClickListener { switchDate(selectedDate.minusDays(1)) }
        binding.btnNextDate.setOnClickListener { switchDate(selectedDate.plusDays(1)) }
        binding.tvDateBadge.setOnClickListener {
            if (selectedDate != lastKnownToday) {
                switchDate(lastKnownToday)
            } else {
                openDatePicker()
            }
        }
        binding.layoutDateCenter.setOnClickListener { openDatePicker() }

        binding.btnSync.setOnClickListener {
            if (!repo.prefs.isSyncConfigured(this)) {
                Snackbar.make(binding.root, R.string.sync_not_configured, Snackbar.LENGTH_SHORT)
                    .setAction(R.string.action_go_settings) { openSyncSettings() }
                    .show()
            } else {
                runSync(manual = true)
            }
        }

        binding.btnPrivacy.setOnClickListener {
            repo.prefs.privacyMode = !repo.prefs.privacyMode
            refreshUi(syncNotification = true, regroup = false)
            val msg = if (repo.prefs.privacyMode) R.string.msg_privacy_on else R.string.msg_privacy_off
            Snackbar.make(binding.root, msg, Snackbar.LENGTH_SHORT).show()
        }

        binding.btnSettings.setOnClickListener {
            SettingsBottomSheet(
                prefs = repo.prefs,
                hasCalendarPermission = { repo.hasCalendarPermission() },
                onSettingsChanged = { refreshUi(syncNotification = true, regroup = true) },
                onRequestCalendarSync = {
                    calendarPermissionLauncher.launch(Manifest.permission.READ_CALENDAR)
                },
                onOpenNotifSettings = { openNotificationChannelSettings() },
                onRefreshNow = {
                    if (repo.prefs.lockCardEnabled) {
                        LockDisplayCoordinator.sync(this, forceRepost = true, allowStartForeground = true)
                        Snackbar.make(binding.root, R.string.msg_refreshed, Snackbar.LENGTH_SHORT).show()
                    } else {
                        LockDisplayCoordinator.revokeAll(this)
                        Snackbar.make(binding.root, "锁屏总开关已关闭，已保持隐藏", Snackbar.LENGTH_SHORT).show()
                    }
                },
                onOpenSyncSettings = { openSyncSettings() },
                onCheckUpdateNow = { checkForUpdates(manual = true) },
                onMessage = { resId ->
                    Snackbar.make(binding.root, resId, Snackbar.LENGTH_SHORT).show()
                }
            ).show(supportFragmentManager, "settings")
        }

        binding.btnSortMode.setOnClickListener {
            val nextMode = if (repo.prefs.taskSortMode == PrefsStore.SORT_MANUAL) {
                PrefsStore.SORT_BY_TIME
            } else {
                PrefsStore.SORT_MANUAL
            }
            repo.prefs.taskSortMode = nextMode
            updateSortModePill()
            refreshUi(syncNotification = true, regroup = true)
            Snackbar.make(
                binding.root,
                if (nextMode == PrefsStore.SORT_BY_TIME) R.string.msg_switched_time_sort else R.string.sort_mode_manual,
                Snackbar.LENGTH_SHORT
            ).show()
        }
        updateSortModePill()

        binding.fabAdd.setOnClickListener {
            TaskBottomSheet(
                editingTask = null,
                targetDate = selectedDate,
                onSave = { title, timeLabel, isDaily, _ ->
                    val created = repo.addLocalTask(title, timeLabel, isDaily, selectedDate)
                    if (created != null) {
                        val key = ScheduleDbHelper.taskSyncKey(created.syncId)
                        if (!activeSectionKeys.contains(key)) {
                            // Append at end to match default insertion order
                            activeSectionKeys.add(key)
                        }
                    }
                    refreshUi(syncNotification = true, regroup = false)
                    SyncScheduler.schedulePendingUpload(this)
                }
            ).show(supportFragmentManager, "add_task")
        }

        binding.btnTipOpenSettings.setOnClickListener {
            if (!repo.prefs.lockCardEnabled) {
                updateLockBanner()
                return@setOnClickListener
            }
            val needsPerm = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                !LockNotificationManager.hasNotificationPermission(this)
            if (needsPerm) {
                notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            } else {
                openNotificationChannelSettings()
            }
        }

        binding.btnTipDismiss.setOnClickListener {
            repo.prefs.lockNotifTipDismissed = true
            updateLockBanner()
        }
    }

    private fun openDatePicker() {
        DatePickerDialog(
            this,
            { _, year, monthZero, day ->
                switchDate(LocalDate.of(year, monthZero + 1, day))
            },
            selectedDate.year,
            selectedDate.monthValue - 1,
            selectedDate.dayOfMonth
        ).show()
    }

    private fun openSyncSettings() {
        SyncSettingsBottomSheet { msg ->
            Snackbar.make(binding.root, msg, Snackbar.LENGTH_SHORT).show()
            refreshUi(syncNotification = true, regroup = true)
        }.show(supportFragmentManager, "sync_settings")
    }

    private fun runSync(manual: Boolean) {
        if (isSyncRunning) return
        isSyncRunning = true
        val spin = ObjectAnimator.ofFloat(binding.btnSync, "rotation", 0f, 360f).apply {
            duration = 800L
            repeatCount = ObjectAnimator.INFINITE
            start()
        }
        if (manual) {
            Snackbar.make(binding.root, R.string.sync_running, Snackbar.LENGTH_SHORT).show()
        }
        SyncEngine.syncAsync(this) { res ->
            isSyncRunning = false
            spin.cancel()
            binding.btnSync.rotation = 0f
            if (isFinishing || isDestroyed) return@syncAsync
            if (res.success) {
                if (res.pulledCount > 0) {
                    refreshUi(syncNotification = true, regroup = true)
                }
                if (manual) {
                    val msg = if (res.pulledCount == 0 && res.pushedCount == 0) {
                        getString(R.string.sync_done_up_to_date)
                    } else {
                        getString(R.string.sync_done_summary, res.pulledCount, res.pushedCount)
                    }
                    Snackbar.make(binding.root, msg, Snackbar.LENGTH_SHORT).show()
                }
            } else if (manual) {
                Snackbar.make(binding.root, getString(R.string.sync_failed, res.message), Snackbar.LENGTH_LONG).show()
            }
        }
    }

    private fun confirmArchiveOrDelete(localTaskId: Long) {
        val task = repo.db.getTaskById(localTaskId) ?: return
        if (!task.isDaily) {
            archiveWithUndo(task, selectedDate)
            return
        }
        val doneToday = repo.isTaskCompletedOnDate(task, selectedDate)
        val options = arrayOf(
            getString(R.string.stop_daily_today),
            getString(R.string.stop_daily_tomorrow)
        )
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.stop_daily_title)
            .setItems(options) { _, which ->
                val stopFrom = if (which == 0) selectedDate else selectedDate.plusDays(1)
                archiveWithUndo(task, stopFrom, isStopDaily = true)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .apply {
                if (doneToday) setMessage("今日已完成此项，建议从明天开始停止以保留今天记录。")
            }
            .show()
    }

    private fun archiveWithUndo(task: LocalTask, stopFromDate: LocalDate, isStopDaily: Boolean = false) {
        val archived = repo.archiveLocalTask(task.id, stopFromDate) ?: return
        val key = ScheduleDbHelper.taskSyncKey(archived.syncId)
        if (!task.isDaily || stopFromDate <= selectedDate) {
            activeSectionKeys.remove(key)
            completedSectionKeys.remove(key)
        }
        archivedUndoBatch.add(archived)

        refreshUi(syncNotification = true, regroup = false)
        SyncScheduler.schedulePendingUpload(this)

        val message = when {
            isStopDaily -> getString(R.string.msg_stopped_daily, archived.title)
            archivedUndoBatch.size == 1 -> getString(R.string.msg_deleted, archived.title)
            else -> getString(R.string.msg_deleted_count, archivedUndoBatch.size)
        }

        Snackbar.make(binding.root, message, Snackbar.LENGTH_LONG)
            .setAction(R.string.action_undo) {
                val toRestore = archivedUndoBatch.toList()
                archivedUndoBatch.clear()
                for (t in toRestore) {
                    repo.restoreArchivedTask(t)
                    val restoredKey = ScheduleDbHelper.taskSyncKey(t.syncId)
                    if (!activeSectionKeys.contains(restoredKey) && !completedSectionKeys.contains(restoredKey)) {
                        activeSectionKeys.add(0, restoredKey)
                    }
                }
                refreshUi(syncNotification = true, regroup = false)
                SyncScheduler.schedulePendingUpload(this)
            }
            .addCallback(object : BaseTransientBottomBar.BaseCallback<Snackbar>() {
                override fun onDismissed(transientBottomBar: Snackbar?, event: Int) {
                    if (event != DISMISS_EVENT_CONSECUTIVE && event != DISMISS_EVENT_ACTION) {
                        archivedUndoBatch.clear()
                    }
                }
            })
            .show()
    }

    private fun refreshUi(
        syncNotification: Boolean,
        regroup: Boolean
    ) {
        val items = repo.loadItemsForDate(selectedDate)
        val itemMap = items.associateBy { it.key }
        val isToday = selectedDate == lastKnownToday
        val isFuture = selectedDate.isAfter(lastKnownToday)

        if (regroup || !hasSessionOrder) {
            activeSectionKeys = ArrayList(items.filter { !it.isCompleted }.map { it.key })
            completedSectionKeys = ArrayList(items.filter { it.isCompleted }.map { it.key })
            hasSessionOrder = true
        } else {
            activeSectionKeys.retainAll(itemMap.keys)
            completedSectionKeys.retainAll(itemMap.keys)
            val known = activeSectionKeys.toSet() + completedSectionKeys.toSet()
            for (item in items) {
                if (!known.contains(item.key)) {
                    if (item.isCompleted) {
                        completedSectionKeys.add(item.key)
                    } else {
                        activeSectionKeys.add(item.key)
                    }
                }
            }
        }

        val rows = mutableListOf<ScheduleListRow>()
        for (key in activeSectionKeys) {
            itemMap[key]?.let { rows.add(ScheduleListRow.TaskRow(it)) }
        }
        val completedItems = completedSectionKeys.mapNotNull { itemMap[it] }
        if (completedItems.isNotEmpty()) {
            rows.add(
                ScheduleListRow.CompletedHeader(
                    count = completedItems.size,
                    expanded = completedSectionExpanded
                )
            )
            if (completedSectionExpanded) {
                for (item in completedItems) {
                    rows.add(ScheduleListRow.TaskRow(item))
                }
            }
        }

        // Always append daily diary / Agent summary card cleanly at bottom
        val note = repo.getDailyNote(selectedDate)
        rows.add(ScheduleListRow.DiaryCardRow(note = note, isToday = isToday, isFuture = isFuture))

        binding.layoutEmpty.visibility = View.GONE
        binding.rvTasks.visibility = View.VISIBLE
        adapter.submitList(rows)
        updateProgressCard(items, isToday, isFuture)
        updateLockBanner()

        binding.btnPrivacy.setImageResource(
            if (repo.prefs.privacyMode) R.drawable.ic_eye_off else R.drawable.ic_eye
        )

        // Lock screen ALWAYS reflects real today (never selectedDate!)
        if (syncNotification) {
            LockDisplayCoordinator.sync(this, forceRepost = false, allowStartForeground = true)
        }
    }

    private fun updateProgressCard(items: List<TodayItem>, isToday: Boolean, isFuture: Boolean) {
        val total = items.size
        val done = items.count { it.isCompleted }
        val remaining = total - done

        if (total == 0) {
            binding.tvProgressTitle.setText(
                when {
                    isToday -> R.string.progress_empty_title
                    isFuture -> R.string.progress_future_title
                    else -> R.string.progress_history_title
                }
            )
            binding.tvProgressCount.text = ""
            binding.tvProgressSub.setText(
                when {
                    isToday -> R.string.progress_empty_sub
                    isFuture -> R.string.progress_future_empty
                    else -> R.string.progress_history_empty
                }
            )
            applyProgressBar(max = 100, targetProgress = 0, isAllDone = false)
            return
        }

        if (isFuture) {
            binding.tvProgressTitle.setText(R.string.progress_future_title)
            binding.tvProgressCount.text = "$total"
            binding.tvProgressCount.setTextColor(ContextCompat.getColor(this, R.color.accent))
            binding.tvProgressSub.text = getString(R.string.progress_future_sub, total)
            applyProgressBar(max = 100, targetProgress = 0, isAllDone = false)
            return
        }

        binding.tvProgressCount.text = getString(R.string.progress_fraction, done, total)
        val isAllDone = remaining == 0
        binding.tvProgressCount.setTextColor(
            ContextCompat.getColor(this, if (isAllDone) R.color.done_green else R.color.accent)
        )

        if (!isToday) {
            binding.tvProgressTitle.setText(R.string.progress_history_title)
            binding.tvProgressSub.text = getString(R.string.progress_history_sub, done, total)
        } else if (isAllDone) {
            binding.tvProgressTitle.setText(R.string.progress_all_done_title)
            binding.tvProgressSub.text = if (repo.prefs.lockCardEnabled) {
                getString(R.string.progress_all_done_sub, total)
            } else {
                "今天的 $total 项已完成，锁屏卡片已关闭"
            }
        } else {
            binding.tvProgressTitle.setText(R.string.progress_active_title)
            binding.tvProgressSub.text = getString(R.string.progress_remaining_sub, remaining)
        }

        val percent = ((done.toFloat() / total.toFloat()) * 100f).toInt()
        applyProgressBar(max = 100, targetProgress = percent, isAllDone = isAllDone)
    }

    private fun applyProgressBar(max: Int, targetProgress: Int, isAllDone: Boolean) {
        if (lastProgressAllDone != isAllDone) {
            val drawableRes = if (isAllDone) R.drawable.progress_pill_done else R.drawable.progress_pill
            binding.progressBar.progressDrawable = ContextCompat.getDrawable(this, drawableRes)
            lastProgressAllDone = isAllDone
        }
        binding.progressBar.max = max
        val anim = ObjectAnimator.ofInt(binding.progressBar, "progress", binding.progressBar.progress, targetProgress)
        anim.duration = 260L
        anim.interpolator = DecelerateInterpolator()
        anim.start()
    }

    private fun updateSortModePill() {
        val isTime = repo.prefs.taskSortMode == PrefsStore.SORT_BY_TIME
        binding.btnSortMode.setText(if (isTime) R.string.sort_mode_time else R.string.sort_mode_manual)
        binding.btnSortMode.setTextColor(
            ContextCompat.getColor(this, if (isTime) R.color.accent else R.color.text_secondary)
        )
        binding.btnSortMode.setBackgroundResource(
            if (isTime) R.drawable.bg_tag_daily else R.drawable.bg_tag_time
        )
    }

    private fun updateLockBanner() {
        val bannerState = LockDisplayCoordinator.resolveBannerState(
            masterEnabled = repo.prefs.lockCardEnabled,
            needsNotificationPermission = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                !LockNotificationManager.hasNotificationPermission(this),
            tipDismissed = repo.prefs.lockNotifTipDismissed
        )
        when (bannerState) {
            LockDisplayCoordinator.BannerState.NEEDS_NOTIFICATION_PERMISSION -> {
                binding.cardTip.visibility = View.VISIBLE
                binding.tvTipTitle.setText(R.string.tip_perm_title)
                binding.tvTipBody.setText(R.string.tip_perm_body)
                binding.btnTipOpenSettings.setText(R.string.tip_perm_btn)
                binding.btnTipDismiss.visibility = View.GONE
            }
            LockDisplayCoordinator.BannerState.LOCK_NOTIF_TIP -> {
                binding.cardTip.visibility = View.VISIBLE
                binding.tvTipTitle.setText(R.string.tip_lock_notif_title)
                binding.tvTipBody.setText(R.string.tip_lock_notif_body)
                binding.btnTipOpenSettings.setText(R.string.tip_lock_notif_btn)
                binding.btnTipDismiss.visibility = View.VISIBLE
            }
            LockDisplayCoordinator.BannerState.HIDDEN -> {
                binding.cardTip.visibility = View.GONE
            }
        }
    }

    private fun checkForUpdates(manual: Boolean) {
        if (manual) {
            Snackbar.make(binding.root, R.string.update_checking, Snackbar.LENGTH_SHORT).show()
        }
        UpdateManager.checkForUpdate(this, manual = manual) { result ->
            if (isFinishing || isDestroyed) return@checkForUpdate
            result.onSuccess { info ->
                if (info != null) {
                    showUpdateSheet(info)
                } else if (manual) {
                    Snackbar.make(
                        binding.root,
                        getString(R.string.update_already_latest, BuildConfig.VERSION_NAME),
                        Snackbar.LENGTH_SHORT
                    ).show()
                }
            }.onFailure { err ->
                if (manual) {
                    Snackbar.make(
                        binding.root,
                        getString(R.string.update_check_failed, err.message ?: "网络异常"),
                        Snackbar.LENGTH_LONG
                    ).show()
                }
            }
        }
    }

    private fun showUpdateSheet(info: ReleaseInfo) {
        if (supportFragmentManager.findFragmentByTag("update_sheet") != null) return
        UpdateBottomSheet(
            info = info,
            onReadyToInstall = { apkFile ->
                if (UpdateManager.canInstallPackages(this)) {
                    launchApkInstaller(apkFile)
                } else {
                    pendingInstallApkPath = apkFile.absolutePath
                    Snackbar.make(binding.root, R.string.update_need_install_perm, Snackbar.LENGTH_LONG)
                        .setAction(R.string.action_go_settings) {
                            runCatching { startActivity(UpdateManager.createUnknownSourcesSettingsIntent(this)) }
                        }
                        .show()
                }
            }
        ).show(supportFragmentManager, "update_sheet")
    }

    private fun launchApkInstaller(apkFile: File) {
        if (!apkFile.exists()) return
        try {
            startActivity(UpdateManager.createInstallIntent(this, apkFile))
        } catch (_: Exception) {
            Snackbar.make(binding.root, R.string.update_no_installer, Snackbar.LENGTH_LONG).show()
        }
    }

    private fun openNotificationChannelSettings() {
        LockNotificationManager.ensureChannel(this)
        val intent = Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS).apply {
            putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
            putExtra(Settings.EXTRA_CHANNEL_ID, LockNotificationManager.CHANNEL_ID)
        }
        try {
            startActivity(intent)
        } catch (_: Exception) {
            val fallback = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
            }
            runCatching { startActivity(fallback) }
        }
    }

    companion object {
        private const val STATE_ACTIVE_KEYS = "state_active_keys"
        private const val STATE_COMPLETED_KEYS = "state_completed_keys"
        private const val STATE_COMPLETED_EXPANDED = "state_completed_expanded"
        private const val STATE_SELECTED_DATE = "state_selected_date"
        private const val STATE_LAST_TODAY = "state_last_today"
    }
}
