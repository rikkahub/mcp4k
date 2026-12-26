package mcp4k.ext

import mcp4k.util.GenericUri
import mcp4k.util.decodeUtf8OrNull
import mcp4k.util.percentDecode
import mcp4k.util.percentEncode
import mcp4k.util.toPercent

private const val MANIFEST_SUFFIX = "/SKILL.md"

internal fun canonicalUri(uri: String): String? = GenericUri.parse(uri)?.toString()

/** 技能目录的 URI（不带结尾斜杠）；不是 SKILL.md 地址时返回 null。 */
internal fun skillRootUri(skillMdUri: String): String? = canonicalUri(skillMdUri)
    ?.takeIf { it.endsWith(MANIFEST_SUFFIX) }?.removeSuffix(MANIFEST_SUFFIX)?.takeUnless { it.endsWith('/') }

internal fun lastSegmentOf(rootUri: String): String {
    val uri = GenericUri.parse(rootUri) ?: return ""
    val segment = if (uri.path.isEmpty() || uri.path == "/") uri.authority.orEmpty().substringAfterLast('@') else uri.path.substringAfterLast('/')
    return percentDecode(segment) ?: segment
}

/** 拒绝任何可能逃出技能目录的路径，包括编码后的 `..` 与斜杠。 */
internal fun isWithin(rootUri: String, uri: String): Boolean {
    val canonical = canonicalUri(uri) ?: return false
    if (!canonical.startsWith("$rootUri/")) return false
    return canonical.substring(rootUri.length + 1).split('/').all { segment ->
        val decoded = percentDecode(segment) ?: segment
        decoded.isNotEmpty() && decoded != "." && decoded != ".." && '/' !in decoded && '\u0000' !in decoded
    }
}

/** 统一同一文件的不同百分号写法，用于比较。 */
internal fun skillFileKey(rootUri: String, uri: String): String? {
    val canonical = (GenericUri.parse(uri) ?: return null).withoutFragment().toString()
    if ('?' in canonical || !canonical.startsWith("$rootUri/")) return canonical
    return "$rootUri/" + canonical.substring(rootUri.length + 1).split('/').joinToString("/", transform = ::keyOfSegment)
}

internal fun resolveSkillRef(rootUri: String, reference: String): String? = GenericUri.parse("$rootUri/")?.resolve(reference)?.withoutFragment()?.toString()

private val escapeRun = Regex("(?:%[0-9A-Fa-f]{2})+")

private fun encodePathText(text: String) = percentEncode(text) {
    it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it in "_!$&'()*+,.:;=@[]|~-"
}

private fun keyOfSegment(segment: String): String = buildString {
    var position = 0
    for (run in escapeRun.findAll(segment)) {
        append(encodePathText(segment.substring(position, run.range.first)))
        val bytes = run.value.split('%').drop(1).map { it.toInt(16).toByte() }.toByteArray()
        var at = 0
        while (at < bytes.size) {
            val lead = bytes[at].toInt() and 0xFF
            val width = when {
                lead >= 0xF0 -> 4
                lead >= 0xE0 -> 3
                lead >= 0xC0 -> 2
                else -> 1
            }
            val decoded = if (at + width <= bytes.size) bytes.copyOfRange(at, at + width).decodeUtf8OrNull() else null
            if (decoded != null) {
                append(encodePathText(decoded))
                at += width
            } else {
                // 不是合法 UTF-8 的转义保持原样，再编码一次以免与其他写法混淆
                append("%25").append(bytes[at].toPercent().drop(1))
                at++
            }
        }
        position = run.range.last + 1
    }
    append(encodePathText(segment.substring(position)))
}
