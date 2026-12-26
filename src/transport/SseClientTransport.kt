@file:OptIn(ExperimentalAtomicApi::class)

package mcp4k.transport

import io.ktor.client.HttpClient
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.Url
import io.ktor.http.content.TextContent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.serialization.SerializationException
import mcp4k.auth.AuthProvider
import mcp4k.auth.AuthorizationCallback
import mcp4k.client.TokenTracker
import mcp4k.protocol.AuthSeam
import mcp4k.types.JsonRpcMessage
import mcp4k.types.McpException
import mcp4k.types.McpHttpException
import mcp4k.types.McpSdkException
import mcp4k.types.SdkErrorCode
import mcp4k.util.origin
import mcp4k.util.requireAbsoluteUrl
import mcp4k.util.resolve
import kotlin.concurrent.Volatile
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.coroutines.EmptyCoroutineContext

data class SseOptions(
    val authProvider: AuthProvider? = null,
    val headers: Map<String, String> = emptyMap(),
    val redirectPolicy: RedirectPolicy = RedirectPolicy.SameOrigin,
)

/**
 * 2024-11-05 版的 HTTP+SSE 传输，仅用于连接尚未升级的旧服务器。
 *
 * 通常先尝试 [StreamableHttpClientTransport]，失败后再使用它。流中断后连接即关闭，不会自动重连。
 */
class SseClientTransport(
    url: String,
    private val httpClient: HttpClient,
    private val options: SseOptions = SseOptions(),
) : Transport {
    private val url: Url = requireAbsoluteUrl(url, "SSE endpoint")
    private val auth = HttpAuthSession(url, httpClient, options.authProvider, reauthorizeOnInsufficientScope = true, maxStepUps = 1)
    private val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
    private val listenerRef = AtomicReference<TransportListener?>(null)

    @Volatile
    private var endpoint: Url? = null

    @Volatile
    private var protocolVersion: String? = null

    internal val tokenTracker: TokenTracker get() = auth.tokenTracker

    override fun setProtocolVersion(version: String) {
        protocolVersion = version
    }

    override suspend fun start(listener: TransportListener) {
        check(listenerRef.compareAndSet(null, listener)) { "Transport already started; create a new one for each connection" }
        val attempt = AuthAttempt()
        while (true) {
            val rejected = connect(listener) ?: return
            if (!authStep { auth.recover(rejected, attempt) }) {
                throw httpError(SdkErrorCode.HttpFailedToOpenStream, "Failed to open SSE stream", rejected)
            }
        }
    }

    /** 收到 `endpoint` 事件后返回 null；服务器拒绝时返回其响应。 */
    private suspend fun connect(listener: TransportListener): HttpReply? {
        val outcome = CompletableDeferred<HttpReply?>()
        val worker = scope.launch(currentCoroutineContext()[AuthSeam] ?: EmptyCoroutineContext) {
            try {
                httpClient.exchange(url, HttpMethod.Get, options.redirectPolicy, configure = { target ->
                    configure(target)
                    headers[HttpHeaders.Accept] = EVENT_STREAM
                }) { response ->
                    auth.observe(response.headers, response.call.request.url)
                    if (!response.isEventStream) {
                        outcome.complete(response.toReply(response.call.request.url))
                        return@exchange
                    }
                    response.bodyAsChannel().readSse(onRetry = {}) { event -> onEvent(event, outcome, listener) }
                    if (!outcome.completeExceptionally(McpException("SSE stream ended before the endpoint event"))) close()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (outcome.completeExceptionally(e)) return@launch
                listener.onError(McpException("SSE stream disconnected: ${e.message}", e))
                close()
            }
        }
        worker.invokeOnCompletion { outcome.completeExceptionally(it ?: CancellationException("Transport closed")) }
        try {
            return outcome.await()
        } catch (e: Throwable) {
            worker.cancel()
            throw e
        }
    }

    private fun onEvent(event: SseEvent, outcome: CompletableDeferred<HttpReply?>, listener: TransportListener) {
        when (event.event) {
            "endpoint" -> {
                val target = url.resolve(event.data) ?: throw McpException("Invalid SSE endpoint: ${event.data}")
                // 否则恶意服务器可以把带令牌的消息引到别的站点
                if (target.origin != url.origin) throw McpException("Endpoint origin does not match connection origin: ${target.origin}")
                endpoint = target
                outcome.complete(null)
            }
            null, "message" -> {
                if (event.data.isEmpty()) return
                val message = try {
                    JsonRpcMessage.parse(event.data)
                } catch (e: SerializationException) {
                    listener.onError(McpException("Ignoring malformed message in SSE stream: ${e.message}", e))
                    return
                }
                listener.onMessage(message)
            }
        }
    }

    override suspend fun send(message: JsonRpcMessage, options: TransportSendOptions) {
        val target = endpoint ?: throw McpSdkException(SdkErrorCode.NotConnected, "Not connected")
        val attempt = AuthAttempt()
        while (true) {
            val reply = httpClient.exchange(target, HttpMethod.Post, this.options.redirectPolicy, configure = {
                configure(it)
                setBody(TextContent(message.toJson().toString(), ContentType.Application.Json))
            }) { response ->
                auth.observe(response.headers, response.call.request.url)
                response.toReply(response.call.request.url)
            }
            if (reply.isSuccess) return
            if (!authStep { auth.recover(reply, attempt) }) {
                throw httpError(SdkErrorCode.HttpRequestFailed, "Error POSTing to endpoint", reply)
            }
        }
    }

    private suspend fun HttpRequestBuilder.configure(target: Url) {
        withoutTimeouts()
        options.headers.forEach { (name, value) -> headers[name] = value }
        headers.remove(HttpHeaders.ContentType)
        authStep { auth.authenticate(headers, method.value, target) }
        protocolVersion?.let { headers["MCP-Protocol-Version"] = it }
    }

    private fun httpError(code: SdkErrorCode, message: String, reply: HttpReply) = McpHttpException(
        code,
        "$message: ${reply.unfollowedRedirect() ?: "HTTP ${reply.status} ${reply.body.take(1000)}".trim()}",
        reply.status, reply.statusText, reply.body,
    )

    override suspend fun close() {
        val first = scope.coroutineContext[Job]?.isActive == true
        scope.cancel()
        if (first) listenerRef.load()?.onClose()
    }

    /** 用授权回调的完整地址完成 OAuth 流程，之后用新的传输重新连接。 */
    suspend fun finishAuth(callbackUrl: String): Unit = auth.finish(AuthorizationCallback.parse(callbackUrl))

    suspend fun finishAuth(code: String, iss: String?): Unit =
        auth.finish(AuthorizationCallback(code, iss, null, null, null))
}
