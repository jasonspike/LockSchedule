package com.spike.lockschedule

import com.spike.lockschedule.data.PrefsStore
import com.spike.lockschedule.data.ScheduleDbHelper
import com.spike.lockschedule.sync.SyncEngine
import com.spike.lockschedule.sync.SyncOperation
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import com.spike.lockschedule.sync.GitHubHttpResponse
import com.spike.lockschedule.sync.GitHubHttpTransport
import com.spike.lockschedule.sync.GitHubApiClient
import java.net.SocketTimeoutException
import java.security.MessageDigest
import java.util.Base64

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class OfflineTest : DatabaseTest() {
    private val app get() = RuntimeEnvironment.getApplication()
    private val db get() = ScheduleDbHelper.getInstance(app)
    private val prefs get() = PrefsStore(app)
    private val cases = JSONArray(checkNotNull(javaClass.getResourceAsStream("/sync-cases.json"))
        .bufferedReader().use { it.readText() })
    private val writes = mutableListOf<JSONObject>()
    private var code = 200
    private var conflict = false
    private var timeoutAfterCommit = false
    private var response = cases.getJSONObject(0).getJSONObject("response")

    @Before fun setup() {
        prefs.apply {
            syncEnabled = true
            syncRepo = "test/repo"
            syncTasksEnabled = true
            hasSeededSyncBootstrap = true
            lastSyncAt = 1L
        }
        db.insertTask("Local", "", false, "2026-12-30")
    }

    private fun raw(obj: JSONObject) = Base64.getMimeDecoder().decode(obj.getString("content"))
    private fun contents(bytes: ByteArray): JSONObject {
        val sha = MessageDigest.getInstance("SHA-1")
            .digest("blob ${bytes.size}\u0000".toByteArray() + bytes)
            .joinToString("") { "%02x".format(it) }
        return JSONObject().put("type", "file").put("size", bytes.size).put("sha", sha)
            .put("encoding", "base64").put("content", Base64.getEncoder().encodeToString(bytes))
    }

    private val client = GitHubApiClient(object : GitHubHttpTransport {
        override fun execute(url: String, method: String, token: String, headers: Map<String, String>,
                             bodyUtf8: ByteArray?, readTimeoutMs: Int): GitHubHttpResponse {
            if (method == "GET") return GitHubHttpResponse(code, bodyStream = response.toString().byteInputStream())
            check(method == "PUT")
            val payload = JSONObject(String(checkNotNull(bodyUtf8)))
            writes.add(payload)
            if (conflict) {
                conflict = false
                response = contents(raw(response) + "\n".toByteArray())
                return GitHubHttpResponse(409, bodyStream = "".byteInputStream())
            }
            response = contents(raw(payload))
            if (timeoutAfterCommit) throw SocketTimeoutException()
            val reply = JSONObject().put("content", response).toString()
            return GitHubHttpResponse(200, bodyStream = reply.byteInputStream())
        }
    })

    private fun sync() = SyncEngine.syncWithClient(app, "fake-token", client)
    private fun pending() = checkNotNull(SyncOperation.fromJsonLine(db.getPendingOutboxLines().single()))

    @Test fun sharedCasesValidateBeforeApplyingOrConfirming() {
        for (i in 0 until cases.length()) {
            val case = cases.getJSONObject(i)
            val name = case.getString("name")
            response = case.getJSONObject("response")
            val original = response
            writes.clear()
            val pending = pending()
            val result = sync()
            if (case.getBoolean("writable")) {
                assertTrue("$name ${result.message}", result.success)
                assertEquals(0, db.getPendingOutboxCount())
                val put = writes.single()
                assertEquals(original.getString("sha"), put.getString("sha"))
                assertTrue(String(raw(put)).startsWith(String(raw(original))))
                db.insertTask("Next $i", "", false, "2026-12-30")
            } else {
                assertFalse(name, result.success)
                assertTrue(name, writes.isEmpty())
                assertEquals(name, pending.opId, pending().opId)
            }
        }
    }

    @Test fun badTailCannotApplyValidPrefixOrConfirmIt() {
        val pending = pending()
        response = contents(raw(response) + "\n${pending.toJsonLine()}\n{".toByteArray())
        assertFalse(sync().success)
        assertTrue(writes.isEmpty())
        assertNull(db.getTaskBySyncId("task-1"))
        assertEquals(pending.opId, pending().opId)
    }

    @Test fun missingFileDoesNotRecreatePairedLog() {
        code = 404
        assertFalse(sync().success)
        assertTrue(writes.isEmpty())
        assertEquals(1, db.getPendingOutboxCount())
    }

    @Test fun conflictRereadsAndTimeoutPreservesOneCopy() {
        conflict = true
        timeoutAfterCommit = true
        val opId = pending().opId
        sync()
        timeoutAfterCommit = false
        assertTrue(sync().success)
        assertEquals(0, db.getPendingOutboxCount())
        assertEquals(2, writes.size)
        assertNotEquals(writes[0].getString("sha"), writes[1].getString("sha"))
        assertEquals(1, String(raw(response)).lineSequence()
            .mapNotNull { SyncOperation.fromJsonLine(it) }.count { it.opId == opId })
    }

    @Test fun replayHistoryAndBootstrapOnlyOnce() {
        val day = "2026-12-30"
        prefs.hasSeededSyncBootstrap = false
        prefs.syncNotesEnabled = true
        val id = db.insertTask("Reading", "12:30", true, day, syncId = "history")
        db.setCompleted("task:history", day, true, "Reading")
        db.saveUserNote(day, "Test")
        db.archiveTask(id, "2026-12-31")
        assertTrue(sync().message, db.getPendingOutboxCount() == 0)
        assertTrue(sync().success)
        assertEquals(1, writes.size)
        val ops = String(raw(response)).lineSequence().filter { it.isNotBlank() }
            .map { checkNotNull(SyncOperation.fromJsonLine(it)) }.toList()
        assertEquals(ops.size, ops.distinctBy { it.opId }.size)
        assertTrue(ops.map { it.type }.containsAll(listOf("task.create", "task.archive", "completion.set", "note.set")))
        assertEquals("阅读", db.getTaskBySyncId("task-1")?.title)
    }

    @Test fun sameIdDifferentPayloadIsNotAcknowledged() {
        val op = pending()
        response = contents(op.copy(taskId = "different").toJsonLine().toByteArray())
        assertFalse(sync().success)
        assertEquals(op.opId, pending().opId)
        assertTrue(writes.isEmpty())
    }

    @Test fun explicitInitializationIsRequired() {
        prefs.lastSyncAt = 0L
        code = 404
        assertFalse(sync().success)
        assertTrue(writes.isEmpty())
        assertTrue(SyncEngine.syncWithClient(app, "fake-token", client, true).success)
        assertFalse(writes.single().has("sha"))
        db.insertTask("Next", "", false, "2026-12-30")
        assertFalse(SyncEngine.syncWithClient(app, "fake-token", client, true).success)
        assertEquals(1, writes.size)
    }

    @Test fun readOnlyExportRequiresThePinnedBytes() {
        val bytes = raw(response) + ByteArray(1_300_000 - raw(response).size) { 32 }
        val sha = contents(bytes).getString("sha")
        response = contents(bytes).put("encoding", "none").put("content", "")
        val result = sync()
        assertFalse(result.success)
        assertTrue(writes.isEmpty())
        assertEquals(sha, result.oversizedInfo?.sha)
        val export = GitHubApiClient(object : GitHubHttpTransport {
            override fun execute(url: String, method: String, token: String, headers: Map<String, String>,
                                 bodyUtf8: ByteArray?, readTimeoutMs: Int): GitHubHttpResponse {
                assertEquals("GET", method)
                assertTrue(url.endsWith("/git/blobs/" + sha))
                assertEquals("application/vnd.github.raw+json", headers["Accept"])
                return GitHubHttpResponse(200, bodyStream = bytes.inputStream())
            }
        })
        fun download() = java.io.File.createTempFile("out", ".jsonl", app.cacheDir).let { file ->
            export.exportBlobToFile("test/repo", sha, "fake", bytes.size.toLong(), file) to file
        }
        val (ok, file) = download()
        assertTrue(ok is com.spike.lockschedule.sync.BlobFetchResult.Success)
        assertArrayEquals(bytes, file.readBytes())
        bytes[0] = 0
        assertTrue(download().first is com.spike.lockschedule.sync.BlobFetchResult.Error)
        assertEquals(1, db.getPendingOutboxCount())
    }

    @Test fun appendWouldCrossSizeLimit() {
        response = contents(String(raw(response)).padEnd(1024 * 1024 - 20).toByteArray())
        assertFalse(sync().success)
        assertTrue(writes.isEmpty())
        assertEquals(1, db.getPendingOutboxCount())
    }
}
