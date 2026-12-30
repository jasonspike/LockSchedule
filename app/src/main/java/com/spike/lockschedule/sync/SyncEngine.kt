package com.spike.lockschedule.sync

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.DocumentsContract
import com.spike.lockschedule.data.PrefsStore
import com.spike.lockschedule.data.ScheduleDbHelper
import com.spike.lockschedule.lockscreen.LockDisplayCoordinator
import com.spike.lockschedule.notification.NotificationActionReceiver
import com.spike.lockschedule.security.TokenStore
import java.io.File
import java.io.FileInputStream
import java.util.concurrent.Executors

enum class SyncStatus {
    OK,
    UP_TO_DATE,
    DISABLED,
    CONFIG_MISSING,
    VALIDATION_FAILED,
    OVERSIZED_READ_ONLY,
    NEEDS_INIT,
    PAIRED_REMOTE_MISSING,
    CONFLICT_EXHAUSTED,
    REMOTE_ERROR
}

data class OversizedInfo(
    val repo: String,
    val branch: String,
    val path: String,
    val sha: String,
    val size: Long,
    val reason: String,
    val detectedAt: Long
) {
    val hasRemoteBlob: Boolean get() = GitSha1.isValidSha40(sha)
}

data class SyncResult(
    val success: Boolean,
    val pulledCount: Int = 0,
    val pushedCount: Int = 0,
    val message: String = "",
    val shouldRetry: Boolean = false,
    val status: SyncStatus = if (success) SyncStatus.OK else SyncStatus.REMOTE_ERROR,
    val oversizedInfo: OversizedInfo? = null
)

data class BlobExportResult(
    val success: Boolean,
    val sha: String = "",
    val size: Long = 0L,
    val utf8Valid: Boolean = true,
    val message: String = ""
)

data class PairingConfig(
    val repo: String,
    val branch: String,
    val path: String
)

data class SyncSettingsSnapshot(
    val enabled: Boolean,
    val repo: String,
    val branch: String,
    val path: String,
    val tokenPresent: Boolean,
    val syncTasksEnabled: Boolean,
    val syncNotesEnabled: Boolean,
    val syncAgentSummaryEnabled: Boolean,
    val syncEtag: String,
    val syncEtagScope: String,
    val lastSyncAt: Long,
    val lastSyncError: String,
    val pairedScope: String,
    val oversizedScope: String,
    val oversizedSha: String
) {
    val scope: String get() = "$repo|$branch|$path"
    val isPaired: Boolean
        get() = lastSyncAt > 0L || (pairedScope.isNotBlank() && pairedScope == scope)
}

interface SyncStateStore {
    fun snapshot(): SyncSettingsSnapshot
    fun markObserved(scope: String)
    fun markSynced(scope: String, etag: String, syncedAt: Long)
    fun markError(message: String, clearEtag: Boolean = false)
    fun markOversized(info: OversizedInfo, message: String)
    fun clearOversized()
}

interface SyncQueueStore {
    fun enqueueBootstrapOpsIfNeeded()
    fun getAllPendingRawLines(): List<String>
    fun applyRemoteOpsInTransaction(
        remoteOps: List<ParsedSyncOp>,
        applyAgentSummary: Boolean,
        applyNotes: Boolean
    ): Int
    fun confirmOutboxOps(opIds: Collection<String>)
}

interface SyncRemoteClient {
    fun fetchFile(
        repo: String,
        branch: String,
        path: String,
        token: String,
        etag: String?
    ): FetchResult

    fun putFile(
        repo: String,
        branch: String,
        path: String,
        token: String,
        contentUtf8: String,
        expectedSha: String?,
        commitMessage: String
    ): PutResult
}

/**
 * Pure-JVM orchestrator for LockSchedule JSONL v1 sync.
 * Validates every remote response and every pending op before applying, confirming, or issuing PUT.
 */
