package com.spike.lockschedule.ui

import android.Manifest
import android.animation.ObjectAnimator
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
import com.spike.lockschedule.notification.LockNotificationManager
import com.spike.lockschedule.notification.NotificationActionReceiver
import com.spike.lockschedule.receiver.MidnightResetReceiver
import com.spike.lockschedule.update.ReleaseInfo
import com.spike.lockschedule.update.UpdateManager
import java.io.File
import java.time.DayOfWeek
import java.time.LocalDate

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var repo: ScheduleRepository
    private lateinit var adapter: TaskAdapter

    private var activeSectionKeys = arrayListOf<String>()
    private var completedSectionKeys = arrayListOf<String>()
    private var completedSectionExpanded = true
    private var hasSessionOrder = false
    private var leftAppInStop = false
    private var lastDisplayedDate: LocalDate = LocalDate.now()
    private var lastProgressAllDone: Boolean? = null

    private val deletedUndoBatch = mutableListOf<Pair<LocalTask, Boolean>>()
    private var hasCheckedUpdateThisSession = false
    private var pendingInstallApkPath: String? = null

    private val dataChangedReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val today = LocalDate.now()
            val dateChanged = today != lastDisplayedDate
            if (dateChanged) {
                lastDisplayedDate = today
                setupHeader()
                refreshUi(syncNotification = false, regroup = true)
            } else {
                refreshUi(syncNotification = false, regroup = false)
            }
        }
    }

    private val timeChangedReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val today = LocalDate.now()
            if (today != lastDisplayedDate) {
                lastDisplayedDate = today
                setupHeader()
                MidnightResetReceiver.scheduleNextMidnight(this@MainActivity)
                refreshUi(syncNotification = true, regroup = true)
            }
        }
    }

    private val notifPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            LockNotificationManager.refresh(this)
            updateColorOsBanner()
            Snackbar.make(binding.root, R.string.msg_notif_enabled, Snackbar.LENGTH_SHORT).show()
        } else {
            updateColorOsBanner()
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
        UpdateManager.cleanupOldApks(this)

        if (savedInstanceState != null) {
            activeSectionKeys = savedInstanceState.getStringArrayList(STATE_ACTIVE_KEYS) ?: arrayListOf()
            completedSectionKeys = savedInstanceState.getStringArrayList(STATE_COMPLETED_KEYS) ?: arrayListOf()
            completedSectionExpanded = savedInstanceState.getBoolean(STATE_COMPLETED_EXPANDED, true)
            val savedDate = savedInstanceState.getString(STATE_LAST_DATE)
            val parsed = savedDate?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
            if (parsed != null && parsed == LocalDate.now()) {
                lastDisplayedDate = parsed
                hasSessionOrder = true
            }
        }

        applyInsets()
        setupHeader()
        setupRecyclerView()
        setupActions()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            !LockNotificationManager.hasNotificationPermission(this)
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
        outState.putString(STATE_LAST_DATE, lastDisplayedDate.toString())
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
        val today = LocalDate.now()
        val dateChanged = today != lastDisplayedDate
        if (dateChanged) {
            lastDisplayedDate = today
            setupHeader()
            MidnightResetReceiver.scheduleNextMidnight(this)
        }
        val shouldRegroup = !hasSessionOrder || leftAppInStop || dateChanged
        leftAppInStop = false
        refreshUi(syncNotification = true, regroup = shouldRegroup)

        val pendingPath = pendingInstallApkPath
        if (pendingPath != null && UpdateManager.canInstallPackages(this)) {
            pendingInstallApkPath = null
            launchApkInstaller(File(pendingPath))
        } else if (!hasCheckedUpdateThisSession && UpdateManager.shouldAutoCheck(repo.prefs)) {
            hasCheckedUpdateThisSession = true
            checkForUpdates(manual = false)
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

    private fun setupHeader() {
        val today = lastDisplayedDate
        val weekText = when (today.dayOfWeek) {
            DayOfWeek.MONDAY -> "周一"
            DayOfWeek.TUESDAY -> "周二"
            DayOfWeek.WEDNESDAY -> "周三"
            DayOfWeek.THURSDAY -> "周四"
            DayOfWeek.FRIDAY -> "周五"
            DayOfWeek.SATURDAY -> "周六"
            DayOfWeek.SUNDAY -> "周日"
            else -> ""
        }
        binding.tvDateTitle.text = "${today.monthValue}月${today.dayOfMonth}日"
        binding.tvDateWeek.text = weekText
    }

    private fun setupRecyclerView() {
        adapter = TaskAdapter(
            onToggle = { item ->
                // Toggle in-place without changing session order
                repo.toggleItem(item.key)
                refreshUi(syncNotification = true, regroup = false)
            },
            onItemClick = { item ->
                if (item.isFromCalendar || item.localTaskId == null) {
                    repo.toggleItem(item.key)
                    refreshUi(syncNotification = true, regroup = false)
                } else {
                    val existing = repo.db.getTaskById(item.localTaskId) ?: return@TaskAdapter
                    TaskBottomSheet(
                        editingTask = existing,
                        onSave = { title, timeLabel, isDaily, existingId ->
                            if (existingId != null) {
                                repo.updateLocalTask(existingId, title, timeLabel, isDaily)
                            }
                            refreshUi(syncNotification = true, regroup = false)
                        },
                        onDelete = { id ->
                            deleteWithUndo(id)
                        },
                        onPostponeTomorrow = { id ->
                            if (repo.postponeLocalTaskToTomorrow(id)) {
                                val key = ScheduleDbHelper.localTaskKey(id)
                                activeSectionKeys.remove(key)
                                completedSectionKeys.remove(key)
                                refreshUi(syncNotification = true, regroup = false)
                                Snackbar.make(binding.root, R.string.msg_postponed, Snackbar.LENGTH_SHORT).show()
                            }
                        }
                    ).show(supportFragmentManager, "edit_task")
                }
            },
            onToggleCompletedSection = {
                completedSectionExpanded = !completedSectionExpanded
                refreshUi(syncNotification = false, regroup = false)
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

        val touchHelper = ItemTouchHelper(object : ItemTouchHelper.SimpleCallback(
            0, ItemTouchHelper.LEFT or ItemTouchHelper.RIGHT
        ) {
            override fun getSwipeDirs(
                recyclerView: RecyclerView,
                viewHolder: RecyclerView.ViewHolder
            ): Int {
                val pos = viewHolder.bindingAdapterPosition
                val row = adapter.currentList.getOrNull(pos) ?: return 0
                if (row !is ScheduleListRow.TaskRow) return 0
                val item = row.item
                return if (item.isFromCalendar || item.localTaskId == null) 0 else super.getSwipeDirs(recyclerView, viewHolder)
            }

            override fun onMove(
                recyclerView: RecyclerView,
                viewHolder: RecyclerView.ViewHolder,
                target: RecyclerView.ViewHolder
            ): Boolean = false

            override fun onSwiped(viewHolder: RecyclerView.ViewHolder, direction: Int) {
                val pos = viewHolder.bindingAdapterPosition
                val row = adapter.currentList.getOrNull(pos) as? ScheduleListRow.TaskRow ?: return
                val id = row.item.localTaskId ?: return
                deleteWithUndo(id)
            }
        })
        touchHelper.attachToRecyclerView(binding.rvTasks)
    }

    private fun setupActions() {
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
                    LockNotificationManager.refresh(this)
                    Snackbar.make(binding.root, R.string.msg_refreshed, Snackbar.LENGTH_SHORT).show()
                },
                onCheckUpdateNow = {
                    checkForUpdates(manual = true)
                },
                onMessage = { resId ->
                    Snackbar.make(binding.root, resId, Snackbar.LENGTH_SHORT).show()
                }
            ).show(supportFragmentManager, "settings")
        }

        binding.fabAdd.setOnClickListener {
            TaskBottomSheet(
                editingTask = null,
                onSave = { title, timeLabel, isDaily, _ ->
                    val newId = repo.addLocalTask(title, timeLabel, isDaily)
                    val newKey = ScheduleDbHelper.localTaskKey(newId)
                    activeSectionKeys.add(0, newKey)
                    refreshUi(syncNotification = true, regroup = false)
                }
            ).show(supportFragmentManager, "add_task")
        }

        binding.btnTipOpenSettings.setOnClickListener {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                !LockNotificationManager.hasNotificationPermission(this)
            ) {
                notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            } else {
                openNotificationChannelSettings()
            }
        }

        binding.btnTipDismiss.setOnClickListener {
            repo.prefs.colorOsTipDismissed = true
            updateColorOsBanner()
        }
    }

    private fun deleteWithUndo(localTaskId: Long) {
        val result = repo.deleteLocalTask(localTaskId) ?: return
        val key = ScheduleDbHelper.localTaskKey(localTaskId)
        activeSectionKeys.remove(key)
        completedSectionKeys.remove(key)
        deletedUndoBatch.add(result)

        refreshUi(syncNotification = true, regroup = false)

        val message = if (deletedUndoBatch.size == 1) {
            getString(R.string.msg_deleted, result.first.title)
        } else {
            getString(R.string.msg_deleted_count, deletedUndoBatch.size)
        }

        Snackbar.make(binding.root, message, Snackbar.LENGTH_LONG)
            .setAction(R.string.action_undo) {
                val toRestore = deletedUndoBatch.toList()
                deletedUndoBatch.clear()
                for ((task, wasDone) in toRestore) {
                    repo.restoreLocalTask(task, wasDone)
                    val restoredKey = ScheduleDbHelper.localTaskKey(task.id)
                    if (wasDone) {
                        if (!completedSectionKeys.contains(restoredKey)) completedSectionKeys.add(restoredKey)
                    } else {
                        if (!activeSectionKeys.contains(restoredKey)) activeSectionKeys.add(0, restoredKey)
                    }
                }
                refreshUi(syncNotification = true, regroup = false)
            }
            .addCallback(object : BaseTransientBottomBar.BaseCallback<Snackbar>() {
                override fun onDismissed(transientBottomBar: Snackbar?, event: Int) {
                    // Keep undo batch intact across consecutive swipes replacing the snackbar
                    if (event != DISMISS_EVENT_CONSECUTIVE && event != DISMISS_EVENT_ACTION) {
                        deletedUndoBatch.clear()
                    }
                }
            })
            .show()
    }

    private fun refreshUi(syncNotification: Boolean, regroup: Boolean) {
        val items = repo.loadTodayItems()
        val itemMap = items.associateBy { it.key }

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

        adapter.submitList(rows)
        updateProgressCard(items)
        updateColorOsBanner()

        binding.btnPrivacy.setImageResource(
            if (repo.prefs.privacyMode) R.drawable.ic_eye_off else R.drawable.ic_eye
        )

        if (syncNotification) {
            LockNotificationManager.refresh(this)
        }
    }

    private fun updateProgressCard(items: List<TodayItem>) {
        val total = items.size
        val done = items.count { it.isCompleted }
        val remaining = total - done

        if (total == 0) {
            binding.tvProgressTitle.setText(R.string.progress_empty_title)
            binding.tvProgressCount.text = ""
            binding.tvProgressSub.setText(R.string.progress_empty_sub)
            applyProgressBar(max = 100, targetProgress = 0, isAllDone = false)
            binding.layoutEmpty.visibility = View.VISIBLE
            binding.rvTasks.visibility = View.GONE
            return
        }

        binding.layoutEmpty.visibility = View.GONE
        binding.rvTasks.visibility = View.VISIBLE
        binding.tvProgressCount.text = getString(R.string.progress_fraction, done, total)

        val isAllDone = remaining == 0
        binding.tvProgressCount.setTextColor(
            ContextCompat.getColor(this, if (isAllDone) R.color.done_green else R.color.accent)
        )

        if (isAllDone) {
            binding.tvProgressTitle.setText(R.string.progress_all_done_title)
            binding.tvProgressSub.text = getString(R.string.progress_all_done_sub, total)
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

    private fun updateColorOsBanner() {
        val needsPerm = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            !LockNotificationManager.hasNotificationPermission(this)
        if (needsPerm) {
            binding.cardTip.visibility = View.VISIBLE
            binding.tvTipTitle.setText(R.string.tip_perm_title)
            binding.tvTipBody.setText(R.string.tip_perm_body)
            binding.btnTipOpenSettings.setText(R.string.tip_perm_btn)
            binding.btnTipDismiss.visibility = View.GONE
        } else if (!repo.prefs.colorOsTipDismissed) {
            binding.cardTip.visibility = View.VISIBLE
            binding.tvTipTitle.setText(R.string.tip_coloros_title)
            binding.tvTipBody.setText(R.string.tip_coloros_body)
            binding.btnTipOpenSettings.setText(R.string.tip_coloros_btn)
            binding.btnTipDismiss.visibility = View.VISIBLE
        } else {
            binding.cardTip.visibility = View.GONE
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
        private const val STATE_LAST_DATE = "state_last_date"
    }
}
