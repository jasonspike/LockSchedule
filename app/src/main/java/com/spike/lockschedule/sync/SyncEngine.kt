package com.spike.lockschedule.sync

import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.util.Base64
import com.spike.lockschedule.data.PrefsStore
import com.spike.lockschedule.data.ScheduleDbHelper
import com.spike.lockschedule.notification.LockNotificationManager
import com.spike.lockschedule.notification.NotificationActionReceiver
import com.spike.lockschedule.security.TokenStore
import org.json.JSONObject
import java.util.concurrent.Executors

data class SyncResult(
    val success: Boolean,
    val pulledCount: Int = 0,
    val pushedCount: Int = 0,
    val message: String = "",
    val shouldRetry: Boolean = false
)

data class PairingConfig(
    val repo: String,
    val branch: String,
    val path: String
)

object SyncEngine {
    private val syncLock = Any()
    private val asyncExecutor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())
    private const val MAX_CONFLICT_RETRIES = 4

    fun parsePairingConfig(raw: String): Result<PairingConfig> {
        val trimmed = raw.trim()
        if (!trimmed.startsWith("LS2:")) {
            return Result.failure(IllegalArgumentException("配置串应以 LS2: 开头"))
        }
        return try {
            val b64 = trimmed.removePrefix("LS2:").trim()
            val jsonStr = String(Base64.decode(b64, Base64.DEFAULT), Charsets.UTF_8)
            val obj = JSONObject(jsonStr)
            val repo = obj.optString("repo", "").trim()
            val branch = obj.optString("branch", "main").trim().ifBlank { "main" }
            val path = obj.optString("path", "sync/head.jsonl").trim().ifBlank { "sync/head.jsonl" }
            if (!GitHubSyncClient.isValidRepo(repo)) {
                return Result.failure(IllegalArgumentException("无效仓库名称：$repo"))
            }
            if (!GitHubSyncClient.isValidPath(path)) {
                return Result.failure(IllegalArgumentException("无效同步路径：$path"))
            }
            Result.success(PairingConfig(repo = repo, branch = branch, path = path))
        } catch (e: Exception) {
            Result.failure(IllegalArgumentException("配置串解析失败"))
        }
    }

    fun syncAsync(context: Context, onComplete: (SyncResult) -> Unit) {
        val appCtx = context.applicationContext
        asyncExecutor.execute {
            val result = syncBlocking(appCtx)
            mainHandler.post { onComplete(result) }
        }
    }

    fun syncBlocking(context: Context): SyncResult = synchronized(syncLock) {
        val appCtx = context.applicationContext
        val prefs = PrefsStore(appCtx)
        if (!prefs.syncEnabled) {
            return SyncResult(success = false, message = "未开启云同步")
        }
        val repo = prefs.syncRepo
        val branch = prefs.syncBranch
        val path = prefs.syncPath
        val token = TokenStore.getToken(appCtx)
        if (repo.isBlank() || token.isNullOrBlank()) {
            return fail(prefs, "缺少仓库配置或 Token", shouldRetry = false)
        }

        val db = ScheduleDbHelper.getInstance(appCtx)
        db.enqueueBootstrapOpsIfNeeded(prefs)

        var totalPulled = 0
        var totalPushed = 0

        for (attempt in 0 until MAX_CONFLICT_RETRIES) {
            val allPending = db.getPendingOutboxOps()
            val filteredPending = allPending.filter { op ->
                when (op.type) {
                    SyncOperation.TYPE_NOTE_SET -> prefs.syncNotesEnabled
                    SyncOperation.TYPE_TASK_CREATE,
                    SyncOperation.TYPE_TASK_PATCH,
                    SyncOperation.TYPE_TASK_ARCHIVE,
                    SyncOperation.TYPE_TASK_RESTORE,
                    SyncOperation.TYPE_COMPLETION_SET -> prefs.syncTasksEnabled
                    else -> false
                }
            }

            // Only use conditional If-None-Match when we have nothing to upload
            val etag = if (filteredPending.isEmpty()) prefs.syncEtag.ifBlank { null } else null
            val fetch = GitHubSyncClient.fetchFile(repo, branch, path, token, etag)

            val remoteSha: String?
            val remoteEtag: String
            val remoteText: String

            when (fetch) {
                is FetchResult.NotModified -> {
                    prefs.lastSyncAt = System.currentTimeMillis()
                    prefs.lastSyncError = ""
                    return SyncResult(success = true, pulledCount = totalPulled, pushedCount = totalPushed, message = "已是最新")
                }
                is FetchResult.Missing -> {
                    // Safety guard: never recreate & overwrite an already-paired repo that suddenly returns 404
                    if (prefs.lastSyncAt > 0L) {
                        return fail(prefs, "远端同步文件不存在或无访问权限 (404)", shouldRetry = false)
                    }
                    remoteSha = null
                    remoteEtag = ""
                    remoteText = ""
                }
                is FetchResult.Content -> {
                    remoteSha = fetch.sha
                    remoteEtag = fetch.etag
                    remoteText = fetch.text
                }
                is FetchResult.Error -> {
                    val retry = fetch.httpCode < 0 || fetch.httpCode >= 500 || fetch.httpCode == 429
                    return fail(prefs, fetch.message, shouldRetry = retry)
                }
            }

            val remoteOps = remoteText.lineSequence()
                .mapNotNull { SyncOperation.fromJsonLine(it) }
                .toList()
            val remoteOpIds = remoteOps.map { it.opId }.toSet()

            // Apply unseen remote operations locally
            val applied = db.applyRemoteOpsInTransaction(
                remoteOps = remoteOps,
                applyAgentSummary = prefs.syncAgentSummaryEnabled,
                applyNotes = prefs.syncNotesEnabled
            )
            totalPulled += applied

            // Confirm any pending ops already present remotely (e.g. previous PUT succeeded before timeout)
            val alreadyRemoteIds = filteredPending.filter { remoteOpIds.contains(it.opId) }.map { it.opId }
            if (alreadyRemoteIds.isNotEmpty()) {
                db.confirmOutboxOps(alreadyRemoteIds)
            }

            val toUpload = filteredPending.filter { !remoteOpIds.contains(it.opId) }
            if (toUpload.isEmpty()) {
                prefs.lastSyncAt = System.currentTimeMillis()
                prefs.lastSyncError = ""
                if (remoteEtag.isNotBlank()) prefs.syncEtag = remoteEtag
                if (applied > 0) notifyChanged(appCtx)
                return SyncResult(success = true, pulledCount = totalPulled, pushedCount = totalPushed, message = "同步完成")
            }

            val sb = StringBuilder()
            if (remoteText.isNotEmpty()) {
                sb.append(remoteText)
                if (!remoteText.endsWith("\n")) sb.append('\n')
            }
            for (op in toUpload) {
                sb.append(op.toJsonLine()).append('\n')
            }

            val commitMsg = "sync: +${toUpload.size} ops from ${SyncOperation.ACTOR_PHONE}"
            when (val put = GitHubSyncClient.putFile(repo, branch, path, token, sb.toString(), remoteSha, commitMsg)) {
                is PutResult.Success -> {
                    db.confirmOutboxOps(toUpload.map { it.opId })
                    totalPushed += toUpload.size
                    prefs.lastSyncAt = System.currentTimeMillis()
                    prefs.lastSyncError = ""
                    prefs.syncEtag = "" // Next empty fetch refreshes ETag
                    if (applied > 0) notifyChanged(appCtx)
                    return SyncResult(
                        success = true,
                        pulledCount = totalPulled,
                        pushedCount = totalPushed,
                        message = "同步完成"
                    )
                }
                is PutResult.Conflict -> {
                    if (attempt < MAX_CONFLICT_RETRIES - 1) {
                        val jitter = 250L + (Math.random() * 350L).toLong()
                        runCatching { Thread.sleep(jitter) }
                        continue
                    }
                    return fail(prefs, "远端并发写入冲突，请稍后重试", shouldRetry = true)
                }
                is PutResult.Error -> {
                    val retry = put.httpCode < 0 || put.httpCode >= 500 || put.httpCode == 429
                    return fail(prefs, put.message, shouldRetry = retry)
                }
            }
        }

        return fail(prefs, "同步重试次数超限", shouldRetry = true)
    }

    private fun fail(prefs: PrefsStore, msg: String, shouldRetry: Boolean): SyncResult {
        prefs.lastSyncError = msg
        return SyncResult(success = false, message = msg, shouldRetry = shouldRetry)
    }

    private fun notifyChanged(context: Context) {
        LockNotificationManager.refresh(context)
        val intent = Intent(NotificationActionReceiver.ACTION_DATA_CHANGED).apply {
            setPackage(context.packageName)
        }
        context.sendBroadcast(intent)
    }
}
