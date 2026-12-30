package com.spike.lockschedule.sync

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.net.URI
import java.net.URL
import java.util.Locale

data class DiscoveredBridge(
    val url: String,
    val host: String,
    val pairingOpen: Boolean
)

data class BridgePairResult(
    val spaceId: String,
    val token: String,
    val serverName: String
)

sealed class BridgeFetchResult {
    data object NotModified : BridgeFetchResult()
    data class Success(val body: String, val etag: String) : BridgeFetchResult()
    data class AuthFailed(val message: String) : BridgeFetchResult()
    data class Error(val message: String, val shouldRetry: Boolean) : BridgeFetchResult()
}

data class BridgePushResult(
    val success: Boolean,
    val rev: String = "",
    val accepted: Int = 0,
    val duplicates: Int = 0,
    val headJsonl: String? = null,
    val authFailed: Boolean = false,
    val shouldRetry: Boolean = false,
    val errorMessage: String = ""
)

object LocalBridgeClient {
    const val DEFAULT_HTTP_PORT = 18730
    const val DEFAULT_DISCOVERY_PORT = 18731
    private const val DISCOVERY_QUERY = "LOCKSCHEDULE_DISCOVER_V1"
    private const val CONNECT_TIMEOUT_MS = 4_000
    private const val READ_TIMEOUT_MS = 8_000
    private const val MAX_BODY_BYTES = 4 * 1024 * 1024

    /**
     * Enforces transport security:
     * - `https://` allowed for any valid hostname (supports future Cloud Relay).
     * - `http://` allowed ONLY for loopback (`localhost`, `127.0.0.1`, `::1`) or RFC1918 private LAN IPv4 addresses.
     */
    fun validateBridgeUrl(rawUrl: String): Result<String> {
        val trimmed = rawUrl.trim().trimEnd('/')
        if (trimmed.isEmpty()) {
            return Result.failure(IllegalArgumentException("请输入电脑连接地址"))
        }
        val uri = try {
            URI(trimmed)
        } catch (_: Exception) {
            return Result.failure(IllegalArgumentException("地址格式无效"))
        }
        val scheme = uri.scheme?.lowercase(Locale.ROOT).orEmpty()
        val host = uri.host?.lowercase(Locale.ROOT).orEmpty()
        if (host.isEmpty()) {
            return Result.failure(IllegalArgumentException("地址缺少主机名或 IP"))
        }
        if (uri.rawQuery != null || uri.rawFragment != null || uri.rawUserInfo != null) {
            return Result.failure(IllegalArgumentException("连接地址不要包含参数、账号或锚点"))
        }
        if (uri.port != -1 && uri.port !in 1..65535) {
            return Result.failure(IllegalArgumentException("端口号超出范围"))
        }
        when (scheme) {
            "https" -> Unit
            "http" -> {
                if (!isLoopbackOrPrivateLanHost(host)) {
                    return Result.failure(
                        IllegalArgumentException("明文 http:// 仅允许本机或局域网 IP；公网地址请使用 https://")
                    )
                }
            }
            else -> return Result.failure(IllegalArgumentException("仅支持 http://（局域网）或 https://"))
        }
        return Result.success(trimmed)
    }

    internal fun isLoopbackOrPrivateLanHost(rawHost: String): Boolean {
        val host = rawHost.trim().removePrefix("[").removeSuffix("]").lowercase(Locale.ROOT)
        if (host == "localhost" || host == "::1") return true
        val parts = host.split('.')
        if (parts.size != 4) return false
        val octets = parts.map { part ->
            if (part.isEmpty() || part.length > 3 || !part.all { it in '0'..'9' }) return false
            val n = part.toIntOrNull() ?: return false
            if (n !in 0..255) return false
            n
        }
        val a = octets[0]
        val b = octets[1]
        return a == 127 ||
            a == 10 ||
            (a == 172 && b in 16..31) ||
            (a == 192 && b == 168)
    }

