package com.spike.lockschedule.sync

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.security.MessageDigest
import java.util.Base64

sealed class JsonValue {
    data class Obj(val entries: LinkedHashMap<String, JsonValue>) : JsonValue()
    data class Arr(val items: List<JsonValue>) : JsonValue()
    data class Str(val value: String) : JsonValue()
    data class IntNum(val value: Long, val raw: String = value.toString()) : JsonValue()
    data class DecNum(val raw: String) : JsonValue()
    data class Bool(val value: Boolean) : JsonValue()
    data object Null : JsonValue()
}

/**
 * Strict RFC 8259 JSON parser and single-line canonical serializer with zero Android/third-party deps.
 * Rejects duplicate keys, trailing commas, trailing garbage, leading zeros, NaN/Infinity,
 * unescaped control characters, invalid escapes, lone UTF-16 surrogates, and excessive nesting.
 */
object StrictJson {
    private const val MAX_DEPTH = 64

    fun parse(input: String): Result<JsonValue> = try {
        val parser = Parser(input)
        val value = parser.parseValue(0)
        parser.skipWhitespace()
        if (!parser.isAtEnd()) {
            throw JsonParseException("JSON 末尾存在多余内容")
        }
        Result.success(value)
    } catch (e: JsonParseException) {
        Result.failure(IllegalArgumentException(e.message ?: "JSON 格式无效"))
    }

    fun parseObject(input: String): Result<LinkedHashMap<String, JsonValue>> {
        val parsed = parse(input)
        if (parsed.isFailure) return Result.failure(parsed.exceptionOrNull()!!)
        val obj = parsed.getOrThrow() as? JsonValue.Obj
            ?: return Result.failure(IllegalArgumentException("JSON 根节点必须是对象"))
        return Result.success(obj.entries)
    }

    fun stringify(value: JsonValue): String {
        val sb = StringBuilder()
        writeValue(sb, value)
        return sb.toString()
    }

    fun stringifyObject(map: Map<String, JsonValue>): String {
        val sb = StringBuilder()
        writeObject(sb, map)
        return sb.toString()
    }

    private fun writeValue(sb: StringBuilder, value: JsonValue) {
        when (value) {
            is JsonValue.Obj -> writeObject(sb, value.entries)
            is JsonValue.Arr -> {
                sb.append('[')
                value.items.forEachIndexed { idx, item ->
                    if (idx > 0) sb.append(',')
                    writeValue(sb, item)
                }
                sb.append(']')
            }
            is JsonValue.Str -> writeString(sb, value.value)
            is JsonValue.IntNum -> sb.append(value.value)
            is JsonValue.DecNum -> sb.append(value.raw)
            is JsonValue.Bool -> sb.append(value.value)
            is JsonValue.Null -> sb.append("null")
        }
    }

    private fun writeObject(sb: StringBuilder, map: Map<String, JsonValue>) {
        sb.append('{')
        var first = true
        for ((k, v) in map) {
            if (!first) sb.append(',')
            first = false
            writeString(sb, k)
            sb.append(':')
            writeValue(sb, v)
        }
        sb.append('}')
    }

