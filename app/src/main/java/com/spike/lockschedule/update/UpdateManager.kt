package com.spike.lockschedule.update

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.core.content.FileProvider
import com.spike.lockschedule.BuildConfig
import com.spike.lockschedule.data.PrefsStore
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.Executors

data class ReleaseInfo(
    val versionCode: Int,
    val versionName: String,
    val apkUrl: String,
    val sha256: String,
    val sizeBytes: Long,
    val notes: String
)

object UpdateManager {
    private const val LATEST_JSON_URL =
        "https://github.com/jasonspike/LockSchedule/releases/latest/download/latest.json"
    private const val UPDATES_DIR = "updates"
    private const val CONNECT_TIMEOUT_MS = 10_000
    private const val READ_TIMEOUT_MS = 20_000
    private const val AUTO_CHECK_INTERVAL_MS = 6L * 3600_000L

    private val executor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())

    fun shouldAutoCheck(prefs: PrefsStore): Boolean {
        if (!prefs.autoCheckUpdate) return false
        return System.currentTimeMillis() - prefs.lastUpdateCheckAt >= AUTO_CHECK_INTERVAL_MS
    }

    fun applyMirror(url: String, mirrorPrefix: String): String {
        val trimmed = mirrorPrefix.trim()
        if (trimmed.isEmpty()) return url
        val normalized = if (trimmed.endsWith("/")) trimmed else "$trimmed/"
        return normalized + url
    }

    fun checkForUpdate(
        context: Context,
        manual: Boolean,
        callback: (Result<ReleaseInfo?>) -> Unit
    ) {
        val appContext = context.applicationContext
        val prefs = PrefsStore(appContext)
        val feedUrl = applyMirror(LATEST_JSON_URL, prefs.updateMirrorPrefix)

        executor.execute {
            try {
                val conn = openConnectionFollowingRedirects(feedUrl)
                val body = try {
                    val code = conn.responseCode
                    if (code !in 200..299) {
                        throw IllegalStateException("HTTP $code")
                    }
                    conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                } finally {
                    conn.disconnect()
                }

                val json = JSONObject(body)
                val remote = ReleaseInfo(
                    versionCode = json.getInt("versionCode"),
                    versionName = json.getString("versionName"),
                    apkUrl = json.getString("apkUrl"),
                    sha256 = json.optString("sha256", ""),
                    sizeBytes = json.optLong("sizeBytes", 0L),
                    notes = json.optString("notes", "")
                )
                prefs.lastUpdateCheckAt = System.currentTimeMillis()

                val isNewer = remote.versionCode > BuildConfig.VERSION_CODE
                val isIgnored = !manual && remote.versionCode == prefs.ignoredVersionCode
                val result = if (isNewer && !isIgnored) remote else null
                mainHandler.post { callback(Result.success(result)) }
            } catch (e: Exception) {
                mainHandler.post { callback(Result.failure(e)) }
            }
        }
    }

    fun downloadAndVerifyApk(
        context: Context,
        info: ReleaseInfo,
        onProgress: (percent: Int, downloadedBytes: Long, totalBytes: Long) -> Unit,
        onResult: (Result<File>) -> Unit
    ) {
        val appContext = context.applicationContext
        val prefs = PrefsStore(appContext)
        val downloadUrl = applyMirror(info.apkUrl, prefs.updateMirrorPrefix)

        executor.execute {
            val updatesDir = File(appContext.cacheDir, UPDATES_DIR).apply { mkdirs() }
            updatesDir.listFiles()?.forEach { runCatching { it.delete() } }

            val partFile = File(updatesDir, "LockSchedule-${info.versionName}.apk.part")
            val targetFile = File(updatesDir, "LockSchedule-${info.versionName}.apk")

            try {
                val conn = openConnectionFollowingRedirects(downloadUrl)
                val digest = MessageDigest.getInstance("SHA-256")
                var totalBytes = info.sizeBytes
                var downloaded = 0L

                try {
                    val code = conn.responseCode
                    if (code !in 200..299) {
                        throw IllegalStateException("下载失败 (HTTP $code)")
                    }
                    val contentLen = conn.contentLengthLong
                    if (contentLen > 0L) totalBytes = contentLen

                    conn.inputStream.use { input ->
                        FileOutputStream(partFile).use { output ->
                            val buf = ByteArray(16 * 1024)
                            var lastReportMs = 0L
                            while (true) {
                                val read = input.read(buf)
                                if (read <= 0) break
                                output.write(buf, 0, read)
                                digest.update(buf, 0, read)
                                downloaded += read

                                val now = System.currentTimeMillis()
                                if (now - lastReportMs >= 80L) {
                                    lastReportMs = now
                                    val pct = if (totalBytes > 0L) {
                                        ((downloaded * 100L) / totalBytes).toInt().coerceIn(0, 99)
                                    } else {
                                        0
                                    }
                                    val d = downloaded
                                    val t = totalBytes
                                    mainHandler.post { onProgress(pct, d, t) }
                                }
                            }
                            output.flush()
                        }
                    }
                } finally {
                    conn.disconnect()
                }

                if (info.sha256.isNotBlank()) {
                    val actual = digest.digest().joinToString("") { "%02x".format(it) }
                    if (!actual.equals(info.sha256.trim(), ignoreCase = true)) {
                        runCatching { partFile.delete() }
                        throw SecurityException("安装包校验失败，请重试")
                    }
                }

                if (!partFile.renameTo(targetFile)) {
                    partFile.copyTo(targetFile, overwrite = true)
                    runCatching { partFile.delete() }
                }

                val d = downloaded
                val t = if (totalBytes > 0L) totalBytes else downloaded
                mainHandler.post {
                    onProgress(100, d, t)
                    onResult(Result.success(targetFile))
                }
            } catch (e: Exception) {
                runCatching { partFile.delete() }
                mainHandler.post { onResult(Result.failure(e)) }
            }
        }
    }

    fun canInstallPackages(context: Context): Boolean {
        return context.packageManager.canRequestPackageInstalls()
    }

    fun createInstallIntent(context: Context, apkFile: File): Intent {
        val uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            apkFile
        )
        return Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }

    fun createUnknownSourcesSettingsIntent(context: Context): Intent {
        return Intent(
            Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
            Uri.parse("package:${context.packageName}")
        )
    }

    fun cleanupOldApks(context: Context) {
        val updatesDir = File(context.cacheDir, UPDATES_DIR)
        if (!updatesDir.exists()) return
        val cutoff = System.currentTimeMillis() - 24L * 3600_000L
        updatesDir.listFiles()?.forEach { file ->
            if (file.lastModified() < cutoff || file.name.contains(BuildConfig.VERSION_NAME)) {
                runCatching { file.delete() }
            }
        }
    }

    fun formatBytes(bytes: Long): String {
        if (bytes <= 0L) return ""
        val mb = bytes / (1024.0 * 1024.0)
        return if (mb >= 1.0) String.format("%.2f MB", mb) else String.format("%.0f KB", bytes / 1024.0)
    }

    private fun openConnectionFollowingRedirects(
        startUrl: String,
        maxRedirects: Int = 8
    ): HttpURLConnection {
        var currentUrl = startUrl
        repeat(maxRedirects) {
            val conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                requestMethod = "GET"
                setRequestProperty("User-Agent", "LockSchedule/${BuildConfig.VERSION_NAME}")
                setRequestProperty("Cache-Control", "no-cache")
            }
            val code = conn.responseCode
            if (code == HttpURLConnection.HTTP_MOVED_PERM ||
                code == HttpURLConnection.HTTP_MOVED_TEMP ||
                code == HttpURLConnection.HTTP_SEE_OTHER ||
                code == 307 ||
                code == 308
            ) {
                val loc = conn.getHeaderField("Location")
                conn.disconnect()
                if (loc.isNullOrBlank()) {
                    throw IllegalStateException("Redirect missing Location (HTTP $code)")
                }
                currentUrl = URL(URL(currentUrl), loc).toString()
            } else {
                return conn
            }
        }
        throw IllegalStateException("重定向次数过多")
    }
}