    fun discoverOnLan(timeoutMs: Int = 1_500): List<DiscoveredBridge> {
        val found = LinkedHashMap<String, DiscoveredBridge>()
        var socket: DatagramSocket? = null
        try {
            socket = DatagramSocket().apply {
                broadcast = true
                soTimeout = 350
            }
            val payload = DISCOVERY_QUERY.toByteArray(Charsets.UTF_8)
            val broadcastAddr = InetAddress.getByName("255.255.255.255")
            socket.send(DatagramPacket(payload, payload.size, broadcastAddr, DEFAULT_DISCOVERY_PORT))

            val deadline = System.currentTimeMillis() + timeoutMs.coerceIn(500, 4_000)
            val buf = ByteArray(2048)
            while (System.currentTimeMillis() < deadline) {
                try {
                    val pkt = DatagramPacket(buf, buf.size)
                    socket.receive(pkt)
                    val text = String(pkt.data, pkt.offset, pkt.length, Charsets.UTF_8)
                    val obj = StrictJson.parseObject(text).getOrNull() ?: continue
                    val port = (obj["port"] as? JsonValue.IntNum)?.value?.toInt() ?: DEFAULT_HTTP_PORT
                    if (port !in 1..65535) continue
                    val host = (obj["host"] as? JsonValue.Str)?.value.orEmpty().ifBlank { "PC" }
                    val pairingOpen = (obj["pairing_open"] as? JsonValue.Bool)?.value ?: false
                    val candidateIps = mutableListOf<String>()
                    val ipsVal = obj["ips"] as? JsonValue.Arr
                    if (ipsVal != null) {
                        for (item in ipsVal.items) {
                            val ip = (item as? JsonValue.Str)?.value.orEmpty()
                            if (isLoopbackOrPrivateLanHost(ip)) candidateIps.add(ip)
                        }
                    }
                    val senderIp = pkt.address?.hostAddress.orEmpty()
                    if (isLoopbackOrPrivateLanHost(senderIp)) {
                        candidateIps.add(0, senderIp)
                    }
                    val chosenIp = candidateIps.firstOrNull() ?: continue
                    val url = "http://$chosenIp:$port"
                    if (validateBridgeUrl(url).isSuccess) {
                        found[url] = DiscoveredBridge(url = url, host = host, pairingOpen = pairingOpen)
                    }
                } catch (_: SocketTimeoutException) {
                    // Keep listening until overall deadline.
                }
            }
        } catch (_: Exception) {
            // Discovery is best-effort; caller can still enter URL manually.
        } finally {
            runCatching { socket?.close() }
        }
        return found.values.toList()
    }

    fun pair(
        rawBaseUrl: String,
        code: String,
        deviceId: String,
        deviceName: String
    ): Result<BridgePairResult> {
        val baseUrl = validateBridgeUrl(rawBaseUrl).getOrElse { return Result.failure(it) }
        val cleanCode = code.trim()
        if (cleanCode.length != 6 || !cleanCode.all { it in '0'..'9' }) {
            return Result.failure(IllegalArgumentException("请输入 6 位数字配对码"))
        }
        val bodyObj = LinkedHashMap<String, JsonValue>().apply {
            put("code", JsonValue.Str(cleanCode))
            put("device_id", JsonValue.Str(deviceId))
            put("device_name", JsonValue.Str(deviceName.take(48)))
        }
        val bodyBytes = StrictJson.stringifyObject(bodyObj).toByteArray(Charsets.UTF_8)
        var conn: HttpURLConnection? = null
        return try {
            conn = openConnection("$baseUrl/v1/pair", "POST").apply {
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                setFixedLengthStreamingMode(bodyBytes.size)
            }
            conn.outputStream.use { it.write(bodyBytes) }
            val status = conn.responseCode
            val text = readStreamText(if (status in 200..299) conn.inputStream else conn.errorStream)
            val parsed = StrictJson.parseObject(text).getOrNull()
            if (status !in 200..299 || parsed == null) {
                val err = (parsed?.get("error") as? JsonValue.Str)?.value
                    ?.takeIf { it.isNotBlank() }
                    ?: "配对失败（HTTP $status）"
                return Result.failure(IllegalStateException(err))
            }
            val spaceId = (parsed["space_id"] as? JsonValue.Str)?.value.orEmpty()
            val token = (parsed["token"] as? JsonValue.Str)?.value.orEmpty()
            val serverName = (parsed["server_name"] as? JsonValue.Str)?.value.orEmpty().ifBlank { "PC" }
            if (spaceId.isBlank() || token.isBlank()) {
                return Result.failure(IllegalStateException("电脑返回了不完整的配对凭据"))
            }
            Result.success(BridgePairResult(spaceId = spaceId, token = token, serverName = serverName))
        } catch (e: Exception) {
            Result.failure(IllegalStateException("无法连接电脑：${e.javaClass.simpleName}"))
        } finally {
            conn?.disconnect()
        }
    }

