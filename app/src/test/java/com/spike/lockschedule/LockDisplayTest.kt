package com.spike.lockschedule

import android.Manifest
import android.app.KeyguardManager
import android.app.NotificationManager
import android.content.Intent
import android.hardware.display.DisplayManager
import android.os.Looper
import android.view.Display
import com.spike.lockschedule.data.PrefsStore
import com.spike.lockschedule.data.ScheduleDbHelper
import com.spike.lockschedule.data.ScheduleRepository
import com.spike.lockschedule.lockscreen.LockDisplayCoordinator
import com.spike.lockschedule.notification.LockCardKeepAliveService
import com.spike.lockschedule.notification.LockNotificationManager
import com.spike.lockschedule.notification.NotificationActionReceiver
import com.spike.lockschedule.sync.BridgeFetchResult
import com.spike.lockschedule.sync.LocalBridgeClient
import com.spike.lockschedule.sync.SyncOperation
import com.spike.lockschedule.sync.SyncProtocol
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketException
import java.time.Duration
import java.time.LocalDate
import java.util.concurrent.atomic.AtomicBoolean

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LockDisplayTest : DatabaseTest() {
    private val app get() = RuntimeEnvironment.getApplication()
    private val manager get() = app.getSystemService(NotificationManager::class.java)!!
    private val coordinator = LockDisplayCoordinator

    @Test
    fun disableRemovesNotificationAndRestoresUserOptions() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val prefs = PrefsStore(app).apply {
            lockCardMotto = "Focus now"
            syncEnabled = true
        }
        ScheduleDbHelper.getInstance(app).insertTask("Test", "09:00", false, LocalDate.now().toString())
        fun hasCard() = manager.activeNotifications.any { it.id == LockNotificationManager.NOTIFICATION_ID }

        coordinator.setMasterEnabled(app, true)
        assertTrue(hasCard())

        val channel = manager.getNotificationChannel(LockNotificationManager.CHANNEL_ID)
        assertNotNull(channel)
        assertNull(manager.getNotificationChannel("lock_schedule_card_v1"))
        assertEquals(NotificationManager.IMPORTANCE_DEFAULT, channel.importance)

        coordinator.setMasterEnabled(app, false)
        LockNotificationManager.refresh(app)
        assertFalse(hasCard())
        assertTrue(prefs.syncEnabled)
        assertEquals("Focus now", prefs.lockCardMotto)

        coordinator.setMasterEnabled(app, true)
        assertTrue(hasCard())
    }

    @Test
    fun bannerStateAndPermissionRulesWork() {
        assertEquals(
            LockDisplayCoordinator.BannerState.HIDDEN,
            coordinator.resolveBannerState(masterEnabled = false, needsNotificationPermission = true, tipDismissed = false)
        )
        assertEquals(
            LockDisplayCoordinator.BannerState.NEEDS_NOTIFICATION_PERMISSION,
            coordinator.resolveBannerState(masterEnabled = true, needsNotificationPermission = true, tipDismissed = true)
        )
        assertEquals(
            LockDisplayCoordinator.BannerState.LOCK_NOTIF_TIP,
            coordinator.resolveBannerState(masterEnabled = true, needsNotificationPermission = false, tipDismissed = false)
        )
        assertEquals(
            LockDisplayCoordinator.BannerState.HIDDEN,
            coordinator.resolveBannerState(masterEnabled = true, needsNotificationPermission = false, tipDismissed = true)
        )
        assertFalse(coordinator.shouldRequestNotificationPermissionOnLaunch(false, 35, 33, false))
        assertTrue(coordinator.shouldRequestNotificationPermissionOnLaunch(true, 35, 33, false))
        assertFalse(coordinator.hasVisibleLockContent(2, 0, autoHideWhenAllDone = true))
        assertTrue(coordinator.hasVisibleLockContent(2, 0, autoHideWhenAllDone = false))
    }

    @Test
    fun widgetToggleWorksEvenWhenLockNotificationDisabled() {
        val db = ScheduleDbHelper.getInstance(app)
        val repo = ScheduleRepository(app)
        val today = LocalDate.now()
        val taskId = db.insertTask("Widget Task", "", false, today.toString())
        val task = db.getTaskById(taskId)!!
        val key = ScheduleDbHelper.taskSyncKey(task.syncId)
        coordinator.setMasterEnabled(app, false)

        val intent = Intent(app, NotificationActionReceiver::class.java).apply {
            action = NotificationActionReceiver.ACTION_WIDGET_TOGGLE_ITEM
            putExtra(NotificationActionReceiver.EXTRA_TARGET_DATE, today.toString())
            putExtra(NotificationActionReceiver.EXTRA_ITEM_KEY, key)
        }
        NotificationActionReceiver().onReceive(app, intent)
        assertTrue(repo.isTaskCompletedOnDate(task, today))
    }

    @Test
    fun bridgeUrlValidationEnforcesLanOrHttps() {
        assertTrue(LocalBridgeClient.validateBridgeUrl("http://127.0.0.1:18730").isSuccess)
        assertTrue(LocalBridgeClient.validateBridgeUrl("http://localhost:18730").isSuccess)
        assertTrue(LocalBridgeClient.validateBridgeUrl("http://10.11.45.73:18730/").isSuccess)
        assertTrue(LocalBridgeClient.validateBridgeUrl("http://192.168.1.20:18730").isSuccess)
        assertTrue(LocalBridgeClient.validateBridgeUrl("http://172.16.0.5:18730").isSuccess)
        assertTrue(LocalBridgeClient.validateBridgeUrl("https://relay.example.com").isSuccess)

        assertTrue(LocalBridgeClient.validateBridgeUrl("http://example.com:18730").isFailure)
        assertTrue(LocalBridgeClient.validateBridgeUrl("http://8.8.8.8:18730").isFailure)
        assertTrue(LocalBridgeClient.validateBridgeUrl("ftp://192.168.1.2:21").isFailure)
        assertTrue(LocalBridgeClient.validateBridgeUrl("http://127.0.0.1:18730?foo=1").isFailure)
    }

    @Test
    fun localBridgeClientRoundtripWorksAgainstLoopbackServer() {
        val server = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        val running = AtomicBoolean(true)
        var storedHead = ""
        var storedEtag = "\"rev1\""
        val worker = Thread {
            while (running.get()) {
                val sock = try {
                    server.accept()
                } catch (_: SocketException) {
                    break
                }
                sock.use { s ->
                    val reader = BufferedReader(InputStreamReader(s.getInputStream(), Charsets.UTF_8))
                    val requestLine = reader.readLine() ?: return@use
                    val headers = HashMap<String, String>()
                    var contentLength = 0
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isEmpty()) break
                        val idx = line.indexOf(':')
                        if (idx > 0) {
                            val k = line.substring(0, idx).trim().lowercase()
                            val v = line.substring(idx + 1).trim()
                            headers[k] = v
                            if (k == "content-length") contentLength = v.toIntOrNull() ?: 0
                        }
                    }
                    if (contentLength > 0) {
                        val buf = CharArray(contentLength)
                        var read = 0
                        while (read < contentLength) {
                            val n = reader.read(buf, read, contentLength - read)
                            if (n < 0) break
                            read += n
                        }
                    }
                    val path = requestLine.split(' ').getOrNull(1).orEmpty()
                    val out = s.getOutputStream()
                    fun writeResp(status: String, extraHeaders: String, body: ByteArray) {
                        val head = "HTTP/1.1 $status\r\nContent-Length: ${body.size}\r\nConnection: close\r\n$extraHeaders\r\n"
                        out.write(head.toByteArray(Charsets.UTF_8))
                        if (body.isNotEmpty()) out.write(body)
                        out.flush()
                    }
                    when (path) {
                        "/v1/pair" -> {
                            val body = """{"ok":true,"space_id":"space-1","token":"tok-abc","server_name":"TEST-PC"}""".toByteArray(Charsets.UTF_8)
                            writeResp("200 OK", "Content-Type: application/json\r\n", body)
                        }
                        "/v1/sync/head" -> {
                            if (headers["if-none-match"] == storedEtag) {
                                writeResp("304 Not Modified", "ETag: $storedEtag\r\n", ByteArray(0))
                            } else {
                                writeResp(
                                    "200 OK",
                                    "Content-Type: application/x-ndjson\r\nETag: $storedEtag\r\n",
                                    storedHead.toByteArray(Charsets.UTF_8)
                                )
                            }
                        }
                        "/v1/sync/ops" -> {
                            val line = """{"op_id":"op-1","v":1,"actor":"android-phone","type":"note.set","at":1000,"date":"2026-12-30","data":{"user_note":"ok"}}""" + "\n"
                            storedHead = line
                            storedEtag = "\"rev2\""
                            val escaped = line.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n")
                            val body = """{"ok":true,"rev":"rev2","accepted":1,"duplicates":0,"head_jsonl":"$escaped"}""".toByteArray(Charsets.UTF_8)
                            writeResp("200 OK", "Content-Type: application/json\r\n", body)
                        }
                        else -> writeResp("404 Not Found", "", ByteArray(0))
                    }
                }
            }
        }
        worker.isDaemon = true
        worker.start()

        val baseUrl = "http://127.0.0.1:${server.localPort}"
        try {
            val pair = LocalBridgeClient.pair(baseUrl, "123456", "dev-1", "TestPhone").getOrThrow()
            assertEquals("space-1", pair.spaceId)
            assertEquals("tok-abc", pair.token)

            val first = LocalBridgeClient.fetchHead(baseUrl, pair.token, pair.spaceId, null)
            assertTrue(first is BridgeFetchResult.Success)
            assertEquals("\"rev1\"", (first as BridgeFetchResult.Success).etag)

            val same = LocalBridgeClient.fetchHead(baseUrl, pair.token, pair.spaceId, "\"rev1\"")
            assertTrue(same is BridgeFetchResult.NotModified)

            val push = LocalBridgeClient.pushOps(
                baseUrl,
                pair.token,
                pair.spaceId,
                listOf("""{"op_id":"op-1","v":1,"actor":"android-phone","type":"note.set","at":1000,"date":"2026-12-30","data":{"user_note":"ok"}}""")
            )
            assertTrue(push.success)
            assertEquals(1, push.accepted)
            assertNotNull(push.headJsonl)
        } finally {
            running.set(false)
            runCatching { server.close() }
            worker.join(1_000)
        }
    }

    @Test
    fun bridgeOpSchemaPassesStrictSyncProtocolAndAppliesToDb() {
        val dateStr = LocalDate.now().toString()
        val jsonl = listOf(
            """{"op_id":"b-create-1","v":1,"actor":"antigravity","type":"task.create","at":1798640000100,"task_id":"task-single-1","date":"$dateStr","data":{"title":"Single Bridge Task","time_label":"09:00","is_daily":false,"start_date":"$dateStr","target_date":"$dateStr","sort_order":100}}""",
            """{"op_id":"b-create-2","v":1,"actor":"antigravity","type":"task.create","at":1798640000200,"task_id":"task-daily-1","date":"$dateStr","data":{"title":"Daily Bridge Habit","time_label":"21:00","is_daily":true,"start_date":"$dateStr","target_date":"$dateStr","sort_order":200}}""",
            """{"op_id":"b-comp-1","v":1,"actor":"android-phone","type":"completion.set","at":1798640000300,"task_id":"task-single-1","date":"$dateStr","data":{"done":true,"completed_at":1798640000300}}""",
            """{"op_id":"b-note-1","v":1,"actor":"android-phone","type":"note.set","at":1798640000400,"date":"$dateStr","data":{"user_note":"User diary line"}}""",
            """{"op_id":"b-sum-1","v":1,"actor":"antigravity","type":"summary.set","at":1798640000500,"date":"$dateStr","data":{"agent_summary":"Agent review line","agent_name":"Antigravity"}}"""
        ).joinToString("\n") + "\n"

        val parsed = SyncProtocol.validateJsonl(jsonl).getOrThrow()
        assertEquals(5, parsed.size)

        val db = ScheduleDbHelper.getInstance(app)
        val applied = db.applyRemoteOpsInTransaction(
            remoteOps = parsed.map { SyncOperation.fromParsedOp(it) },
            applyAgentSummary = true,
            applyNotes = true
        )
        assertEquals(5, applied)

        val repo = ScheduleRepository(app)
        val items = repo.loadTodayItems()
        val single = items.firstOrNull { it.title == "Single Bridge Task" }
        val daily = items.firstOrNull { it.title == "Daily Bridge Habit" }
        assertNotNull(single)
        assertNotNull(daily)
        assertTrue(single!!.isCompleted)
        assertFalse(daily!!.isCompleted)

        val note = repo.getDailyNote(LocalDate.now())
        assertEquals("User diary line", note.userNote)
        assertEquals("Agent review line", note.agentSummary)
        assertEquals("Antigravity", note.agentName)
    }

    @Test
    fun keepAliveServiceUsesSingleNotificationIdAndStopsOnDisable() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        PrefsStore(app).hasSeeded = true
        val db = ScheduleDbHelper.getInstance(app)
        val today = LocalDate.now().toString()
        val taskId = db.insertTask("KeepAlive Task", "22:00", false, today)
        val task = db.getTaskById(taskId)!!
        val key = ScheduleDbHelper.taskSyncKey(task.syncId)

        assertTrue(LockNotificationManager.shouldKeepAlive(app))

        val controller = Robolectric.buildService(LockCardKeepAliveService::class.java).create().startCommand(0, 1)
        try {
            assertTrue(LockCardKeepAliveService.isRunning)
            val activeIds = manager.activeNotifications.map { it.id }.toSet()
            assertEquals(setOf(LockNotificationManager.NOTIFICATION_ID), activeIds)

            // Disable master switch -> stops cleanly and removes notification.
            coordinator.setMasterEnabled(app, false)
            assertFalse(LockNotificationManager.shouldKeepAlive(app))
            assertFalse(manager.activeNotifications.any { it.id == LockNotificationManager.NOTIFICATION_ID })

            // Re-enable and mark all tasks done -> shouldKeepAlive becomes false when autoHide is on.
            coordinator.setMasterEnabled(app, true)
            assertTrue(LockNotificationManager.shouldKeepAlive(app))
            db.setCompleted(key, today, true, task.title, task.timeLabel)
            assertFalse(LockNotificationManager.shouldKeepAlive(app))
        } finally {
            controller.destroy()
        }
        assertFalse(LockCardKeepAliveService.isRunning)
    }

    @Test
    fun keepAliveDisplayTransitionsRefreshOnLockAndIgnoreSameState() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        PrefsStore(app).hasSeeded = true
        val db = ScheduleDbHelper.getInstance(app)
        db.insertTask("Display Test Task", "23:15", false, LocalDate.now().toString())

        val keyguard = app.getSystemService(KeyguardManager::class.java)!!
        val display = app.getSystemService(DisplayManager::class.java)!!.getDisplay(Display.DEFAULT_DISPLAY)!!
        val looper = shadowOf(Looper.getMainLooper())

        val controller = Robolectric.buildService(LockCardKeepAliveService::class.java).create().startCommand(0, 1)
        val service = controller.get()
        try {
            // Ensure deterministic baseline in STATE_ON.
            shadowOf(display).setState(Display.STATE_ON)
            service.handleDisplayStateChanged(Display.STATE_ON)
            service.refreshCountForTest = 0

            // 1. Repeated STATE_ON (LTPO refresh rate / brightness churn) must be ignored.
            service.handleDisplayStateChanged(Display.STATE_ON)
            assertEquals(0, service.refreshCountForTest)

            // 2. STATE_ON -> STATE_OFF while locked triggers immediate refresh + 650ms confirm refresh.
            shadowOf(keyguard).setKeyguardLocked(true)
            shadowOf(display).setState(Display.STATE_OFF)
            service.handleDisplayStateChanged(Display.STATE_OFF)
            assertEquals(1, service.refreshCountForTest)

            looper.idleFor(Duration.ofMillis(700))
            assertEquals(2, service.refreshCountForTest)

            // 3. STATE_OFF -> STATE_DOZE (still non-ON) must NOT trigger an extra refresh.
            shadowOf(display).setState(Display.STATE_DOZE)
            service.handleDisplayStateChanged(Display.STATE_DOZE)
            assertEquals(2, service.refreshCountForTest)

            // 4. Advance past 1500ms debounce, wake while locked -> refreshes once.
            ShadowSystemClock.advanceBy(Duration.ofMillis(1600))
            shadowOf(display).setState(Display.STATE_ON)
            service.handleDisplayStateChanged(Display.STATE_ON)
            assertEquals(3, service.refreshCountForTest)

            // 5. Unlocked STATE_ON -> STATE_OFF then quick wake within 200ms cancels delayed confirmation.
            shadowOf(keyguard).setKeyguardLocked(false)
            shadowOf(display).setState(Display.STATE_OFF)
            service.handleDisplayStateChanged(Display.STATE_OFF)
            assertEquals(4, service.refreshCountForTest)

            looper.idleFor(Duration.ofMillis(200))
            shadowOf(display).setState(Display.STATE_ON)
            service.handleDisplayStateChanged(Display.STATE_ON)
            looper.idleFor(Duration.ofMillis(6000))
            assertEquals(4, service.refreshCountForTest)

            // 6. Disabling master switch removes notification and leaves no stale re-post.
            coordinator.setMasterEnabled(app, false)
            looper.idleFor(Duration.ofMillis(6000))
            assertFalse(manager.activeNotifications.any { it.id == LockNotificationManager.NOTIFICATION_ID })
        } finally {
            controller.destroy()
        }
    }
}
