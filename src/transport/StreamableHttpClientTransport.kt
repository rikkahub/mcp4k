@file:OptIn(ExperimentalAtomicApi::class)

package mcp4k.transport

import io.ktor.client.HttpClient
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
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
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonArray
import mcp4k.auth.AuthProvider
import mcp4k.auth.AuthorizationCallback
import mcp4k.client.TokenTracker
import mcp4k.protocol.AuthSeam
import mcp4k.protocol.ParamHeaders
import mcp4k.types.JsonRpcError
import mcp4k.types.JsonRpcMessage
import mcp4k.types.JsonRpcNotification
import mcp4k.types.JsonRpcRequest
import mcp4k.types.JsonRpcResponse
import mcp4k.types.JsonRpcResult
import mcp4k.types.McpException
import mcp4k.types.McpHttpException
import mcp4k.types.McpProtocol
import mcp4k.types.McpSdkException
import mcp4k.types.RequestId
import mcp4k.types.SdkErrorCode
import mcp4k.util.McpJson
import mcp4k.util.requireAbsoluteUrl
import mcp4k.util.stringOrNull
import kotlin.concurrent.Volatile
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.math.pow
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

data class ReconnectionOptions(
    val initialDelay: Duration = 1.seconds,
    val maxDelay: Duration = 30.seconds,
    val growFactor: Double = 1.5,
    val maxRetries: Int = 2,
)

data class StreamableHttpOptions(
    val authProvider: AuthProvider? = null,
    /** 附加到每个 MCP 请求的头；不会发给授权服务器。 */
    val headers: Map<String, String> = emptyMap(),
    /** 恢复已有会话时填写，需同时提供 [protocolVersion]。 */
    val sessionId: String? = null,
    val protocolVersion: String? = null,
    val redirectPolicy: RedirectPolicy = RedirectPolicy.SameOrigin,
    val reconnection: ReconnectionOptions = ReconnectionOptions(),
    /** 服务器要求更高权限时是否自动重新授权；为 false 时抛出 `InsufficientScopeException`。 */
    val reauthorizeOnInsufficientScope: Boolean = true,
    val maxStepUpRetries: Int = 1,
)

/**
 * Streamable HTTP 传输。
 *
 * [httpClient] 由调用方创建并负责关闭，需自带引擎（如 CIO、OkHttp、Darwin）。
 */