    fun fetchHead(
        rawBaseUrl: String,
        token: String,
        spaceId: String,
        etag: String?
    ): BridgeFetchResult {
        val baseUrl = validateBridgeUrl(rawBaseUrl).getOrElse {
            return BridgeFetchResult.Error(it.message ?: "连接地址无效", shouldRetry = false)
        }
        var conn: HttpURLConnection? = null
        return try {
            conn = openConnection("$baseUrl/v1/sync/head", "GET").apply {
                setRequestProperty("Authorization", "Bearer $token")
                setRequestProperty("X-Space-Id", spaceId)
                if (!etag.isNullOrBlank()) {
                    setRequestProperty("If-None-Match", etag)
                }
            }
            when (val status = conn.responseCode) {
                HttpURLConnection.HTTP_NOT_MODIFIED -> BridgeFetchResult.NotModified
                HttpURLConnection.HTTP_OK -> {
                    val bytes = readStreamBytes(conn.inputStream, MAX_BODY_BYTES)
                        ?: return BridgeFetchResult.Error("远端日志体积异常", shouldRetry = false)
                    val decoded = StrictUtf8.decodeStrict(bytes).getOrElse {
                        return BridgeFetchResult.Error("远端日志不是有效 UTF-8", shouldRetry = false)
                    }
                    val respEtag = conn.getHeaderField("ETag").orEmpty()
                        .ifBlank { conn.getHeaderField("X-Head-Rev").orEmpty() }
                    BridgeFetchResult.Success(body = decoded, etag = respEtag)
                }
                HttpURLConnection.HTTP_UNAUTHORIZED, HttpURLConnection.HTTP_FORBIDDEN -> {
                    BridgeFetchResult.AuthFailed("配对已失效，请重新输入 6 位配对码")
                }
                else -> {
                    val errText = readStreamText(conn.errorStream)
                    val msg = StrictJson.parseObject(errText).getOrNull()
                        ?.let { (it["error"] as? JsonValue.Str)?.value }
                        ?.takeIf { it.isNotBlank() }
                        ?: "HTTP $status"
                    BridgeFetchResult.Error(msg, shouldRetry = status >= 500)
                }
            }
        } catch (e: Exception) {
            BridgeFetchResult.Error("暂时连不上电脑（离线待重试）", shouldRetry = true)
        } finally {
            conn?.disconnect()
        }
    }

    fun pushOps(
        rawBaseUrl: String,
        token: String,
        spaceId: String,
        opLines: List<String>
    ): BridgePushResult {
        val baseUrl = validateBridgeUrl(rawBaseUrl).getOrElse {
            return BridgePushResult(
                success = false,
                shouldRetry = false,
                errorMessage = it.message ?: "连接地址无效"
            )
        }
        val arr = opLines.map { JsonValue.Str(it) }
        val payloadObj = LinkedHashMap<String, JsonValue>().apply {
            put("ops", JsonValue.Arr(arr))
        }
        val bodyBytes = StrictJson.stringifyObject(payloadObj).toByteArray(Charsets.UTF_8)
        var conn: HttpURLConnection? = null
        return try {
            conn = openConnection("$baseUrl/v1/sync/ops", "POST").apply {
                doOutput = true
                setRequestProperty("Authorization", "Bearer $token")
                setRequestProperty("X-Space-Id", spaceId)
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                setFixedLengthStreamingMode(bodyBytes.size)
            }
            conn.outputStream.use { it.write(bodyBytes) }
            val status = conn.responseCode
            val text = readStreamText(if (status in 200..299) conn.inputStream else conn.errorStream)
            val parsed = StrictJson.parseObject(text).getOrNull()
            when {
                status in 200..299 && parsed != null -> {
                    val rev = (parsed["rev"] as? JsonValue.Str)?.value.orEmpty()
                    val accepted = (parsed["accepted"] as? JsonValue.IntNum)?.value?.toInt() ?: 0
                    val duplicates = (parsed["duplicates"] as? JsonValue.IntNum)?.value?.toInt() ?: 0
                    val headJsonl = (parsed["head_jsonl"] as? JsonValue.Str)?.value
                    BridgePushResult(
                        success = true,
                        rev = rev,
                        accepted = accepted,
                        duplicates = duplicates,
                        headJsonl = headJsonl
                    )
                }
                status == HttpURLConnection.HTTP_UNAUTHORIZED || status == HttpURLConnection.HTTP_FORBIDDEN -> {
                    BridgePushResult(
                        success = false,
                        authFailed = true,
                        shouldRetry = false,
                        errorMessage = "配对已失效，请重新输入 6 位配对码"
                    )
                }
                else -> {
                    val msg = (parsed?.get("error") as? JsonValue.Str)?.value
                        ?.takeIf { it.isNotBlank() }
                        ?: "上传失败（HTTP $status）"
                    BridgePushResult(
                        success = false,
                        shouldRetry = status >= 500 || status == 409,
                        errorMessage = msg
                    )
                }
            }
        } catch (_: Exception) {
            BridgePushResult(
                success = false,
                shouldRetry = true,
                errorMessage = "暂时连不上电脑（本地改动已保留）"
            )
        } finally {
            conn?.disconnect()
        }
    }

    private fun openConnection(fullUrl: String, method: String): HttpURLConnection {
        return (URL(fullUrl).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            useCaches = false
            instanceFollowRedirects = false
            setRequestProperty("Accept", "application/json, application/x-ndjson")
        }
    }

    private fun readStreamText(stream: InputStream?): String {
        val bytes = readStreamBytes(stream, MAX_BODY_BYTES) ?: return ""
        return String(bytes, Charsets.UTF_8)
    }

    private fun readStreamBytes(stream: InputStream?, maxBytes: Int): ByteArray? {
        if (stream == null) return ByteArray(0)
        return stream.use { ins ->
            val out = ByteArrayOutputStream()
            val buf = ByteArray(8192)
            var total = 0
            while (true) {
                val n = ins.read(buf)
                if (n < 0) break
                total += n
                if (total > maxBytes) return null
                out.write(buf, 0, n)
            }
            out.toByteArray()
        }
    }
}
