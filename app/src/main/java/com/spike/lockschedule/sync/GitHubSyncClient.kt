package com.spike.lockschedule.sync

import com.spike.lockschedule.BuildConfig
import java.io.ByteArrayInputStream
import java.io.Closeable
import java.io.File
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL

sealed class FetchResult {
    data class Content(
        val sha: String,
        val etag: String,
        val text: String,
        val byteLength: Long = text.toByteArray(Charsets.UTF_8).size.toLong()
    ) : FetchResult()

    data class Oversized(
        val sha: String,
        val size: Long,
        val etag: String,
        val message: String
    ) : FetchResult()

    data object NotModified : FetchResult()
    data object Missing : FetchResult()
    data class Error(val httpCode: Int, val message: String) : FetchResult()
}

sealed class PutResult {
    data class Success(val sha: String) : PutResult()
    data object Conflict : PutResult()
    data class Error(val httpCode: Int, val message: String) : PutResult()
}

sealed class BlobFetchResult {
    data class Success(
        val sha: String,
        val size: Long,
        val utf8Valid: Boolean,
    ) : BlobFetchResult()

    data class Error(val httpCode: Int, val message: String) : BlobFetchResult()
}

sealed class ContentsParseResult {
    data class Content(
        val sha: String,
        val size: Long,
        val etag: String,
        val text: String
    ) : ContentsParseResult()

    data class Oversized(
        val sha: String,
        val size: Long,
        val etag: String
    ) : ContentsParseResult()

    data class Invalid(val message: String) : ContentsParseResult()
}

data class GitHubHttpResponse(
    val code: Int,
    val headers: Map<String, String> = emptyMap(),
    val bodyStream: InputStream,
    val errorStream: InputStream? = null,
    val closeAction: () -> Unit = {}
) : Closeable {
    fun headerIgnoreCase(name: String): String {
        headers[name]?.let { return it }
        return headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value.orEmpty()
    }

    override fun close() {
        runCatching { bodyStream.close() }
        runCatching { errorStream?.close() }
        runCatching { closeAction() }
    }
}

interface GitHubHttpTransport {
    fun execute(
        url: String,
        method: String,
        token: String,
        headers: Map<String, String> = emptyMap(),
        bodyUtf8: ByteArray? = null,
        readTimeoutMs: Int = DEFAULT_READ_TIMEOUT_MS
    ): GitHubHttpResponse

    companion object {
        const val DEFAULT_CONNECT_TIMEOUT_MS = 10_000
        const val DEFAULT_READ_TIMEOUT_MS = 20_000
        const val BLOB_READ_TIMEOUT_MS = 60_000
    }
}

class UrlConnectionGitHubTransport(
    private val userAgent: String
) : GitHubHttpTransport {
    override fun execute(
        url: String,
        method: String,
        token: String,
        headers: Map<String, String>,
        bodyUtf8: ByteArray?,
        readTimeoutMs: Int
    ): GitHubHttpResponse {
        val conn = URL(url).openConnection() as HttpURLConnection
        try {
            conn.apply {
                requestMethod = method
                instanceFollowRedirects = false
                connectTimeout = GitHubHttpTransport.DEFAULT_CONNECT_TIMEOUT_MS
                readTimeout = readTimeoutMs
                setRequestProperty("Authorization", "Bearer $token")
                setRequestProperty("Accept", "application/vnd.github+json")
                setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
                setRequestProperty("User-Agent", userAgent)
                for ((k, v) in headers) {
                    setRequestProperty(k, v)
                }
                if (bodyUtf8 != null) {
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json; charset=utf-8")
                    setFixedLengthStreamingMode(bodyUtf8.size)
                    outputStream.use { it.write(bodyUtf8) }
                }
            }
            val code = conn.responseCode
            val respHeaders = LinkedHashMap<String, String>()
            conn.getHeaderField("ETag")?.let { respHeaders["ETag"] = it }
            val stream = if (code in 200..299) {
                conn.inputStream
            } else {
                conn.errorStream ?: ByteArrayInputStream(ByteArray(0))
            }
            val errStream = if (code in 200..299) null else conn.errorStream
            return GitHubHttpResponse(
                code = code,
                headers = respHeaders,
                bodyStream = stream,
                errorStream = errStream,
                closeAction = { conn.disconnect() }
            )
        } catch (e: Exception) {
            runCatching { conn.disconnect() }
            throw e
        }
    }
}

/**
 * Pure-JVM strict parser for GitHub Contents & PUT API responses.
 */