class StreamableHttpClientTransport(
    url: String,
    private val httpClient: HttpClient,
    private val options: StreamableHttpOptions = StreamableHttpOptions(),
) : Transport {
    private val endpoint: Url = requireAbsoluteUrl(url, "MCP endpoint")
    private val auth = HttpAuthSession(
        url, httpClient, options.authProvider, options.reauthorizeOnInsufficientScope, options.maxStepUpRetries,
    )
    private val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
    private val listenerRef = AtomicReference<TransportListener?>(null)
    private val listener: TransportListener
        get() = listenerRef.load() ?: throw McpSdkException(SdkErrorCode.NotConnected, "Transport is not started")

    @Volatile
    private var serverRetry: Duration? = null

    @Volatile
    override var sessionId: String? = options.sessionId
        private set

    @Volatile
    private var protocolVersion: String? = options.protocolVersion

    override val hasPerRequestStream: Boolean get() = true
    internal val tokenTracker: TokenTracker get() = auth.tokenTracker

    override fun setProtocolVersion(version: String) {
        protocolVersion = version
    }

    override suspend fun start(listener: TransportListener) {
        check(listenerRef.compareAndSet(null, listener)) { "Transport already started; create a new one for each connection" }
    }

    override suspend fun close() {
        val listener = listenerRef.load()
        val first = scope.coroutineContext[Job]?.isActive == true
        scope.cancel()
        if (first) listener?.onClose()
    }

    /** 用授权回调的完整地址完成 OAuth 流程，之后用新的传输重新连接。`state` 需由应用自行比对。 */
    suspend fun finishAuth(callbackUrl: String): Unit = auth.finish(AuthorizationCallback.parse(callbackUrl))

    /** 用授权码完成 OAuth 流程；回调带有 `iss` 参数时必须一并传入。 */
    suspend fun finishAuth(code: String, iss: String?): Unit =
        auth.finish(AuthorizationCallback(code, iss, null, null, null))

    /** 主动结束服务器端会话；服务器不支持时静默返回。 */
    suspend fun terminateSession() {
        if (sessionId == null) return
        val reply = request(HttpMethod.Delete, null, StreamRequest(), emptyMap()) as Reply.Buffered
        if (!reply.reply.isSuccess && reply.reply.status != 405) {
            throw httpError(SdkErrorCode.HttpFailedToTerminateSession, "Failed to terminate session", reply.reply)
        }
        sessionId = null
    }

    /** 从 [lastEventId] 之后恢复一条中断的流。 */
    suspend fun resumeStream(lastEventId: String, onResumptionToken: ((String) -> Unit)? = null): Unit =
        openStream(StreamRequest(resumptionToken = lastEventId, onResumptionToken = onResumptionToken))

    // ---- 发送 ----

    override suspend fun send(message: JsonRpcMessage, options: TransportSendOptions) {
        val stream = StreamRequest(
            resumptionToken = options.resumptionToken,
            onResumptionToken = options.onResumptionToken,
            requestJob = options.requestJob,
            onEnd = options.onStreamEnd,
        )
        if (options.resumptionToken != null) {
            openStream(stream.copy(replayId = (message as? JsonRpcRequest)?.id))
            return
        }
        val handshake = message is JsonRpcRequest && message.method == "initialize"
        val reply = when (val result = request(HttpMethod.Post, message, stream, options.headers)) {
            Reply.Streaming -> return
            is Reply.Buffered -> result.reply
        }
        if (handshake && reply.isSuccess) sessionId = reply.headers["Mcp-Session-Id"]
        if (!reply.isSuccess) {
            if (deliverErrorBody(message, reply)) return
            throw httpError(SdkErrorCode.HttpRequestFailed, "Error POSTing to endpoint", reply)
        }
        if (message is JsonRpcNotification && message.method == "notifications/initialized" && reply.status == 202) openServerStream()
        if (message !is JsonRpcRequest) return
        // 202 表示应答会走别的流
        if (reply.status == 202) return
        val type = reply.headers[HttpHeaders.ContentType]
        if (mediaType(type) != JSON_TYPE) {
            throw McpSdkException(SdkErrorCode.HttpUnexpectedContent, "Unexpected content type: $type")
        }
        val body = McpJson.parseToJsonElement(reply.body)
        for (element in body as? JsonArray ?: listOf(body)) listener.onMessage(JsonRpcMessage.parse(element))
    }

    /** modern 服务器把协议错误放在 400 的正文里；id 匹配时按普通响应投递。 */
    private fun deliverErrorBody(message: JsonRpcMessage, reply: HttpReply): Boolean {
        if (reply.status != 400 || message !is JsonRpcRequest) return false
        val version = message.meta?.get(McpProtocol.META_PROTOCOL_VERSION).stringOrNull
        if (version == null || !McpProtocol.isModern(version)) return false
        val error = try {
            JsonRpcMessage.parse(reply.body) as? JsonRpcError
        } catch (_: SerializationException) {
            null
        }
        if (error == null || error.id != message.id) return false
        listener.onMessage(error)
        return true
    }

    /** legacy 服务器通过独立的 GET 流推送通知与请求；不支持时返回 405。 */
    private fun openServerStream() {
        scope.launch {
            try {
                openStream(StreamRequest())
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                listener.onError(e)
            }
        }
    }

    // ---- HTTP ----

    private data class StreamRequest(
        val resumptionToken: String? = null,
        val onResumptionToken: ((String) -> Unit)? = null,
        /** 恢复流时，把服务器重放的响应 id 换成当前请求的 id。 */
        val replayId: RequestId? = null,
        val requestJob: Job? = null,
        val onEnd: (() -> Unit)? = null,
    )

    private sealed interface Reply {
        /** 响应是 SSE 流，已在后台读取。 */
        data object Streaming : Reply
        class Buffered(val reply: HttpReply) : Reply
    }

    private suspend fun openStream(stream: StreamRequest) {
        val reply = when (val result = request(HttpMethod.Get, null, stream, emptyMap())) {
            Reply.Streaming -> return
            is Reply.Buffered -> result.reply
        }
        if (reply.status == 405) {
            stream.onEnd?.invoke()
            return
        }
        throw httpError(SdkErrorCode.HttpFailedToOpenStream, "Failed to open SSE stream", reply)
    }

    private suspend fun request(
        method: HttpMethod,
        message: JsonRpcMessage?,
        stream: StreamRequest,
        extraHeaders: Map<String, String>,
    ): Reply {
        val attempt = AuthAttempt()
        while (true) {
            val reply = exchangeOnce(method, message, stream, extraHeaders)
            if (reply !is Reply.Buffered || !authStep { auth.recover(reply.reply, attempt) }) return reply
        }
    }

    /** 响应头到达后即返回；SSE 正文留在传输自己的作用域里继续读取。 */
    private suspend fun exchangeOnce(
        method: HttpMethod,
        message: JsonRpcMessage?,
        stream: StreamRequest,
        extraHeaders: Map<String, String>,
    ): Reply {
        scope.coroutineContext.ensureActive()
        val received = CompletableDeferred<Reply>()
        val worker = scope.launch(currentCoroutineContext()[AuthSeam] ?: EmptyCoroutineContext) {
            try {
                httpClient.exchange(
                    endpoint, method, options.redirectPolicy,
                    configure = { target -> configure(target, message, stream, extraHeaders) },
                ) { response ->
                    auth.observe(response.headers, response.call.request.url)
                    val streaming = when (method) {
                        HttpMethod.Get -> response.status.value in 200..299
                        HttpMethod.Post -> message is JsonRpcRequest && response.isEventStream
                        else -> false
                    }
                    if (!streaming) {
                        // 通知与应答的成功响应没有有意义的正文
                        val readBody = message is JsonRpcRequest || response.status.value !in 200..299
                        received.complete(Reply.Buffered(response.toReply(response.call.request.url, readBody)))
                    } else {
                        if (message is JsonRpcRequest && message.method == "initialize") sessionId = response.headers["Mcp-Session-Id"]
                        received.complete(Reply.Streaming)
                        readStream(response, stream, reconnectable = method == HttpMethod.Get)
                    }
                }
            } catch (e: Throwable) {
                if (!received.completeExceptionally(e)) throw e
            }
        }
        worker.invokeOnCompletion { received.completeExceptionally(it ?: CancellationException("Transport closed")) }
        val abort = stream.requestJob?.invokeOnCompletion { cause -> if (cause != null) worker.cancel() }
        worker.invokeOnCompletion { abort?.dispose() }
        try {
            return received.await()
        } catch (e: CancellationException) {
            worker.cancel()
            currentCoroutineContext().ensureActive()
            throw McpSdkException(SdkErrorCode.ConnectionClosed, "Connection closed", cause = e)
        }
    }

    private suspend fun HttpRequestBuilder.configure(
        target: Url,
        message: JsonRpcMessage?,
        stream: StreamRequest,
        extraHeaders: Map<String, String>,
    ) {
        withoutTimeouts()
        options.headers.forEach { (name, value) -> headers[name] = value }
        extraHeaders.forEach { (name, value) -> if (name.lowercase() !in reservedHeaders) headers[name] = value }
        authStep { auth.authenticate(headers, method.value, target) }

        val request = message as? JsonRpcRequest
        if (request?.method != "initialize") sessionId?.let { headers["Mcp-Session-Id"] = it }
        protocolVersion?.let { headers["MCP-Protocol-Version"] = it }
        request?.meta?.get(McpProtocol.META_PROTOCOL_VERSION).stringOrNull?.let { version ->
            headers["MCP-Protocol-Version"] = version
            headers["Mcp-Method"] = request!!.method
            ParamHeaders.mcpName(request.method, request.params)?.let { headers["Mcp-Name"] = ParamHeaders.encode(it) }
        }
        val accepted = if (message != null) listOf(JSON_TYPE, EVENT_STREAM) else listOf(EVENT_STREAM)
        val custom = headers[HttpHeaders.Accept]?.split(',')?.map { it.trim().lowercase() }.orEmpty()
        headers[HttpHeaders.Accept] = (custom + accepted).distinct().joinToString(", ")
        stream.resumptionToken?.let { headers["Last-Event-ID"] = it }
        if (message != null) {
            headers.remove(HttpHeaders.ContentType)
            setBody(TextContent(message.toJson().toString(), ContentType.Application.Json))
        }
    }

    // ---- SSE ----

    private suspend fun readStream(response: HttpResponse, stream: StreamRequest, reconnectable: Boolean) {
        var lastEventId = stream.resumptionToken
        var primed = false
        var answered = false
        try {
            response.bodyAsChannel().readSse(onRetry = { serverRetry = it.milliseconds }) { event ->
                event.id?.takeIf { it.isNotEmpty() }?.let {
                    lastEventId = it
                    primed = true
                    stream.onResumptionToken?.invoke(it)
                }
                if (event.data.isEmpty() || event.event != null && event.event != "message") return@readSse
                val message = try {
                    JsonRpcMessage.parse(event.data)
                } catch (e: SerializationException) {
                    listener.onError(McpException("Ignoring malformed message in SSE stream: ${e.message}", e))
                    return@readSse
                }
                if (message is JsonRpcResponse) answered = true
                listener.onMessage(message.withId(stream.replayId))
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (!answered) listener.onError(McpException("SSE stream disconnected: ${e.message}", e))
        }
        currentCoroutineContext().ensureActive()
        if ((reconnectable || primed) && !answered) {
            scope.launch { reconnect(stream.copy(resumptionToken = lastEventId)) }
        } else {
            stream.onEnd?.invoke()
        }
    }

    private fun JsonRpcMessage.withId(id: RequestId?): JsonRpcMessage = when {
        id == null -> this
        this is JsonRpcResult -> copy(id = id)
        this is JsonRpcError -> copy(id = id)
        else -> this
    }

    private suspend fun reconnect(stream: StreamRequest) {
        val policy = options.reconnection
        for (attempt in 0 until policy.maxRetries) {
            delay(serverRetry ?: minOf(policy.initialDelay * policy.growFactor.pow(attempt), policy.maxDelay))
            if (stream.requestJob?.isActive == false) return
            try {
                return openStream(stream)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (stream.requestJob?.isActive == false) return
                listener.onError(McpException("Failed to reconnect SSE stream: ${e.message}", e))
            }
        }
        listener.onError(McpException("Maximum reconnection attempts (${policy.maxRetries}) exceeded"))
        stream.onEnd?.invoke()
    }

    private fun httpError(code: SdkErrorCode, message: String, reply: HttpReply): McpHttpException {
        val redirect = if (options.redirectPolicy == RedirectPolicy.SameOrigin) reply.unfollowedRedirect() else null
        val reason = redirect ?: reply.body.take(MAX_ERROR_BODY).ifEmpty { "HTTP ${reply.status} ${reply.statusText}".trim() }
        return McpHttpException(code, "$message: $reason", reply.status, reply.statusText, reply.body)
    }

    private companion object {
        const val MAX_ERROR_BODY = 1000
        val reservedHeaders = setOf(
            "authorization", "dpop", "content-type", "mcp-protocol-version", "mcp-method", "mcp-name", "mcp-session-id",
        )
    }
}