    fun writeString(sb: StringBuilder, s: String) {
        sb.append('"')
        var i = 0
        while (i < s.length) {
            val c = s[i]
            when (c) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\b' -> sb.append("\\b")
                '\u000C' -> sb.append("\\f")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> {
                    when {
                        c.code < 0x20 -> {
                            sb.append(String.format("\\u%04x", c.code))
                        }
                        c.isHighSurrogate() -> {
                            if (i + 1 >= s.length || !s[i + 1].isLowSurrogate()) {
                                throw IllegalArgumentException("字符串包含孤立代理项")
                            }
                            sb.append(c)
                            sb.append(s[i + 1])
                            i++
                        }
                        c.isLowSurrogate() -> {
                            throw IllegalArgumentException("字符串包含孤立代理项")
                        }
                        else -> sb.append(c)
                    }
                }
            }
            i++
        }
        sb.append('"')
    }

    fun deepEquals(a: JsonValue, b: JsonValue): Boolean {
        return when {
            a is JsonValue.Obj && b is JsonValue.Obj -> {
                if (a.entries.size != b.entries.size) return false
                a.entries.all { (k, va) ->
                    val vb = b.entries[k] ?: return@all false
                    deepEquals(va, vb)
                }
            }
            a is JsonValue.Arr && b is JsonValue.Arr -> {
                if (a.items.size != b.items.size) return false
                a.items.indices.all { i -> deepEquals(a.items[i], b.items[i]) }
            }
            a is JsonValue.Str && b is JsonValue.Str -> a.value == b.value
            a is JsonValue.IntNum && b is JsonValue.IntNum -> a.value == b.value
            a is JsonValue.DecNum && b is JsonValue.DecNum -> a.raw == b.raw
            a is JsonValue.Bool && b is JsonValue.Bool -> a.value == b.value
            a is JsonValue.Null && b is JsonValue.Null -> true
            else -> false
        }
    }

    private class JsonParseException(message: String) : RuntimeException(message)

    private class Parser(private val s: String) {
        private var pos = 0

        fun isAtEnd(): Boolean = pos >= s.length

        fun skipWhitespace() {
            while (pos < s.length) {
                when (s[pos]) {
                    ' ', '\t', '\r', '\n' -> pos++
                    else -> return
                }
            }
        }

        fun parseValue(depth: Int): JsonValue {
            if (depth > MAX_DEPTH) throw JsonParseException("JSON 嵌套层级过深")
            skipWhitespace()
            if (isAtEnd()) throw JsonParseException("JSON 内容不完整")
            return when (val c = s[pos]) {
                '{' -> parseObjectValue(depth + 1)
                '[' -> parseArrayValue(depth + 1)
                '"' -> JsonValue.Str(parseString())
                't' -> parseLiteral("true", JsonValue.Bool(true))
                'f' -> parseLiteral("false", JsonValue.Bool(false))
                'n' -> parseLiteral("null", JsonValue.Null)
                '-', in '0'..'9' -> parseNumber()
                else -> throw JsonParseException("JSON 语法无效")
            }
        }

        private fun parseObjectValue(depth: Int): JsonValue.Obj {
            pos++ // consume '{'
            val map = LinkedHashMap<String, JsonValue>()
            skipWhitespace()
            if (peek() == '}') {
                pos++
                return JsonValue.Obj(map)
            }
            while (true) {
                skipWhitespace()
                if (peek() != '"') throw JsonParseException("JSON 对象键必须是字符串")
                val key = parseString()
                if (map.containsKey(key)) {
                    throw JsonParseException("JSON 对象包含重复键")
                }
                skipWhitespace()
                expect(':')
                val value = parseValue(depth)
                map[key] = value
                skipWhitespace()
                when (peek()) {
                    ',' -> pos++
                    '}' -> {
                        pos++
                        return JsonValue.Obj(map)
                    }
                    else -> throw JsonParseException("JSON 对象缺少逗号或右括号")
                }
            }
        }

        private fun parseArrayValue(depth: Int): JsonValue.Arr {
            pos++ // consume '['
            val list = ArrayList<JsonValue>()
            skipWhitespace()
            if (peek() == ']') {
                pos++
                return JsonValue.Arr(list)
            }
            while (true) {
                val value = parseValue(depth)
                list.add(value)
                skipWhitespace()
                when (peek()) {
                    ',' -> pos++
                    ']' -> {
                        pos++
                        return JsonValue.Arr(list)
                    }
                    else -> throw JsonParseException("JSON 数组缺少逗号或右括号")
                }
            }
        }

        private fun parseString(): String {
            expect('"')
            val sb = StringBuilder()
            while (pos < s.length) {
                val c = s[pos++]
                when {
                    c == '"' -> return sb.toString()
                    c.code < 0x20 -> throw JsonParseException("JSON 字符串包含未转义控制字符")
                    c == '\\' -> {
                        if (pos >= s.length) throw JsonParseException("JSON 字符串转义不完整")
                        when (val esc = s[pos++]) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            '/' -> sb.append('/')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                val codeUnit = readHex4()
                                val ch = codeUnit.toChar()
                                if (ch.isHighSurrogate()) {
                                    if (pos + 1 >= s.length || s[pos] != '\\' || s[pos + 1] != 'u') {
                                        throw JsonParseException("JSON 字符串包含孤立高代理项")
                                    }
                                    pos += 2
                                    val low = readHex4().toChar()
                                    if (!low.isLowSurrogate()) {
                                        throw JsonParseException("JSON 字符串代理项对无效")
                                    }
                                    sb.append(ch)
                                    sb.append(low)
                                } else if (ch.isLowSurrogate()) {
                                    throw JsonParseException("JSON 字符串包含孤立低代理项")
                                } else {
                                    sb.append(ch)
                                }
                            }
                            else -> throw JsonParseException("JSON 字符串转义无效")
                        }
                    }
                    c.isHighSurrogate() -> {
                        if (pos >= s.length || !s[pos].isLowSurrogate()) {
                            throw JsonParseException("JSON 字符串包含孤立高代理项")
                        }
                        sb.append(c)
                        sb.append(s[pos++])
                    }
                    c.isLowSurrogate() -> throw JsonParseException("JSON 字符串包含孤立低代理项")
                    else -> sb.append(c)
                }
            }
            throw JsonParseException("JSON 字符串未闭合")
        }

        private fun readHex4(): Int {
            if (pos + 4 > s.length) throw JsonParseException("JSON Unicode 转义不完整")
            var acc = 0
            for (i in 0 until 4) {
                val d = hexDigit(s[pos++])
                if (d < 0) throw JsonParseException("JSON Unicode 转义无效")
                acc = (acc shl 4) or d
            }
            return acc
        }

        private fun parseNumber(): JsonValue {
            val start = pos
            if (s[pos] == '-') pos++
            if (pos >= s.length) throw JsonParseException("JSON 数字不完整")
            when (s[pos]) {
                '0' -> {
                    pos++
                    if (pos < s.length && s[pos] in '0'..'9') {
                        throw JsonParseException("JSON 数字不允许前导零")
                    }
                }
                in '1'..'9' -> {
                    while (pos < s.length && s[pos] in '0'..'9') pos++
                }
                else -> throw JsonParseException("JSON 数字格式无效")
            }
            var isDecimal = false
            if (pos < s.length && s[pos] == '.') {
                isDecimal = true
                pos++
                if (pos >= s.length || s[pos] !in '0'..'9') {
                    throw JsonParseException("JSON 小数部分无效")
                }
                while (pos < s.length && s[pos] in '0'..'9') pos++
            }
            if (pos < s.length && (s[pos] == 'e' || s[pos] == 'E')) {
                isDecimal = true
                pos++
                if (pos < s.length && (s[pos] == '+' || s[pos] == '-')) pos++
                if (pos >= s.length || s[pos] !in '0'..'9') {
                    throw JsonParseException("JSON 指数部分无效")
                }
                while (pos < s.length && s[pos] in '0'..'9') pos++
            }
            val raw = s.substring(start, pos)
            if (!isDecimal) {
                val asLong = raw.toLongOrNull()
                if (asLong != null) return JsonValue.IntNum(asLong, raw)
            }
            return JsonValue.DecNum(raw)
        }

        private fun parseLiteral(literal: String, value: JsonValue): JsonValue {
            if (!s.startsWith(literal, startIndex = pos)) {
                throw JsonParseException("JSON 字面量无效")
            }
            pos += literal.length
            return value
        }

        private fun expect(expected: Char) {
            if (pos >= s.length || s[pos] != expected) {
                throw JsonParseException("JSON 语法无效")
            }
            pos++
        }

        private fun peek(): Char = if (pos < s.length) s[pos] else '\u0000'
    }

    internal fun hexDigit(c: Char): Int = when (c) {
        in '0'..'9' -> c - '0'
        in 'a'..'f' -> 10 + (c - 'a')
        in 'A'..'F' -> 10 + (c - 'A')
        else -> -1
    }
}

