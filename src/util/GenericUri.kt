package mcp4k.util

/**
 * 任意协议的 URI（如 `skill://name/SKILL.md`），按 WHATWG URL 规则规范化。
 *
 * Ktor 的 `Url` 面向 HTTP，不能可靠处理自定义协议。
 */
internal class GenericUri private constructor(
    val scheme: String,
    val authority: String?,
    val path: String,
    val query: String?,
    val fragment: String?,
) {
    fun withoutFragment() = GenericUri(scheme, authority, path, query, null)

    fun resolve(reference: String): GenericUri? {
        val ref = clean(reference)
        if (schemePattern.find(ref) != null) return parse(ref)
        if (authority == null && !path.startsWith('/')) return null // 如 urn:，没有层级
        val end = ref.indexOfAny(charArrayOf('?', '#')).let { if (it < 0) ref.length else it }
        val refPath = ref.substring(0, end)
        val suffix = ref.substring(end)
        val prefix = scheme + ":" + (authority?.let { "//$it" } ?: "")
        return when {
            refPath.startsWith("//") -> parse("$scheme:$ref")
            refPath.startsWith('/') -> parse(prefix + ref)
            refPath.isEmpty() -> parse(prefix + path + (query?.takeUnless { suffix.startsWith('?') }?.let { "?$it" } ?: "") + suffix)
            else -> parse(prefix + path.substringBeforeLast('/', "") + "/" + ref)
        }
    }

    override fun toString(): String = buildString {
        append(scheme).append(':')
        authority?.let { append("//").append(it) }
        append(path)
        query?.let { append('?').append(it) }
        fragment?.let { append('#').append(it) }
    }

    companion object {
        private val schemePattern = Regex("^[A-Za-z][A-Za-z0-9+.\\-]*:")
        private val defaultPorts = mapOf("http" to ":80", "https" to ":443", "ws" to ":80", "wss" to ":443", "ftp" to ":21", "file" to "")

        private fun clean(text: String) = text.trim { it <= ' ' }.filterNot { it == '\t' || it == '\n' || it == '\r' }

        fun parse(text: String): GenericUri? {
            val input = clean(text)
            val scheme = schemePattern.find(input)?.value?.dropLast(1)?.lowercase() ?: return null
            var rest = input.substring(scheme.length + 1)
            val fragment = rest.substringAfter('#', "").takeIf { '#' in rest }?.let { encode(it, " \"<>`") }
            rest = rest.substringBefore('#')
            val query = rest.substringAfter('?', "").takeIf { '?' in rest }?.let { encode(it, " \"<>'") }
            rest = rest.substringBefore('?')

            val defaultPort = defaultPorts[scheme]
            val special = defaultPort != null
            if (special) {
                rest = rest.replace('\\', '/')
                if (scheme != "file") rest = "//" + rest.trimStart('/')
            }
            if (!rest.startsWith("//")) {
                val path = if (rest.startsWith('/')) normalizePath(rest) else rest
                return GenericUri(scheme, null, path, query, fragment)
            }
            val slash = rest.indexOf('/', 2).let { if (it < 0) rest.length else it }
            var authority = rest.substring(2, slash)
            val path = rest.substring(slash)
            if (authority.any { it <= ' ' || it in "<>\\^|\"`{}" }) return null
            if (special) {
                authority = authority.lowercase().removeSuffix(defaultPort).removeSuffix(":")
                if (authority.isEmpty() && scheme != "file") return null
            } else {
                authority = encode(authority, "")
            }
            return GenericUri(scheme, authority, if (path.isEmpty()) if (special) "/" else "" else normalizePath(path), query, fragment)
        }

        private fun normalizePath(path: String): String {
            val segments = path.substring(1).split('/')
            val result = mutableListOf<String>()
            segments.forEachIndexed { index, segment ->
                val last = index == segments.lastIndex
                when (segment.replace("%2e", ".", ignoreCase = true)) {
                    "." -> if (last) result += ""
                    ".." -> {
                        result.removeLastOrNull()
                        if (last) result += ""
                    }
                    else -> result += encode(segment, " \"#<>?`{}^")
                }
            }
            return result.joinToString("/", prefix = "/")
        }

        private fun encode(text: String, unsafe: String): String =
            if (text.all { it > ' ' && it < '\u007F' && it !in unsafe }) text else percentEncode(text) { it > ' ' && it < '\u007F' && it !in unsafe }
    }
}

internal inline fun percentEncode(text: String, keep: (Char) -> Boolean): String = buildString {
    for (byte in text.encodeToByteArray()) {
        val value = byte.toInt() and 0xFF
        if (keep(value.toChar())) append(value.toChar()) else append(byte.toPercent())
    }
}

internal fun Byte.toPercent(): String = "%" + (toInt() and 0xFF).toString(16).uppercase().padStart(2, '0')

/** 严格的百分号解码；转义不完整或不是合法 UTF-8 时返回 null。 */
internal fun percentDecode(text: String): String? {
    if ('%' !in text) return text
    val bytes = mutableListOf<Byte>()
    var i = 0
    while (i < text.length) {
        if (text[i] == '%') {
            if (i + 3 > text.length) return null
            val high = text[i + 1].digitToIntOrNull(16) ?: return null
            val low = text[i + 2].digitToIntOrNull(16) ?: return null
            bytes += (high * 16 + low).toByte()
            i += 3
        } else {
            val size = if (text[i].isHighSurrogate() && i + 1 < text.length) 2 else 1
            text.substring(i, i + size).encodeToByteArray().forEach { bytes += it }
            i += size
        }
    }
    return bytes.toByteArray().decodeUtf8OrNull()
}

internal fun ByteArray.decodeUtf8OrNull(): String? = try {
    decodeToString(throwOnInvalidSequence = true)
} catch (_: CharacterCodingException) {
    null
}
