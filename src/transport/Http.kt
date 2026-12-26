package mcp4k.transport

import io.ktor.client.HttpClient
import io.ktor.client.plugins.timeout
import io.ktor.client.plugins.HttpTimeoutConfig
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.prepareRequest
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.Url
import io.ktor.http.isSuccess
import io.ktor.http.takeFrom
import io.ktor.util.AttributeKey
import mcp4k.util.isLoopback
import mcp4k.util.origin
import mcp4k.util.resolve

enum class RedirectPolicy {
    /** 只跟随同源（或同主机 http→https 升级）的重定向，避免凭据泄露给其他站点。 */
    SameOrigin,

    /** 跟随任意站点的重定向；跨源时会去掉认证头。 */
    Follow,
}

private val derivedKey = AttributeKey<HttpClient>("mcp4k.derivedClient")

/** 派生一个共享引擎的客户端：由 SDK 自己处理重定向与错误状态。每个 HttpClient 只派生一次。 */
internal fun HttpClient.forMcp(): HttpClient = attributes.computeIfAbsent(derivedKey) {
    config {
        followRedirects = false
        expectSuccess = false
    }
}

/** SSE 流可能长期静默，超时由协议层负责。 */
internal fun HttpRequestBuilder.withoutTimeouts() {
    timeout {
        requestTimeoutMillis = HttpTimeoutConfig.INFINITE_TIMEOUT_MS
        socketTimeoutMillis = HttpTimeoutConfig.INFINITE_TIMEOUT_MS
    }
}

/** 已完整读入内存的响应。 */
class HttpReply internal constructor(
    val url: String,
    val status: Int,
    val statusText: String,
    val headers: Headers,
    val body: String,
) {
    val isSuccess: Boolean get() = status in 200..299
}

internal suspend fun HttpResponse.toReply(url: Url, readBody: Boolean = true) =
    HttpReply(url.toString(), status.value, status.description, headers, if (readBody) bodyAsText() else "")

private const val MAX_REDIRECTS = 5
private val redirectStatuses = setOf(301, 302, 303, 307, 308)

private fun redirectTarget(from: Url, status: Int, headers: Headers): Url? {
    if (status !in redirectStatuses) return null
    return headers[HttpHeaders.Location]?.let(from::resolve)
}

internal fun isWithinOrigin(from: Url, to: Url): Boolean {
    if (from.origin == to.origin) return true
    return from.protocol.name == "http" && to.protocol.name == "https" && from.host.equals(to.host, ignoreCase = true) &&
        from.port == from.protocol.defaultPort && to.port == to.protocol.defaultPort
}

/**
 * 发送请求并在响应体可用期间执行 [handle]；必要时按 [policy] 跟随重定向。
 *
 * [configure] 对每一跳都会执行一次，因此签名类的头可以按目标地址重新生成。
 */
internal suspend fun <T> HttpClient.exchange(
    url: Url,
    method: HttpMethod,
    policy: RedirectPolicy = RedirectPolicy.SameOrigin,
    configure: suspend HttpRequestBuilder.(Url) -> Unit,
    handle: suspend (HttpResponse) -> T,
): T {
    var current = url
    var hops = 0
    while (true) {
        val target = current
        val builder = HttpRequestBuilder()
        builder.url.takeFrom(target)
        builder.method = method
        builder.configure(target)
        if (target.origin != url.origin && !isWithinOrigin(url, target)) {
            builder.headers.remove(HttpHeaders.Authorization)
            builder.headers.remove("DPoP")
        }
        var next: Url? = null
        val result = forMcp().prepareRequest(builder).execute { response ->
            val status = response.status.value
            next = redirectTarget(target, status, response.headers)?.takeIf { to ->
                val keepsMethod = method == HttpMethod.Get || status == 307 || status == 308
                val keepsUser = to.user == null && to.password == null || to.user == target.user && to.password == target.password
                hops < MAX_REDIRECTS && keepsMethod && keepsUser && (policy == RedirectPolicy.Follow || isWithinOrigin(target, to))
            }
            if (next == null) handle(response) else null
        }
        current = next ?: @Suppress("UNCHECKED_CAST") return result as T
        hops++
    }
}

internal suspend fun HttpClient.fetch(
    url: Url,
    method: HttpMethod,
    configure: suspend HttpRequestBuilder.(Url) -> Unit = {},
): HttpReply = exchange(url, method, configure = configure) { it.toReply(url) }

/** 对未跟随的重定向给出可操作的说明。 */
internal fun HttpReply.unfollowedRedirect(): String? {
    val from = Url(url)
    val target = redirectTarget(from, status, headers) ?: return null
    val address = target.origin + target.encodedPath
    if (target.protocol.name == "http" && from.protocol.name == "https") {
        return "Redirect from https to plain http not followed; try ${address.replaceFirst("http:", "https:")} as the endpoint"
    }
    return "Redirect to $address not followed; use that URL as the endpoint if it is the intended server"
}

/** 去掉参数后的媒体类型，小写。 */
internal fun mediaType(value: String?): String? = value?.substringBefore(';')?.trim()?.lowercase()?.ifEmpty { null }

internal val EVENT_STREAM: String = ContentType.Text.EventStream.toString()
internal val JSON_TYPE: String = ContentType.Application.Json.toString()

internal val HttpResponse.isEventStream: Boolean
    get() = status.isSuccess() && mediaType(headers[HttpHeaders.ContentType]) == EVENT_STREAM

internal fun Url.allowsCredentials(): Boolean = protocol.name == "https" || isLoopback