object GitHubResponseParser {
    fun parseContentsResponse(rawJson: String, etag: String): ContentsParseResult {
        val obj = StrictJson.parseObject(rawJson).getOrElse {
            return ContentsParseResult.Invalid("远端目录响应 JSON 无效")
        }

        val type = (obj["type"] as? JsonValue.Str)?.value
            ?: return ContentsParseResult.Invalid("远端条目缺少有效 type 字段")
        if (type != "file") {
            return ContentsParseResult.Invalid("远端路径不是普通文件（拒绝非 file 类型）")
        }

        val sha = (obj["sha"] as? JsonValue.Str)?.value
            ?: return ContentsParseResult.Invalid("远端文件缺少有效 sha 字段")
        if (!GitSha1.isValidSha40(sha)) {
            return ContentsParseResult.Invalid("远端文件 sha 不是 40 位小写十六进制")
        }

        val sizeVal = obj["size"] as? JsonValue.IntNum
            ?: return ContentsParseResult.Invalid("远端文件缺少有效整数 size 字段")
        if (sizeVal.value < 0L) {
            return ContentsParseResult.Invalid("远端文件 size 不能为负数")
        }
        val size = sizeVal.value

        if (size > SyncProtocol.MAX_SYNC_FILE_BYTES) {
            val enc = obj["encoding"]
            if (enc != null && (enc !is JsonValue.Str || (enc.value != "none" && enc.value != "base64"))) {
                return ContentsParseResult.Invalid("远端超大文件 encoding 字段异常")
            }
            return ContentsParseResult.Oversized(sha = sha, size = size, etag = etag)
        }

        val encoding = (obj["encoding"] as? JsonValue.Str)?.value
            ?: return ContentsParseResult.Invalid("远端文件缺少有效 encoding 字段")

        if (encoding != "base64") {
            return ContentsParseResult.Invalid("远端文件 encoding 异常（仅支持 base64）")
        }

        val contentB64 = (obj["content"] as? JsonValue.Str)?.value
            ?: return ContentsParseResult.Invalid("远端文件缺少字符串 content 字段")

        val decoded = StrictBase64.decodeStrict(contentB64, maxBytes = SyncProtocol.MAX_SYNC_FILE_BYTES).getOrElse {
            return ContentsParseResult.Invalid("远端文件 Base64 内容无效")
        }

        if (decoded.size.toLong() != size) {
            return ContentsParseResult.Invalid("远端文件解码字节长度与 size 不一致")
        }

        if (GitSha1.computeBlobSha1(decoded) != sha) {
            return ContentsParseResult.Invalid("正文与远端文件版本不一致")
        }
        val text = StrictUtf8.decodeStrict(decoded).getOrElse {
            return ContentsParseResult.Invalid("远端文件不是合法 UTF-8 编码")
        }

        return ContentsParseResult.Content(
            sha = sha,
            size = size,
            etag = etag,
            text = text
        )
    }

    fun parsePutResponse(rawJson: String): Result<String> {
        val obj = StrictJson.parseObject(rawJson).getOrElse {
            return Result.failure(IllegalArgumentException("写入响应 JSON 无效"))
        }
        val contentObj = obj["content"] as? JsonValue.Obj
            ?: return Result.failure(IllegalArgumentException("写入响应缺少 content 对象"))
        val sha = (contentObj.entries["sha"] as? JsonValue.Str)?.value
            ?: return Result.failure(IllegalArgumentException("写入响应缺少 content.sha"))
        if (!GitSha1.isValidSha40(sha)) {
            return Result.failure(IllegalArgumentException("写入响应 content.sha 不是 40 位十六进制"))
        }
        return Result.success(sha)
    }

    fun isShaConflictMessage422(rawJson: String): Boolean {
        val obj = StrictJson.parseObject(rawJson).getOrNull() ?: return false
        val msg = (obj["message"] as? JsonValue.Str)?.value ?: return false
        return msg.contains("sha", ignoreCase = true) || msg.contains("does not match", ignoreCase = true)
    }
}

/**
 * Pure-JVM testable GitHub Contents & Git Blob API client.
 * Strictly connects to https://api.github.com and never follows redirects.
 */