class SyncEngineCore(
    private val stateStore: SyncStateStore,
    private val queueStore: SyncQueueStore,
    private val remote: SyncRemoteClient,
    private val onDataChanged: () -> Unit = {},
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val sleep: (Long) -> Unit = { ms -> runCatching { Thread.sleep(ms) } },
    private val random: () -> Double = { Math.random() },
    private val maxConflictRetries: Int = DEFAULT_MAX_CONFLICT_RETRIES
) {
    fun sync(token: String?, allowInitializeRemote: Boolean = false): SyncResult {
        val initial = stateStore.snapshot()
        if (!initial.enabled) {
            return SyncResult(
                success = false,
                message = "未开启云同步",
                shouldRetry = false,
                status = SyncStatus.DISABLED
            )
        }
        if (initial.repo.isBlank() || token.isNullOrBlank() || !initial.tokenPresent) {
            return fail(
                message = "缺少仓库配置或 Token",
                status = SyncStatus.CONFIG_MISSING,
                shouldRetry = false,
                clearEtag = false
            )
        }
        if (!SyncProtocol.isValidRepo(initial.repo) ||
            !SyncProtocol.isValidBranch(initial.branch) ||
            !SyncProtocol.isValidPath(initial.path)
        ) {
            return fail(
                message = "同步仓库、分支或路径配置无效",
                status = SyncStatus.CONFIG_MISSING,
                shouldRetry = false,
                clearEtag = true
            )
        }

        queueStore.enqueueBootstrapOpsIfNeeded()

        var totalPulled = 0
        var totalPushed = 0

        for (attempt in 0 until maxConflictRetries.coerceAtLeast(1)) {
            val state = stateStore.snapshot()
            if (!state.enabled || state.scope != initial.scope) {
                return SyncResult(false, message = "同步设置已更改，请重新同步")
            }
            val pendingResult = validateAndDedupePending(queueStore.getAllPendingRawLines())
            if (pendingResult.isFailure) {
                return fail(
                    message = "本地待上传队列校验失败，已中止写入并保留队列（${pendingResult.exceptionOrNull()?.message ?: "格式异常"}）",
                    status = SyncStatus.VALIDATION_FAILED,
                    shouldRetry = false,
                    clearEtag = false
                )
            }
            val allPending = pendingResult.getOrThrow()
            val allPendingIds = allPending.map { it.opId }.toSet()
            val filteredPending = allPending.filter { op ->
                when (op.type) {
                    SyncProtocol.TYPE_NOTE_SET -> state.syncNotesEnabled
                    SyncProtocol.TYPE_TASK_CREATE,
                    SyncProtocol.TYPE_TASK_PATCH,
                    SyncProtocol.TYPE_TASK_ARCHIVE,
                    SyncProtocol.TYPE_TASK_RESTORE,
                    SyncProtocol.TYPE_COMPLETION_SET -> state.syncTasksEnabled
                    else -> false
                }
            }

            // Only use conditional If-None-Match when clean, paired, same scope, no pending upload, and no active error/oversized state
            val etag = if (
                filteredPending.isEmpty() &&
                state.isPaired &&
                state.syncEtag.isNotBlank() &&
                state.syncEtagScope == state.scope &&
                state.lastSyncError.isBlank() &&
                state.oversizedScope != state.scope
            ) {
                state.syncEtag
            } else {
                null
            }

            val fetch = remote.fetchFile(state.repo, state.branch, state.path, token, etag)

            val current = stateStore.snapshot()
            if (!current.enabled || current.scope != state.scope ||
                current.syncNotesEnabled != state.syncNotesEnabled || current.syncTasksEnabled != state.syncTasksEnabled ||
                current.syncAgentSummaryEnabled != state.syncAgentSummaryEnabled) {
                return SyncResult(false, message = "同步设置已更改，请重新同步")
            }
            // A confirmed existing file must never be recreated on a later 404, even after an unsuccessful PUT.
            if (fetch is FetchResult.Content || fetch is FetchResult.Oversized) stateStore.markObserved(state.scope)
            val remoteSha: String?
            val remoteEtag: String
            val remoteText: String
            val remoteByteLen: Long
            val remoteOps: List<ParsedSyncOp>

            when (fetch) {
                is FetchResult.NotModified -> {
                    if (etag == null) {
                        return fail(
                            message = "远端返回异常 304 响应，已中止并保留队列",
                            status = SyncStatus.REMOTE_ERROR,
                            shouldRetry = false,
                            clearEtag = true
                        )
                    }
                    stateStore.clearOversized()
                    stateStore.markSynced(state.scope, etag, clock())
                    return SyncResult(
                        success = true,
                        pulledCount = totalPulled,
                        pushedCount = totalPushed,
                        message = "已是最新",
                        shouldRetry = false,
                        status = SyncStatus.UP_TO_DATE
                    )
                }
                is FetchResult.Missing -> {
                    if (state.isPaired) {
                        return fail(
                            message = "远端同步文件不存在或无访问权限 (404)，已拒绝覆盖并保留本地待上传队列",
                            status = SyncStatus.PAIRED_REMOTE_MISSING,
                            shouldRetry = false,
                            clearEtag = true
                        )
                    }
                    if (!allowInitializeRemote) {
                        return fail(
                            message = "远端同步文件尚未创建 (404)，请在云同步设置中明确确认初始化后再写入",
                            status = SyncStatus.NEEDS_INIT,
                            shouldRetry = false,
                            clearEtag = true
                        )
                    }
                    remoteSha = null
                    remoteEtag = ""
                    remoteText = ""
                    remoteByteLen = 0L
                    remoteOps = emptyList()
                }
                is FetchResult.Oversized -> {
                    val info = OversizedInfo(
                        repo = state.repo,
                        branch = state.branch,
                        path = state.path,
                        sha = fetch.sha,
                        size = fetch.size,
                        reason = SyncProtocol.REASON_REMOTE_OVERSIZED,
                        detectedAt = clock()
                    )
                    val msg = "远端同步文件超过 1 MiB（${SyncProtocol.formatSizeBytes(fetch.size)}），已切换为只读保护并禁写；请按当前 Blob SHA 导出旧原文并保留原件归档"
                    stateStore.markOversized(info, msg)
                    return SyncResult(
                        success = false,
                        pulledCount = totalPulled,
                        pushedCount = totalPushed,
                        message = msg,
                        shouldRetry = false,
                        status = SyncStatus.OVERSIZED_READ_ONLY,
                        oversizedInfo = info
                    )
                }
                is FetchResult.Error -> {
                    val status = when (fetch.httpCode) {
                        GitHubApiClient.HTTP_CODE_CONFIG_INVALID -> SyncStatus.CONFIG_MISSING
                        GitHubApiClient.HTTP_CODE_INVALID_RESPONSE -> SyncStatus.VALIDATION_FAILED
                        else -> SyncStatus.REMOTE_ERROR
                    }
                    val retry = fetch.httpCode == GitHubApiClient.HTTP_CODE_NETWORK_ERROR ||
                        fetch.httpCode >= 500 ||
                        fetch.httpCode == 429
                    return fail(
                        message = fetch.message,
                        status = status,
                        shouldRetry = retry,
                        clearEtag = (status == SyncStatus.VALIDATION_FAILED)
                    )
                }
                is FetchResult.Content -> {
                    if (!GitSha1.isValidSha40(fetch.sha)) {
                        return fail(
                            message = "远端文件 sha 不是 40 位小写十六进制，已中止并保留队列",
                            status = SyncStatus.VALIDATION_FAILED,
                            shouldRetry = false,
                            clearEtag = true
                        )
                    }
                    val actualBytes = fetch.text.toByteArray(Charsets.UTF_8).size.toLong()
                    if (fetch.byteLength < 0L || actualBytes != fetch.byteLength) {
                        return fail(
                            message = "远端文件字节长度校验不一致，已中止并保留队列",
                            status = SyncStatus.VALIDATION_FAILED,
                            shouldRetry = false,
                            clearEtag = true
                        )
                    }
                    if (actualBytes > SyncProtocol.MAX_SYNC_FILE_BYTES) {
                        val info = OversizedInfo(
                            repo = state.repo,
                            branch = state.branch,
                            path = state.path,
                            sha = fetch.sha,
                            size = actualBytes,
                            reason = SyncProtocol.REASON_REMOTE_OVERSIZED,
                            detectedAt = clock()
                        )
                        val msg = "远端同步文件超过 1 MiB（${SyncProtocol.formatSizeBytes(actualBytes)}），已切换为只读保护并禁写；请按当前 Blob SHA 导出旧原文并保留原件归档"
                        stateStore.markOversized(info, msg)
                        return SyncResult(
                            success = false,
                            pulledCount = totalPulled,
                            pushedCount = totalPushed,
                            message = msg,
                            shouldRetry = false,
                            status = SyncStatus.OVERSIZED_READ_ONLY,
                            oversizedInfo = info
                        )
                    }
                    val parsedRemote = SyncProtocol.validateJsonl(fetch.text)
                    if (parsedRemote.isFailure) {
                        val reason = parsedRemote.exceptionOrNull()?.message ?: "结构异常"
                        return fail(
                            message = "远端 JSONL 校验失败（$reason），已中止写入并保留本地队列",
                            status = SyncStatus.VALIDATION_FAILED,
                            shouldRetry = false,
                            clearEtag = true
                        )
                    }
                    remoteSha = fetch.sha
                    remoteEtag = fetch.etag
                    remoteText = fetch.text
                    remoteByteLen = actualBytes
                    remoteOps = parsedRemote.getOrThrow()
                }
            }

            val byId = remoteOps.associateBy { it.opId }
            if (allPending.any { local -> byId[local.opId]?.semanticallyEquals(local) == false }) {
                return fail("相同操作 ID 对应不同内容，已保留待发记录", SyncStatus.VALIDATION_FAILED, false, true)
            }
            val remoteOpIds = byId.keys
            val toUpload = filteredPending.filter { it.opId !in remoteOpIds }
            val alreadyRemoteIds = filteredPending.filter { it.opId in remoteOpIds }.map { it.opId }
            // Never re-apply locally originated outbox ops back on top of newer local edits during timeout retries
            val remoteOpsToApply = remoteOps.filter { it.opId !in allPendingIds }

            val pendingPayloadBytes: ByteArray? = if (toUpload.isNotEmpty() || remoteSha == null) {
                val built = SyncProtocol.buildAppendPayload(remoteText, toUpload)
                if (built.isFailure) {
                    return fail(
                        message = built.exceptionOrNull()?.message ?: "待上传数据构造失败，已保留队列",
                        status = SyncStatus.VALIDATION_FAILED,
                        shouldRetry = false,
                        clearEtag = false
                    )
                }
                val bytes = built.getOrThrow()
                if (bytes.size.toLong() > SyncProtocol.MAX_SYNC_FILE_BYTES) {
                    val info = OversizedInfo(
                        repo = state.repo,
                        branch = state.branch,
                        path = state.path,
                        sha = remoteSha.orEmpty(),
                        size = remoteByteLen,
                        reason = SyncProtocol.REASON_APPEND_WOULD_EXCEED,
                        detectedAt = clock()
                    )
                    val msg = if (info.hasRemoteBlob) {
                        "追加待上传记录后将超过 1 MiB（当前 ${SyncProtocol.formatSizeBytes(remoteByteLen)}，预计 ${SyncProtocol.formatSizeBytes(bytes.size.toLong())}），已禁写并保留队列；请先导出旧原文并保留原件归档"
                    } else {
                        "本地待上传记录超过 1 MiB（预计 ${SyncProtocol.formatSizeBytes(bytes.size.toLong())}），已禁写并保留队列"
                    }
                    stateStore.markOversized(info, msg)
                    return SyncResult(
                        success = false,
                        pulledCount = totalPulled,
                        pushedCount = totalPushed,
                        message = msg,
                        shouldRetry = false,
                        status = SyncStatus.OVERSIZED_READ_ONLY,
                        oversizedInfo = info
                    )
                }
                bytes
            } else {
                null
            }

            // All validations and size guards passed before any local mutation, confirmation, or PUT
            val applied = if (remoteOpsToApply.isNotEmpty()) {
                queueStore.applyRemoteOpsInTransaction(
                    remoteOps = remoteOpsToApply,
                    applyAgentSummary = state.syncAgentSummaryEnabled,
                    applyNotes = state.syncNotesEnabled
                )
            } else {
                0
            }
            totalPulled += applied

            if (alreadyRemoteIds.isNotEmpty()) {
                queueStore.confirmOutboxOps(alreadyRemoteIds)
            }

            if (pendingPayloadBytes == null) {
                stateStore.clearOversized()
                stateStore.markSynced(state.scope, remoteEtag, clock())
                if (totalPulled > 0) onDataChanged()
                return SyncResult(
                    success = true,
                    pulledCount = totalPulled,
                    pushedCount = totalPushed,
                    message = "同步完成",
                    shouldRetry = false,
                    status = SyncStatus.OK
                )
            }

            val contentToPut = StrictUtf8.decodeStrict(pendingPayloadBytes).getOrElse {
                return fail(
                    message = "待上传内容 UTF-8 编码异常，已保留队列",
                    status = SyncStatus.VALIDATION_FAILED,
                    shouldRetry = false,
                    clearEtag = false
                )
            }
            val commitMsg = "sync: +${toUpload.size} ops from ${SyncProtocol.ACTOR_PHONE}"
            when (val put = remote.putFile(state.repo, state.branch, state.path, token, contentToPut, remoteSha, commitMsg)) {
                is PutResult.Success -> {
                    if (toUpload.isNotEmpty()) queueStore.confirmOutboxOps(toUpload.map { it.opId })
                    totalPushed += toUpload.size
                    stateStore.clearOversized()
                    stateStore.markSynced(state.scope, "", clock())
                    if (totalPulled > 0) onDataChanged()
                    return SyncResult(
                        success = true,
                        pulledCount = totalPulled,
                        pushedCount = totalPushed,
                        message = "同步完成",
                        shouldRetry = false,
                        status = SyncStatus.OK
                    )
                }
                is PutResult.Conflict -> {
                    if (attempt < maxConflictRetries - 1) {
                        sleep(computeBackoffMs())
                        continue
                    }
                    return fail(
                        message = "远端并发写入冲突，请稍后重试",
                        status = SyncStatus.CONFLICT_EXHAUSTED,
                        shouldRetry = true,
                        clearEtag = true
                    )
                }
                is PutResult.Error -> {
                    val retry = put.httpCode == GitHubApiClient.HTTP_CODE_NETWORK_ERROR ||
                        put.httpCode >= 500 ||
                        put.httpCode == 429
                    return fail(
                        message = put.message,
                        status = SyncStatus.REMOTE_ERROR,
                        shouldRetry = retry,
                        clearEtag = false
                    )
                }
            }
        }

        return fail(
            message = "同步重试次数超限",
            status = SyncStatus.CONFLICT_EXHAUSTED,
            shouldRetry = true,
            clearEtag = true
        )
    }

    private fun validateAndDedupePending(rawLines: List<String>): Result<List<ParsedSyncOp>> {
        val result = ArrayList<ParsedSyncOp>()
        val seenById = HashMap<String, ParsedSyncOp>()
        for (idx in rawLines.indices) {
            val op = SyncProtocol.validateOperationLine(rawLines[idx], idx + 1).getOrElse {
                return Result.failure(it)
            }
            val existing = seenById[op.opId]
            if (existing != null) {
                if (!existing.semanticallyEquals(op)) {
                    return Result.failure(IllegalArgumentException("第 ${idx + 1} 行 op_id 重复且内容不一致"))
                }
            } else {
                seenById[op.opId] = op
                result.add(op)
            }
        }
        return Result.success(result)
    }

    private fun computeBackoffMs(): Long {
        val r = random().coerceIn(0.0, 1.0)
        return 250L + (r * 350.0).toLong()
    }

    private fun fail(
        message: String,
        status: SyncStatus,
        shouldRetry: Boolean,
        clearEtag: Boolean
    ): SyncResult {
        stateStore.markError(message, clearEtag = clearEtag)
        return SyncResult(
            success = false,
            message = message,
            shouldRetry = shouldRetry,
            status = status
        )
    }

    companion object {
        const val DEFAULT_MAX_CONFLICT_RETRIES = 4
    }
}

