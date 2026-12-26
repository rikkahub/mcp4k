package mcp4k.util

import io.ktor.http.URLBuilder
import io.ktor.http.URLParserException
import io.ktor.http.Url
import io.ktor.http.takeFrom

private val absoluteUrl = Regex("^[A-Za-z][A-Za-z0-9+.\\-]*://.+")

/** Ktor 会把相对地址补成 localhost，这里只接受带协议的绝对地址。 */
internal fun parseAbsoluteUrl(value: String): Url? {
    if (!absoluteUrl.containsMatchIn(value)) return null
    return try {
        Url(value).takeIf { it.host.isNotEmpty() }
    } catch (_: URLParserException) {
        null
    } catch (_: IllegalArgumentException) {
        null // 端口越界等
    }
}

internal fun requireAbsoluteUrl(value: String, what: String): Url =
    requireNotNull(parseAbsoluteUrl(value)) { "$what is not an absolute URL: $value" }

internal val Url.origin: String
    get() {
        val name = if (':' in host && !host.startsWith("[")) "[$host]" else host
        val suffix = if (port == protocol.defaultPort) "" else ":$port"
        return "${protocol.name.lowercase()}://${name.lowercase()}$suffix"
    }

/** 与浏览器 URL API 一致：没有路径时为 `/`。 */
internal val Url.pathOrRoot: String get() = encodedPath.ifEmpty { "/" }

internal val Url.isLoopback: Boolean
    get() = when (val name = host.lowercase().removeSurrounding("[", "]")) {
        "localhost", "127.0.0.1", "::1" -> true
        else -> name.endsWith(".localhost")
    }

internal fun Url.resolve(reference: String): Url? = try {
    URLBuilder(this).apply {
        parameters.clear()
        fragment = ""
        takeFrom(reference)
    }.build()
} catch (_: URLParserException) {
    null
} catch (_: IllegalArgumentException) {
    null
}