class GitHubApiClient(
    private val transport: GitHubHttpTransport,
) : SyncRemoteClient {

    override fun fetchFile(
        repo: String,
        branch: String,
        path: String,
        token: String,
        etag: String?
    ): FetchResult {
        if (!SyncProtocol.isValidRepo(repo) || !SyncProtocol.isValidBranch(branch) || !SyncProtocol.isValidPath(path)) {
            return FetchResult.Error(HTTP_CODE_CONFIG_INVALID, "同步仓库、分支或路径配置无效")
        }
        val encodedPath = UrlSegmentEncoder.encodePathSegments(path)
        val encodedBranch = UrlSegmentEncoder.encodeQueryValue(branch)
        val url = "$API_BASE/repos/$repo/contents/$encodedPath?ref=$encodedBranch"
        val reqHeaders = mutableMapOf("Accept" to "application/vnd.github.object+json")
        if (!etag.isNullOrBlank()) reqHeaders["If-None-Match"] = etag

        return try {
            transport.execute(url = url, method = "GET", token = token, headers = reqHeaders).use { resp ->
                when (resp.code) {
                    HttpURLConnection.HTTP_NOT_MODIFIED -> FetchResult.NotModified
                    HttpURLConnection.HTTP_NOT_FOUND -> FetchResult.Missing
                    HttpURLConnection.HTTP_OK -> {
                        val raw = StrictUtf8.readUtf8StrictBounded(
                            resp.bodyStream,
                            SyncProtocol.MAX_CONTENTS_RESPONSE_BYTES
                        ).getOrElse {
                            return FetchResult.Error(HTTP_CODE_INVALID_RESPONSE, "远端响应超过上限或编码无效")
                        }
                        val newEtag = resp.headerIgnoreCase("ETag")
                        when (val parsed = GitHubResponseParser.parseContentsResponse(raw, newEtag)) {
                            is ContentsParseResult.Content -> FetchResult.Content(
                                sha = parsed.sha,
                                etag = parsed.etag,
                                text = parsed.text,
                                byteLength = parsed.size
                            )
                            is ContentsParseResult.Oversized -> FetchResult.Oversized(
                                sha = parsed.sha,
                                size = parsed.size,
                                etag = parsed.etag,
                                message = "远端同步文件超过 1 MiB（${SyncProtocol.formatSizeBytes(parsed.size)}），已切换只读并禁写"
                            )
                            is ContentsParseResult.Invalid -> FetchResult.Error(HTTP_CODE_INVALID_RESPONSE, parsed.message)
                        }
                    }
                    HttpURLConnection.HTTP_UNAUTHORIZED -> FetchResult.Error(resp.code, "Token 无效或已过期")
                    HttpURLConnection.HTTP_FORBIDDEN -> FetchResult.Error(resp.code, "无权限访问仓库或触发限流")
                    else -> FetchResult.Error(resp.code, "同步读取失败 (HTTP ${resp.code})")
                }
            }
        } catch (_: Exception) {
            FetchResult.Error(HTTP_CODE_NETWORK_ERROR, "网络连接失败")
        }
    }

    override fun putFile(
        repo: String,
        branch: String,
        path: String,
        token: String,
        contentUtf8: String,
        expectedSha: String?,
        commitMessage: String
    ): PutResult {
        if (!SyncProtocol.isValidRepo(repo) || !SyncProtocol.isValidBranch(branch) || !SyncProtocol.isValidPath(path)) {
            return PutResult.Error(HTTP_CODE_CONFIG_INVALID, "同步仓库、分支或路径配置无效")
        }
        if (expectedSha != null && !GitSha1.isValidSha40(expectedSha)) {
            return PutResult.Error(HTTP_CODE_INVALID_RESPONSE, "写入前 expectedSha 无效，已中止写入")
        }
        val contentBytes = contentUtf8.toByteArray(Charsets.UTF_8)
        if (contentBytes.size.toLong() > SyncProtocol.MAX_SYNC_FILE_BYTES) {
            return PutResult.Error(HTTP_CODE_INVALID_RESPONSE, "写入内容超过 1 MiB 限制，已禁止写入")
        }
        val safeMsg = commitMessage.trim().take(120).ifEmpty { "sync: update log" }
        if (safeMsg.any { it.code < 0x20 || it.code == 0x7F }) {
            return PutResult.Error(HTTP_CODE_CONFIG_INVALID, "提交说明包含非法字符")
        }

        val encodedPath = UrlSegmentEncoder.encodePathSegments(path)
        val url = "$API_BASE/repos/$repo/contents/$encodedPath"
        val bodyMap = LinkedHashMap<String, JsonValue>().apply {
            put("message", JsonValue.Str(safeMsg))
            put("content", JsonValue.Str(StrictBase64.encodeNoWrap(contentBytes)))
            put("branch", JsonValue.Str(branch))
            if (expectedSha != null) {
                put("sha", JsonValue.Str(expectedSha))
            }
        }
        val payload = StrictJson.stringifyObject(bodyMap).toByteArray(Charsets.UTF_8)

        return try {
            transport.execute(url = url, method = "PUT", token = token, bodyUtf8 = payload).use { resp ->
                when (resp.code) {
                    HttpURLConnection.HTTP_OK, HttpURLConnection.HTTP_CREATED -> {
                        val raw = StrictUtf8.readUtf8StrictBounded(
                            resp.bodyStream,
                            SyncProtocol.MAX_CONTENTS_RESPONSE_BYTES
                        ).getOrElse {
                            return PutResult.Error(HTTP_CODE_NETWORK_ERROR, "写入响应异常，将在下次同步按 op_id 核对")
                        }
                        val newSha = GitHubResponseParser.parsePutResponse(raw).getOrElse {
                            return PutResult.Error(HTTP_CODE_NETWORK_ERROR, "写入响应缺少有效 sha，将在下次同步按 op_id 核对")
                        }
                        if (newSha != GitSha1.computeBlobSha1(contentBytes)) {
                            return PutResult.Error(HTTP_CODE_NETWORK_ERROR, "写入版本未确认，将在下次同步核对")
                        }
                        PutResult.Success(newSha)
                    }
                    HttpURLConnection.HTTP_CONFLICT -> PutResult.Conflict
                    422 -> {
                        val errRaw = resp.errorStream?.let {
                            StrictUtf8.readUtf8StrictBounded(it, SyncProtocol.MAX_ERROR_RESPONSE_BYTES).getOrNull()
                        }.orEmpty()
                        if (GitHubResponseParser.isShaConflictMessage422(errRaw)) {
                            PutResult.Conflict
                        } else {
                            PutResult.Error(resp.code, "远端拒绝写入 (HTTP 422)")
                        }
                    }
                    HttpURLConnection.HTTP_UNAUTHORIZED -> PutResult.Error(resp.code, "Token 无效或已过期")
                    HttpURLConnection.HTTP_FORBIDDEN -> PutResult.Error(resp.code, "无写入权限或触发限流")
                    else -> PutResult.Error(resp.code, "同步写入失败 (HTTP ${resp.code})")
                }
            }
        } catch (_: Exception) {
            PutResult.Error(HTTP_CODE_NETWORK_ERROR, "网络写入失败")
        }
    }

    // Download only the immutable version from the warning, never the current branch tip.
    internal fun exportBlobToFile(
        repo: String, sha: String, token: String, expectedSize: Long, destFile: File
    ): BlobFetchResult {
        if (!SyncProtocol.isValidRepo(repo) || !GitSha1.isValidSha40(sha) ||
            expectedSize !in 0L..SyncProtocol.MAX_BLOB_EXPORT_BYTES || destFile.length() != 0L
        ) return BlobFetchResult.Error(HTTP_CODE_CONFIG_INVALID, "版本或导出大小无效，请保留原件并手动归档")
        return try {
            transport.execute(
                "$API_BASE/repos/$repo/git/blobs/$sha", "GET", token,
                headers = mapOf("Accept" to "application/vnd.github.raw+json"),
                readTimeoutMs = GitHubHttpTransport.BLOB_READ_TIMEOUT_MS
            ).use { response ->
                if (response.code != 200) {
                    return BlobFetchResult.Error(response.code, "无法获取原版本 (HTTP ${response.code})，请保留原件")
                }
                // The destination here is an app-private temporary file, never the selected document.
                destFile.outputStream().use { out ->
                    val buf = ByteArray(16 * 1024)
                    var size = 0L
                    while (true) {
                        val n = response.bodyStream.read(buf)
                        if (n < 0) break
                        size += n
                        require(size <= expectedSize)
                        out.write(buf, 0, n)
                    }
                    require(size == expectedSize)
                }
                require(GitSha1.computeBlobSha1(destFile, expectedSize) == sha)
                BlobFetchResult.Success(sha, expectedSize, StrictUtf8.isValidFile(destFile))
            }
        } catch (_: Exception) {
            BlobFetchResult.Error(HTTP_CODE_INVALID_RESPONSE, "导出失败或原文校验不一致，请保留原件")
        }
    }

    companion object {
        const val API_BASE = "https://api.github.com"
        const val HTTP_CODE_CONFIG_INVALID = 0
        const val HTTP_CODE_NETWORK_ERROR = -1
        const val HTTP_CODE_INVALID_RESPONSE = -2
    }
}

internal val GitHubSyncClient by lazy {
    GitHubApiClient(UrlConnectionGitHubTransport("LockSchedule/${BuildConfig.VERSION_NAME}"))
}