/**
 * Strict RFC 4648 standard Base64 codec.
 * Allows only '\r' and '\n' as line wraps; rejects spaces, tabs, URL-safe chars, bad padding,
 * data after padding, lengths not divisible by 4, and non-zero unused padding bits.
 */
object StrictBase64 {
    fun encodeNoWrap(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)

    fun decodeStrict(input: String, maxBytes: Long): Result<ByteArray> = runCatching {
        val compact = input.replace("\r", "").replace("\n", "")
        require(compact.length <= (maxBytes + 2) / 3 * 4)
        val bytes = Base64.getDecoder().decode(compact)
        require(bytes.size <= maxBytes && encodeNoWrap(bytes) == compact)
        bytes
    }
}

object StrictUtf8 {
    fun decodeStrict(bytes: ByteArray): Result<String> {
        return try {
            val decoder = Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
            Result.success(decoder.decode(ByteBuffer.wrap(bytes)).toString())
        } catch (_: CharacterCodingException) {
            Result.failure(IllegalArgumentException("UTF-8 编码无效"))
        }
    }

    fun isValidStream(input: InputStream): Boolean {
        val decoder = Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        val raw = ByteArray(16 * 1024)
        val inBuf = ByteBuffer.allocate(32 * 1024)
        val outBuf = CharBuffer.allocate(32 * 1024)
        return try {
            while (true) {
                val read = input.read(raw)
                if (read < 0) break
                var offset = 0
                while (offset < read) {
                    val toPut = minOf(read - offset, inBuf.remaining())
                    inBuf.put(raw, offset, toPut)
                    offset += toPut
                    inBuf.flip()
                    while (true) {
                        outBuf.clear()
                        val res = decoder.decode(inBuf, outBuf, false)
                        if (res.isError) return false
                        if (res.isUnderflow) break
                    }
                    inBuf.compact()
                }
            }
            inBuf.flip()
            while (true) {
                outBuf.clear()
                val res = decoder.decode(inBuf, outBuf, true)
                if (res.isError) return false
                if (res.isUnderflow) break
            }
            outBuf.clear()
            !decoder.flush(outBuf).isError
        } catch (_: Exception) {
            false
        }
    }