object SyncEngine {
    private val syncLock = Any()
    private val asyncExecutor = Executors.newSingleThreadExecutor()
    private val exportExecutor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())

    fun parsePairingConfig(raw: String): Result<PairingConfig> = SyncProtocol.parsePairingConfig(raw)

    fun syncAsync(
        context: Context,
        allowInitializeRemote: Boolean = false,
        onComplete: (SyncResult) -> Unit
    ) {
        val appCtx = context.applicationContext
        asyncExecutor.execute {
            val result = syncBlocking(appCtx, allowInitializeRemote = allowInitializeRemote)
            mainHandler.post { onComplete(result) }
        }
    }

    fun syncBlocking(
        context: Context,
        allowInitializeRemote: Boolean = false
    ): SyncResult = synchronized(syncLock) {
        val appCtx = context.applicationContext
        val prefs = PrefsStore(appCtx)
        return if (prefs.syncTransportMode == PrefsStore.SYNC_MODE_BRIDGE) {
            syncBridgeBlocking(appCtx)
        } else {
            syncWithClient(appCtx, TokenStore.getToken(appCtx), GitHubSyncClient, allowInitializeRemote)
        }
    }

    private fun syncBridgeBlocking(context: Context): SyncResult {
        val prefs = PrefsStore(context)
        if (!prefs.syncEnabled) {
            return SyncResult(success = false, message = "未开启同步", status = SyncStatus.DISABLED)
        }
        val baseUrl = prefs.syncBridgeUrl
        val spaceId = prefs.syncSpaceId
        val token = TokenStore.getToken(context)
        if (baseUrl.isBlank() || spaceId.isBlank() || token.isNullOrBlank()) {
            return SyncResult(
                success = false,
                message = "请先通过 6 位配对码连接电脑",
                status = SyncStatus.CONFIG_MISSING
            )
        }

        val db = ScheduleDbHelper.getInstance(context)
        val scope = prefs.currentSyncScope()
        db.enqueueBootstrapOpsIfNeeded(prefs)
        val pendingLines = db.getPendingOutboxLines()
        val usableEtag = if (prefs.syncEtagScope == scope) prefs.syncEtag else ""

        var pulledCount = 0
        var pushedCount = 0
        var latestEtag = usableEtag

        // Always pull first so PC-side task additions/summaries apply cleanly.
        when (val fetch = LocalBridgeClient.fetchHead(baseUrl, token, spaceId, usableEtag.ifBlank { null })) {
            is BridgeFetchResult.NotModified -> {
                if (pendingLines.isEmpty()) {
                    prefs.syncPairedScope = scope
                    prefs.lastSyncAt = System.currentTimeMillis()
                    prefs.lastSyncError = ""
                    return SyncResult(
                        success = true,
                        message = "已与电脑同步",
                        status = SyncStatus.UP_TO_DATE
                    )
                }
            }
            is BridgeFetchResult.Success -> {
                val parsed = SyncProtocol.validateJsonl(fetch.body)
                if (parsed.isFailure) {
                    val msg = parsed.exceptionOrNull()?.message ?: "远端日志格式校验失败"
                    prefs.lastSyncError = msg
                    return SyncResult(
                        success = false,
                        message = msg,
                        shouldRetry = false,
                        status = SyncStatus.VALIDATION_FAILED
                    )
                }
                val remoteOps = parsed.getOrThrow().map { SyncOperation.fromParsedOp(it) }
                pulledCount += db.applyRemoteOpsInTransaction(
                    remoteOps = remoteOps,
                    applyAgentSummary = prefs.syncAgentSummaryEnabled,
                    applyNotes = prefs.syncNotesEnabled
                )
                latestEtag = fetch.etag
            }
            is BridgeFetchResult.AuthFailed -> {
                prefs.lastSyncError = fetch.message
                return SyncResult(
                    success = false,
                    message = fetch.message,
                    shouldRetry = false,
                    status = SyncStatus.REMOTE_ERROR
                )
            }
            is BridgeFetchResult.Error -> {
                prefs.lastSyncError = fetch.message
                return SyncResult(
                    success = false,
                    message = fetch.message,
                    shouldRetry = fetch.shouldRetry,
                    status = SyncStatus.REMOTE_ERROR
                )
            }
        }

        if (pendingLines.isNotEmpty()) {
            val validPending = mutableListOf<ParsedSyncOp>()
            for (line in pendingLines) {
                val parsed = SyncProtocol.validateOperationLine(line)
                if (parsed.isFailure) {
                    val msg = parsed.exceptionOrNull()?.message ?: "本地待传记录格式异常"
                    prefs.lastSyncError = msg
                    return SyncResult(
                        success = false,
                        message = msg,
                        shouldRetry = false,
                        status = SyncStatus.VALIDATION_FAILED
                    )
                }
                validPending.add(parsed.getOrThrow())
            }
            val linesToPush = validPending.map { it.toJsonLine() }
            val push = LocalBridgeClient.pushOps(baseUrl, token, spaceId, linesToPush)
            if (!push.success) {
                prefs.lastSyncError = push.errorMessage
                return SyncResult(
                    success = false,
                    message = push.errorMessage,
                    shouldRetry = push.shouldRetry,
                    status = SyncStatus.REMOTE_ERROR
                )
            }
            db.confirmOutboxOps(validPending.map { it.opId })
            pushedCount = validPending.size
            if (!push.headJsonl.isNullOrEmpty()) {
                val parsedHead = SyncProtocol.validateJsonl(push.headJsonl)
                if (parsedHead.isSuccess) {
                    val headOps = parsedHead.getOrThrow().map { SyncOperation.fromParsedOp(it) }
                    pulledCount += db.applyRemoteOpsInTransaction(
                        remoteOps = headOps,
                        applyAgentSummary = prefs.syncAgentSummaryEnabled,
                        applyNotes = prefs.syncNotesEnabled
                    )
                }
            }
            if (push.rev.isNotBlank()) latestEtag = push.rev
        }

        prefs.syncPairedScope = scope
        prefs.syncEtag = latestEtag
        prefs.syncEtagScope = if (latestEtag.isNotBlank()) scope else ""
        prefs.lastSyncAt = System.currentTimeMillis()
        prefs.lastSyncError = ""

        if (pulledCount > 0 || pushedCount > 0) {
            notifyChanged(context)
        }
        return SyncResult(
            success = true,
            pulledCount = pulledCount,
            pushedCount = pushedCount,
            message = if (pulledCount == 0 && pushedCount == 0) "已与电脑同步" else "",
            status = if (pulledCount == 0 && pushedCount == 0) SyncStatus.UP_TO_DATE else SyncStatus.OK
        )
    }

    internal fun syncWithClient(
        context: Context, token: String?, client: SyncRemoteClient, allowInitializeRemote: Boolean = false
    ): SyncResult {
        val appCtx = context.applicationContext
        val prefs = PrefsStore(appCtx)
        val db = ScheduleDbHelper.getInstance(appCtx)

        val stateStore = object : SyncStateStore {
            override fun snapshot(): SyncSettingsSnapshot {
                val repo = prefs.syncRepo
                val branch = prefs.syncBranch
                val path = prefs.syncPath
                return SyncSettingsSnapshot(
                    enabled = prefs.syncEnabled,
                    repo = repo,
                    branch = branch,
                    path = path,
                    tokenPresent = !token.isNullOrBlank(),
                    syncTasksEnabled = prefs.syncTasksEnabled,
                    syncNotesEnabled = prefs.syncNotesEnabled,
                    syncAgentSummaryEnabled = prefs.syncAgentSummaryEnabled,
                    syncEtag = prefs.syncEtag,
                    syncEtagScope = prefs.syncEtagScope,
                    lastSyncAt = prefs.lastSyncAt,
                    lastSyncError = prefs.lastSyncError,
                    pairedScope = prefs.syncPairedScope,
                    oversizedScope = prefs.syncOversizedScope,
                    oversizedSha = prefs.syncOversizedSha
                )
            }

            override fun markObserved(scope: String) {
                prefs.syncPairedScope = scope
            }

            override fun markSynced(scope: String, etag: String, syncedAt: Long) {
                prefs.syncPairedScope = scope
                prefs.syncEtag = etag
                prefs.syncEtagScope = if (etag.isNotBlank()) scope else ""
                prefs.lastSyncAt = syncedAt
                prefs.lastSyncError = ""
            }

            override fun markError(message: String, clearEtag: Boolean) {
                if (clearEtag) {
                    prefs.syncEtag = ""
                    prefs.syncEtagScope = ""
                }
                prefs.lastSyncError = message
            }

            override fun markOversized(info: OversizedInfo, message: String) {
                prefs.syncEtag = ""
                prefs.syncEtagScope = ""
                prefs.syncOversizedScope = "${info.repo}|${info.branch}|${info.path}"
                prefs.syncOversizedSha = info.sha
                prefs.syncOversizedSize = info.size
                prefs.syncOversizedReason = info.reason
                prefs.syncOversizedDetectedAt = info.detectedAt
                prefs.lastSyncError = message
            }

            override fun clearOversized() {
                prefs.clearOversizedState()
            }
        }

        val queueStore = object : SyncQueueStore {
            override fun enqueueBootstrapOpsIfNeeded() {
                db.enqueueBootstrapOpsIfNeeded(prefs)
            }

            override fun getAllPendingRawLines(): List<String> {
                return db.getPendingOutboxLines()
            }

            override fun applyRemoteOpsInTransaction(
                remoteOps: List<ParsedSyncOp>,
                applyAgentSummary: Boolean,
                applyNotes: Boolean
            ): Int {
                val ops = remoteOps.map { SyncOperation.fromParsedOp(it) }
                return db.applyRemoteOpsInTransaction(
                    remoteOps = ops,
                    applyAgentSummary = applyAgentSummary,
                    applyNotes = applyNotes
                )
            }

            override fun confirmOutboxOps(opIds: Collection<String>) {
                db.confirmOutboxOps(opIds)
            }
        }

        val engine = SyncEngineCore(
            stateStore = stateStore,
            queueStore = queueStore,
            remote = client,
            onDataChanged = { notifyChanged(appCtx) }
        )
        return engine.sync(token = token, allowInitializeRemote = allowInitializeRemote)
    }

    /**
     * Fetches the exact pinned Git Blob SHA read-only, verifies size + SHA-1 digest,
     * and writes the verified raw original bytes to the user-selected SAF [destUri].
     */
    fun exportOversizedBlobAsync(
        context: Context,
        info: OversizedInfo,
        destUri: Uri,
        onComplete: (BlobExportResult) -> Unit
    ) {
        val appCtx = context.applicationContext
        exportExecutor.execute {
            val result = exportOversizedBlobBlocking(appCtx, info, destUri)
            mainHandler.post { onComplete(result) }
        }
    }

    private fun exportOversizedBlobBlocking(
        context: Context,
        info: OversizedInfo,
        destUri: Uri
    ): BlobExportResult {
        val prefs = PrefsStore(context)
        if (!prefs.syncEnabled || prefs.syncRepo != info.repo || prefs.syncPath != info.path ||
            prefs.syncBranch != info.branch || prefs.syncOversizedSha != info.sha) {
            cleanupEmptyDestination(context, destUri)
            return BlobExportResult(false, message = "同步目标或版本已变更，请重新导出")
        }
        val token = TokenStore.getToken(context)
        if (token.isNullOrBlank()) {
            cleanupEmptyDestination(context, destUri)
            return BlobExportResult(success = false, message = "缺少 Token，无法导出")
        }
        if (!SyncProtocol.isValidRepo(info.repo) || !info.hasRemoteBlob) {
            cleanupEmptyDestination(context, destUri)
            return BlobExportResult(success = false, message = "缺少有效的目标仓库或 Blob SHA")
        }
        val exportDir = File(context.cacheDir, "sync_export").apply { mkdirs() }
        val tempFile = try {
            File.createTempFile("blob_export_", ".jsonl", exportDir)
        } catch (_: Exception) {
            cleanupEmptyDestination(context, destUri)
            return BlobExportResult(success = false, message = "无法创建临时导出文件")
        }
        return try {
            val expectedSize = info.size
            when (val fetched = GitHubSyncClient.exportBlobToFile(
                repo = info.repo,
                sha = info.sha,
                token = token,
                expectedSize = expectedSize,
                destFile = tempFile
            )) {
                is BlobFetchResult.Success -> {
                    val copied = copyFileToUri(context, tempFile, destUri)
                    if (!copied) {
                        cleanupEmptyDestination(context, destUri)
                        BlobExportResult(success = false, message = "写入目标文件失败")
                    } else {
                        val msg = if (fetched.utf8Valid) {
                            "已只读导出（SHA-1 校验通过，${SyncProtocol.formatSizeBytes(fetched.size)}），原件未改动"
                        } else {
                            "已按原字节导出（SHA-1 校验通过，检测到非 UTF-8 字节，原件未改动）"
                        }
                        BlobExportResult(
                            success = true,
                            sha = fetched.sha,
                            size = fetched.size,
                            utf8Valid = fetched.utf8Valid,
                            message = msg
                        )
                    }
                }
                is BlobFetchResult.Error -> {
                    cleanupEmptyDestination(context, destUri)
                    BlobExportResult(success = false, message = fetched.message)
                }
            }
        } finally {
            runCatching { tempFile.delete() }
        }
    }

    private fun copyFileToUri(context: Context, src: File, destUri: Uri): Boolean {
        return try {
            val out = context.contentResolver.openOutputStream(destUri, "w") ?: return false
            out.use { os ->
                FileInputStream(src).use { ins ->
                    val buf = ByteArray(16 * 1024)
                    while (true) {
                        val n = ins.read(buf)
                        if (n < 0) break
                        os.write(buf, 0, n)
                    }
                }
                os.flush()
            }
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun cleanupEmptyDestination(context: Context, destUri: Uri) {
        runCatching { DocumentsContract.deleteDocument(context.contentResolver, destUri) }
    }

    private fun notifyChanged(context: Context) {
        LockDisplayCoordinator.sync(context)
        val intent = Intent(NotificationActionReceiver.ACTION_DATA_CHANGED).apply {
            setPackage(context.packageName)
        }
        context.sendBroadcast(intent)
    }
}
