package com.spike.lockschedule.sync

import android.util.Base64
import com.spike.lockschedule.BuildConfig
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

sealed class FetchResult {
    data class Content(val sha: String, val etag: String, val text: String) : FetchResult()
    data object NotModified : FetchResult()
    data object Missing : FetchResult()
    data class Error(val httpCode: Int, val message: String) : FetchResult()
}

sealed class PutResult {
    data class Success(val sha: String) : PutResult()
    data object Conflict : PutResult()
    data class Error(val httpCode: Int, val message: String) : PutResult()
}

/**
 * Dedicated GitHub Contents API client for private sync data.
 * Strictly connects to https://api.github.com and NEVER uses APK mirror prefixes
 * or cross-host redirects so PAT credentials can never leak.
 */
object GitHubSyncClient {
    private const val API_BASE = "https://api.github.com"
    private const val CONNECT_TIMEOUT_MS = 10_000
    private const val READ_TIMEOUT_MS = 20_000

    private val REPO_REGEX = Regex("^[A-Za-z0-9._-]+/[A-Za-z0-9._-]+$")

    fun isValidRepo(repo: String): Boolean = REPO_REGEX.matches(repo.trim())

    fun isValidPath(path: String): Boolean {
        val trimmed = path.trim()
        return trimmed.isNotEmpty() && !trimmed.startsWith("/") && !trimmed.contains("..") && !trimmed.contains("\\")
    }

    fun fetchFile(
        repo: String,
        branch: String,
        path: String,
        token: String,
        etag: String? = null
    ): FetchResult {
        if (!isValidRepo(repo) || !isValidPath(path)) {
            return FetchResult.Error(0, "同步仓库或路径配置无效")
        }
        val encodedPath = path.split("/").joinToString("/") { android.net.Uri.encode(it) }
        val encodedBranch = android.net.Uri.encode(branch)
        val url = "$API_BASE/repos/$repo/contents/$encodedPath?ref=$encodedBranch"

        var conn: HttpURLConnection? = null
        return try {
            conn = openApiConnection(url, "GET", token).apply {
                if (!etag.isNullOrBlank()) {
                    setRequestProperty("If-None-Match", etag)
                }
            }
            val code = conn.responseCode
            when (code) {
                HttpURLConnection.HTTP_NOT_MODIFIED -> FetchResult.NotModified
                HttpURLConnection.HTTP_NOT_FOUND -> FetchResult.Missing
                HttpURLConnection.HTTP_OK -> {
                    val raw = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                    val newEtag = conn.getHeaderField("ETag").orEmpty()
                    val json = JSONObject(raw)
                    val sha = json.getString("sha")
                    val b64 = json.optString("content", "").replace("\n", "").replace("\r", "")
                    val decoded = if (b64.isEmpty()) {
                        ""
                    } else {
                        String(Base64.decode(b64, Base64.DEFAULT), Charsets.UTF_8)
                    }
                    FetchResult.Content(sha = sha, etag = newEtag, text = decoded)
                }
                HttpURLConnection.HTTP_UNAUTHORIZED -> FetchResult.Error(code, "Token 无效或已过期")
                HttpURLConnection.HTTP_FORBIDDEN -> FetchResult.Error(code, "无权限访问仓库或触发限流")
                else -> FetchResult.Error(code, "同步读取失败 (HTTP $code)")
            }
        } catch (e: Exception) {
            FetchResult.Error(-1, e.message ?: "网络连接失败")
        } finally {
            conn?.disconnect()
        }
    }

    fun putFile(
        repo: String,
        branch: String,
        path: String,
        token: String,
        contentUtf8: String,
        expectedSha: String?,
        commitMessage: String
    ): PutResult {
        if (!isValidRepo(repo) || !isValidPath(path)) {
            return PutResult.Error(0, "同步仓库或路径配置无效")
        }
        val encodedPath = path.split("/").joinToString("/") { android.net.Uri.encode(it) }
        val url = "$API_BASE/repos/$repo/contents/$encodedPath"

        val b64 = Base64.encodeToString(contentUtf8.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
        val payload = JSONObject().apply {
            put("message", commitMessage)
            put("content", b64)
            put("branch", branch)
            if (!expectedSha.isNullOrBlank()) {
                put("sha", expectedSha)
            }
        }.toString().toByteArray(Charsets.UTF_8)

        var conn: HttpURLConnection? = null
        return try {
            conn = openApiConnection(url, "PUT", token).apply {
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                setFixedLengthStreamingMode(payload.size)
                outputStream.use { it.write(payload) }
            }
            val code = conn.responseCode
            when (code) {
                HttpURLConnection.HTTP_OK, HttpURLConnection.HTTP_CREATED -> {
                    val raw = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                    val newSha = JSONObject(raw).optJSONObject("content")?.optString("sha", "").orEmpty()
                    PutResult.Success(newSha)
                }
                HttpURLConnection.HTTP_CONFLICT -> PutResult.Conflict
                422 -> {
                    val errText = runCatching {
                        conn.errorStream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
                    }.getOrDefault("")
                    if (errText.contains("sha", ignoreCase = true)) {
                        PutResult.Conflict
                    } else {
                        PutResult.Error(code, "远端拒绝写入 (HTTP 422)")
                    }
                }
                HttpURLConnection.HTTP_UNAUTHORIZED -> PutResult.Error(code, "Token 无效或已过期")
                HttpURLConnection.HTTP_FORBIDDEN -> PutResult.Error(code, "无写入权限或触发限流")
                else -> PutResult.Error(code, "同步写入失败 (HTTP $code)")
            }
        } catch (e: Exception) {
            PutResult.Error(-1, e.message ?: "网络写入失败")
        } finally {
            conn?.disconnect()
        }
    }

    private fun openApiConnection(url: String, method: String, token: String): HttpURLConnection {
        return (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            instanceFollowRedirects = false
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            setRequestProperty("Authorization", "Bearer $token")
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
            setRequestProperty("User-Agent", "LockSchedule/${BuildConfig.VERSION_NAME}")
        }
    }
}