    fun isValidFile(file: File): Boolean = FileInputStream(file).use { isValidStream(it) }

    fun readUtf8StrictBounded(input: InputStream, maxBytes: Long): Result<String> {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        var total = 0L
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            total += n
            if (total > maxBytes) {
                return Result.failure(IllegalArgumentException("响应体超过大小上限"))
            }
            out.write(buf, 0, n)
        }
        return decodeStrict(out.toByteArray())
    }
}

object GitSha1 {
    private val SHA40_REGEX = Regex("^[0-9a-f]{40}$")

    fun isValidSha40(sha: String): Boolean = SHA40_REGEX.matches(sha)

    fun computeBlobSha1(bytes: ByteArray): String {
        val md = MessageDigest.getInstance("SHA-1")
        val header = "blob ${bytes.size}\u0000".toByteArray(Charsets.US_ASCII)
        md.update(header)
        md.update(bytes)
        return toLowerHex(md.digest())
    }

    fun computeBlobSha1(file: File, byteLength: Long): String {
        val md = MessageDigest.getInstance("SHA-1")
        val header = "blob $byteLength\u0000".toByteArray(Charsets.US_ASCII)
        md.update(header)
        val buf = ByteArray(16 * 1024)
        var counted = 0L
        FileInputStream(file).use { fis ->
            while (true) {
                val n = fis.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
                counted += n
            }
        }
        require(counted == byteLength) { "文件长度校验不一致" }
        return toLowerHex(md.digest())
    }

    private fun toLowerHex(bytes: ByteArray): String {
        val chars = CharArray(bytes.size * 2)
        val hex = "0123456789abcdef"
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xFF
            chars[i * 2] = hex[v ushr 4]
            chars[i * 2 + 1] = hex[v and 0x0F]
        }
        return String(chars)
    }
}

object UrlSegmentEncoder {
    fun encodePathSegments(path: String): String =
        path.split("/").joinToString("/") { encodeQueryValue(it) }

    fun encodeQueryValue(value: String): String {
        val bytes = value.toByteArray(Charsets.UTF_8)
        val sb = StringBuilder(bytes.size)
        val hex = "0123456789ABCDEF"
        for (b in bytes) {
            val u = b.toInt() and 0xFF
            val ch = u.toChar()
            if (ch in 'A'..'Z' || ch in 'a'..'z' || ch in '0'..'9' || ch == '-' || ch == '.' || ch == '_' || ch == '~') {
                sb.append(ch)
            } else {
                sb.append('%')
                sb.append(hex[u ushr 4])
                sb.append(hex[u and 0x0F])
            }
        }
        return sb.toString()
    }
}
