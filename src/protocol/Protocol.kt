@file:OptIn(ExperimentalAtomicApi::class)

package mcp4k.protocol

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CompletableJob
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.SerializationStrategy
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import mcp4k.transport.Transport
import mcp4k.transport.TransportListener
import mcp4k.transport.TransportSendOptions
import mcp4k.types.JsonRpcError
import mcp4k.types.JsonRpcMessage
import mcp4k.types.JsonRpcNotification
import mcp4k.types.JsonRpcRequest
import mcp4k.types.JsonRpcResponse
import mcp4k.types.JsonRpcResult
import mcp4k.types.McpException
import mcp4k.types.McpProtocol
import mcp4k.types.McpProtocolException
import mcp4k.types.McpSdkException
import mcp4k.types.Progress
import mcp4k.types.ProtocolEra
import mcp4k.types.ProtocolErrorCode
import mcp4k.types.RequestId
import mcp4k.types.SdkErrorCode
import mcp4k.types.withoutEnvelope
import mcp4k.util.AtomicMap
import mcp4k.util.EmptyJsonObject
import mcp4k.util.McpJson
import mcp4k.util.objectOrNull
import mcp4k.util.plus
import mcp4k.util.stringOrNull
import kotlin.concurrent.Volatile
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.fetchAndIncrement
import kotlin.coroutines.CoroutineContext
import kotlin.time.TimeSource

internal class PendingRequest(val onProgress: ((Progress) -> Unit)?, resettable: Boolean) {
    val result = CompletableDeferred<JsonObject>()

    /** 仅在需要按进度重置超时时存在。 */
    val progressSignal: Channel<Unit>? = if (resettable) Channel(Channel.CONFLATED) else null
}

/** 一次 connect 对应的全部可变状态；断开后整体丢弃，避免新旧连接串扰。 */
internal class Connection(val transport: Transport, parent: CoroutineContext) {
    val job: CompletableJob = SupervisorJob(parent[Job])
    val scope = CoroutineScope(parent + job)
    val pending = AtomicMap<Long, PendingRequest>()
    val inbound = AtomicMap<RequestId, Job>()
    val closed = AtomicBoolean(false)

    /** 版本探测期间接管全部入站消息。 */
    @Volatile
    var probe: ProbeExchange? = null
}

/**
 * JSON-RPC 之上的请求/响应关联、超时、取消、进度与处理器分发。
 *
 * 不能直接使用，请使用 `Client`。
 */
abstract class Protocol internal constructor(
    coroutineContext: CoroutineContext,
    private val inputRequiredOptions: InputRequiredOptions,
    private val enforceStrictCapabilities: Boolean,
    private val debouncedNotifications: Set<String>,
    private val instrumentation: McpInstrumentation?,
) {
    internal val baseContext: CoroutineContext = Dispatchers.Default + coroutineContext
    private val nextId = AtomicLong(0)
    private val requestHandlers = AtomicMap<String, RequestHandler>()
    private val notificationHandlers = AtomicMap<String, suspend (JsonRpcNotification) -> Unit>()
    private val outgoing = AtomicReference<List<Pair<String, OutgoingMiddleware>>>(emptyList())
    private val incoming = AtomicReference<List<Pair<String, IncomingMiddleware>>>(emptyList())
    private val acceptedResultTypes = AtomicReference<Set<Pair<String, String>>>(emptySet())
    private val pendingDebounced = AtomicMap<String, Unit>()

    private val connectionRef = AtomicReference<Connection?>(null)

    @Volatile
    internal var negotiatedVersion: String? = null

    /** 连接关闭时调用（无论由哪一方发起）。 */
    @Volatile
    var onClose: (() -> Unit)? = null

    /** 不影响单个请求结果的后台错误，例如无法解析的消息、SSE 重连失败。 */
    @Volatile
    var onError: ((Throwable) -> Unit)? = null

    /** 没有对应处理器的通知会交给它。 */
    @Volatile
    var fallbackNotificationHandler: (suspend (JsonRpcNotification) -> Unit)? = null

    /** 没有对应处理器的请求会交给它；为空时回复 Method not found。 */
    @Volatile
    var fallbackRequestHandler: RequestHandler? = null

    internal val connection: Connection? get() = connectionRef.load()

    /** 当前连接使用的传输；未连接时为 null。 */
    val transport: Transport? get() = connection?.transport

    internal val era: ProtocolEra
        get() = negotiatedVersion.let { if (it != null && McpProtocol.isModern(it)) ProtocolEra.Modern else ProtocolEra.Legacy }

    init {
        requestHandlers["ping"] = { _, _ -> EmptyJsonObject }
    }

    // ---- 子类挂钩 ----

    internal open fun outboundEnvelope(): JsonObject? = null
    internal open fun assertCapabilityForMethod(method: String) {}
    internal open fun assertNotificationCapability(method: String) {}
    internal open fun assertRequestHandlerCapability(method: String) {}
    internal open fun wrapHandler(method: String, handler: RequestHandler): RequestHandler = handler
    internal open fun onDisconnected(connection: Connection) {}

    /** 返回 true 表示通知已被消费。 */
    internal open fun interceptNotification(notification: JsonRpcNotification): Boolean = false

    /** 返回 true 表示响应已被消费。 */
    internal open fun interceptResponse(response: JsonRpcResponse): Boolean = false

    internal fun reportError(error: Throwable) {
        try {
            onError?.invoke(error)
        } catch (_: Exception) {
            // 错误回调自身的异常没有更合适的去处，不能让它打断读取循环
        }
    }

    // ---- 连接 ----

    internal suspend fun open(transport: Transport, probe: ProbeExchange? = null): Connection {
        val connection = Connection(transport, baseContext)
        connection.probe = probe
        if (!connectionRef.compareAndSet(null, connection)) {
            throw McpSdkException(SdkErrorCode.AlreadyConnected, "Client is already connected; call close() first or use another Client")
        }
        try {
            transport.start(object : TransportListener {
                override fun onMessage(message: JsonRpcMessage) = dispatch(connection, message)
                override fun onError(error: Throwable) = reportError(error)
                override fun onClose() = disconnect(connection)
            })
        } catch (e: Throwable) {
            disconnect(connection, notify = false)
            throw e
        }
        return connection
    }

    private fun disconnect(connection: Connection, notify: Boolean = true) {
        if (!connection.closed.compareAndSet(expectedValue = false, newValue = true)) return
        connectionRef.compareAndSet(connection, null)
        connection.probe?.onClosed()
        val error = McpSdkException(SdkErrorCode.ConnectionClosed, "Connection closed")
        try {
            onDisconnected(connection)
            if (notify) onClose?.invoke()
        } catch (e: Exception) {
            reportError(e)
        } finally {
            connection.pending.drain().values.forEach { it.result.completeExceptionally(error) }
            connection.job.cancel(CancellationException("Connection closed", error))
        }
    }

    /** 关闭连接；所有进行中的请求以 [SdkErrorCode.ConnectionClosed] 失败。 */
    open suspend fun close() {
        val connection = connection ?: return
        try {
            connection.transport.close()
        } finally {
            disconnect(connection)
        }
    }

    // ---- 入站 ----

    private fun dispatch(connection: Connection, message: JsonRpcMessage) {
        connection.probe?.let {
            // 探测期间协议代际未定，非探测应答一律忽略
            it.onMessage(message)
            return
        }
        when (message) {
            is JsonRpcResponse -> onResponse(connection, message)
            is JsonRpcRequest -> onRequest(connection, message)
            is JsonRpcNotification -> onNotification(connection, message)
        }
    }

    private fun onResponse(connection: Connection, response: JsonRpcResponse) {
        if (interceptResponse(response)) return
        // 个别服务器会把数字 id 以字符串形式回传
        val pending = response.id?.json?.content?.toLongOrNull()?.let { connection.pending.remove(it) }
        if (pending == null) {
            reportError(McpSdkException(SdkErrorCode.InvalidResult, "Received a response for an unknown message ID: ${response.id}"))
            return
        }
        when (response) {
            is JsonRpcResult -> pending.result.complete(response.result)
            is JsonRpcError ->
                pending.result.completeExceptionally(McpProtocolException.from(response.code, response.message, response.data))
        }
    }

    private fun onNotification(connection: Connection, raw: JsonRpcNotification) {
        if (interceptNotification(raw)) return
        val method = raw.method
        if (Wire.isSpecNotification(method) && !Wire.hasNotification(era, method)) return
        when (method) {
            "notifications/cancelled" -> {
                val id = RequestId.parse(raw.params?.get("requestId")) ?: return
                connection.inbound[id]?.cancel(CancellationException(raw.params?.get("reason").stringOrNull ?: "Cancelled by server"))
                return
            }
            "notifications/progress" -> {
                onProgress(connection, raw)
                return
            }
        }
        val notification = raw.copy(params = raw.params?.withoutEnvelope())
        val handler = notificationHandlers[method] ?: fallbackNotificationHandler ?: return
        val scope = instrumentation?.guarded(::reportError) {
            receive(McpOperation(method, null, raw.params, connection.transport.sessionId, negotiatedVersion))
        }
        // UNDISPATCHED：在首个挂起点之前按到达顺序执行，保证日志等通知不乱序
        connection.scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                handler(notification)
                scope?.end(null)
            } catch (e: CancellationException) {
                scope?.end(e)
                throw e
            } catch (e: Exception) {
                scope?.end(e)
                reportError(McpException("Uncaught error in notification handler for $method: ${e.message}", e))
            }
        }
    }

    private fun onProgress(connection: Connection, notification: JsonRpcNotification) {
        val token = RequestId.parse(notification.params?.get("progressToken"))?.json?.content?.toLongOrNull()
        val pending = token?.let { connection.pending[it] }
        if (pending?.onProgress == null) {
            reportError(McpSdkException(SdkErrorCode.InvalidResult, "Received a progress notification for an unknown token: $token"))
            return
        }
        pending.progressSignal?.trySend(Unit)
        try {
            pending.onProgress.invoke(McpJson.decodeFromJsonElement(Progress.serializer(), notification.params!!))
        } catch (e: Exception) {
            reportError(e)
        }
    }

    private fun onRequest(connection: Connection, raw: JsonRpcRequest) {
        if (era == ProtocolEra.Modern) {
            // 2026-07-28 没有服务器主动请求客户端的通道
            reportError(
                McpSdkException(
                    SdkErrorCode.MethodNotSupportedByProtocolVersion,
                    "Dropped inbound request '${raw.method}': not servable on this connection's protocol era",
                ),
            )
            return
        }
        val request = raw.copy(params = raw.params?.withoutEnvelope())
        val scope = instrumentation?.guarded(::reportError) {
            receive(McpOperation(raw.method, raw.id, raw.params, connection.transport.sessionId, negotiatedVersion))
        }
        val job = connection.scope.launch(start = CoroutineStart.LAZY) {
            val response = try {
                val result = scope.runGuarded { resolveHandler(request.method)(request, connection.contextFor(request)) }
                JsonRpcResult(request.id, result)
            } catch (e: CancellationException) {
                // 仅当请求真的被取消时才静默；处理器内部泄漏的取消（如其自身的超时）仍须应答
                currentCoroutineContext().ensureActive()
                JsonRpcError(request.id, ProtocolErrorCode.INTERNAL_ERROR, e.message ?: "Internal error")
            } catch (e: McpProtocolException) {
                // 对外不使用已废弃的 -32002
                val code = if (e.code == ProtocolErrorCode.RESOURCE_NOT_FOUND) ProtocolErrorCode.INVALID_PARAMS else e.code
                JsonRpcError(request.id, code, e.message ?: "", e.data)
            } catch (e: Exception) {
                JsonRpcError(request.id, ProtocolErrorCode.INTERNAL_ERROR, e.message ?: "Internal error")
            }
            try {
                connection.transport.send(response, TransportSendOptions(relatedRequestId = request.id))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                reportError(McpSdkException(SdkErrorCode.SendFailed, "Failed to send response: ${e.message}", cause = e))
            }
        }
        connection.inbound[request.id] = job
        job.invokeOnCompletion { connection.inbound.remove(request.id, job) }
        job.start()
    }

    private fun Connection.contextFor(request: JsonRpcRequest) = RequestContext(
        requestId = request.id,
        method = request.method,
        meta = request.meta,
        sessionId = transport.sessionId,
        sendNotification = { method, params -> notifyInternal(method, params, request.id) },
        sendRequest = { method, params, options -> requestRaw(method, params, options.copy(relatedRequestId = request.id)) },
    )

    private fun resolveHandler(method: String): RequestHandler {
        val base = requestHandlers[method] ?: fallbackRequestHandler
            ?: { _, _ -> throw McpProtocolException(ProtocolErrorCode.METHOD_NOT_FOUND, "Method not found") }
        return incoming.load().filter { it.first == method }.foldRight(base) { (_, middleware), next ->
            { request, context -> middleware.intercept(request, context, next) }
        }
    }

    // ---- 出站请求 ----

    /**
     * 发送任意请求并返回未经类型转换的结果对象。
     *
     * 用于 SDK 未内置的方法；内置方法请使用 `Client` 上的具名函数。
     */
    suspend fun requestRaw(
        method: String,
        params: JsonObject? = null,
        options: RequestOptions = RequestOptions.Default,
    ): JsonObject = requestThroughMiddleware(method, params, options)

    /** 发送任意请求，并用 [resultSerializer] 解析结果。 */
    suspend fun <R> request(
        method: String,
        params: JsonObject?,
        resultSerializer: DeserializationStrategy<R>,
        options: RequestOptions = RequestOptions.Default,
    ): R = decode(method, requestRaw(method, params, options), resultSerializer)

    /**
     * 与 [request] 相同，但服务器要求补充输入时直接返回而不自动处理。
     *
     * 重试时用 [InputRequiredPayload.retryParams] 构造参数。
     */
    suspend fun <R> requestAllowingInput(
        method: String,
        params: JsonObject?,
        resultSerializer: DeserializationStrategy<R>,
        options: RequestOptions = RequestOptions.Default,
    ): InputRequiredOutcome<R> = when (val decoded = singleLeg(method, params, options, acceptExtensionTypes = false)) {
        is DecodedResult.Complete -> InputRequiredOutcome.Complete(decode(method, decoded.result, resultSerializer))
        is DecodedResult.InputRequired -> InputRequiredOutcome.InputRequired(decoded.payload)
    }

    internal fun <R> decode(method: String, result: JsonObject, serializer: DeserializationStrategy<R>): R = try {
        McpJson.decodeFromJsonElement(serializer, result)
    } catch (e: IllegalArgumentException) {
        // SerializationException 也是 IllegalArgumentException
        throw Wire.invalid(method, e.message ?: "malformed result", e)
    }

    /** [paramHeaders] 在中间件改写参数之后计算，保证请求头与正文一致。 */
    internal suspend fun requestThroughMiddleware(
        method: String,
        params: JsonObject?,
        options: RequestOptions,
        acceptExtensionTypes: Boolean = false,
        paramHeaders: ((JsonObject?) -> Map<String, String>)? = null,
    ): JsonObject {
        val base: suspend (JsonObject?, RequestOptions) -> JsonObject = { p, o ->
            val effective = if (paramHeaders == null) o else o.copy(headers = o.headers + paramHeaders(p))
            requestResolvingInput(method, p, effective, acceptExtensionTypes)
        }
        return outgoing.load().filter { it.first == method }.foldRight(base) { (_, middleware), next ->
            { p, o -> middleware.intercept(p, o, next) }
        }(params, options)
    }

    private suspend fun requestResolvingInput(
        method: String,
        params: JsonObject?,
        options: RequestOptions,
        acceptExtensionTypes: Boolean,
    ): JsonObject {
        val startedAt = TimeSource.Monotonic.markNow()
        val decoded = when (val first = singleLeg(method, params, options, acceptExtensionTypes)) {
            is DecodedResult.Complete -> return first.result
            is DecodedResult.InputRequired -> first.payload
        }
        if (!inputRequiredOptions.autoFulfill) {
            throw Wire.unsupportedResultType(
                method,
                "input_required",
                ": auto-fulfilment is disabled; use requestAllowingInput() to handle it manually",
            )
        }
        return runInputRequiredFlow(
            inputRequiredOptions, method, params, decoded, options, startedAt,
            dispatch = { key, request -> fulfillInputRequest(key, request) },
            retry = { p, o -> singleLeg(method, p, o, acceptExtensionTypes) },
        )
    }

    private suspend fun fulfillInputRequest(key: String, request: JsonRpcRequest): JsonObject {
        if (request.method !in requestHandlers) {
            throw McpSdkException(
                SdkErrorCode.CapabilityNotSupported,
                "Cannot fulfil input request '$key': no handler is registered for '${request.method}' on this client",
            )
        }
        val unavailable = {
            throw McpSdkException(
                SdkErrorCode.SendFailed,
                "Related messaging is not available while fulfilling an embedded input request: it has no peer request",
            )
        }
        val context = RequestContext(
            request.id, request.method, request.meta, transport?.sessionId,
            sendNotification = { _, _ -> unavailable() },
            sendRequest = { _, _, _ -> unavailable() },
        )
        return resolveHandler(request.method)(request, context)
    }

    private suspend fun singleLeg(
        method: String,
        params: JsonObject?,
        options: RequestOptions,
        acceptExtensionTypes: Boolean,
    ): DecodedResult {
        val connection = connection ?: throw McpSdkException(SdkErrorCode.NotConnected, "Not connected")
        if (enforceStrictCapabilities) assertCapabilityForMethod(method)
        // server/discover 与 initialize 发生在协商完成之前，其代际由方法本身决定
        val era = when {
            negotiatedVersion != null -> era
            method == "server/discover" -> ProtocolEra.Modern
            else -> ProtocolEra.Legacy
        }
        Wire.assertRequestInEra(era, method)
        return exchange(connection, era, method, params, options) { raw ->
            val type = raw["resultType"].stringOrNull
            if (type != null && (method to type) in acceptedResultTypes.load()) {
                if (!acceptExtensionTypes) {
                    throw Wire.unsupportedResultType(method, type, ": call it through the extension that handles it")
                }
                DecodedResult.Complete(raw)
            } else {
                Wire.decodeResult(era, method, raw)
            }
        }
    }

    private suspend fun exchange(
        connection: Connection,
        era: ProtocolEra,
        method: String,
        params: JsonObject?,
        options: RequestOptions,
        decode: (JsonObject) -> DecodedResult,
    ): DecodedResult {
        val transport = connection.transport
        val key = nextId.fetchAndIncrement()
        val id = RequestId(key)
        val requestJob = if (era == ProtocolEra.Modern && transport.hasPerRequestStream) Job(connection.job) else null
        val pending = PendingRequest(options.onProgress, options.resetTimeoutOnProgress)

        var outbound = params
        val extraMeta = options.meta.orEmpty() + if (options.onProgress != null) mapOf("progressToken" to id.json) else emptyMap()
        if (extraMeta.isNotEmpty()) {
            outbound = params + mapOf("_meta" to (params?.get("_meta").objectOrNull + extraMeta))
        }
        outbound = withEnvelope(outbound)
        val scope = instrumentation?.guarded(::reportError) {
            send(McpOperation(method, id, outbound, transport.sessionId, negotiatedVersion))
        }
        outbound = scope.injectTraceContext(outbound)

        connection.pending[key] = pending
        // 断连时会清空 pending；这里再查一次，避免恰好在其后插入而永远等待
        if (connection.closed.load()) {
            connection.pending.remove(key)
            throw McpSdkException(SdkErrorCode.ConnectionClosed, "Connection closed")
        }
        try {
            return scope.runGuarded {
                val raw = coroutineScope {
                    val sender = launch {
                        try {
                            transport.send(
                                JsonRpcRequest(id, method, outbound),
                                TransportSendOptions(
                                    relatedRequestId = options.relatedRequestId,
                                    resumptionToken = options.resumptionToken,
                                    onResumptionToken = options.onResumptionToken,
                                    headers = options.headers,
                                    requestJob = requestJob,
                                    // 响应只会出现在这条流上；流已结束就不必再等到超时
                                    onStreamEnd = {
                                        pending.result.completeExceptionally(
                                            McpSdkException(SdkErrorCode.ConnectionClosed, "The response stream ended without a response"),
                                        )
                                    },
                                ),
                            )
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Throwable) {
                            pending.result.completeExceptionally(e)
                        }
                    }
                    val watchdogs = launch { watchTimeouts(pending, options) }
                    try {
                        pending.result.await()
                    } finally {
                        sender.cancel()
                        watchdogs.cancel()
                    }
                }
                decode(raw)
            }
        } catch (e: CancellationException) {
            abandon(connection, id, method, requestJob, e.message ?: "Cancelled")
            throw e
        } catch (e: RequestTimeoutException) {
            abandon(connection, id, method, requestJob, e.message ?: "Request timed out")
            throw e
        } finally {
            connection.pending.remove(key)
            requestJob?.complete()
        }
    }

    private suspend fun watchTimeouts(pending: PendingRequest, options: RequestOptions): Unit = coroutineScope {
        options.maxTotalTimeout?.let { limit ->
            launch {
                delay(limit)
                pending.result.completeExceptionally(RequestTimeoutException("Maximum total timeout exceeded", limit.inWholeMilliseconds))
            }
        }
        val signal = pending.progressSignal
        if (signal == null) {
            delay(options.timeout)
        } else {
            while (withTimeoutOrNull(options.timeout) { signal.receive() } != null) {
                // 收到进度，重新计时
            }
        }
        pending.result.completeExceptionally(RequestTimeoutException("Request timed out", options.timeout.inWholeMilliseconds))
    }

    /** 告知服务器不再需要结果：modern HTTP 关闭该请求的流，其余发送取消通知。 */
    private fun abandon(connection: Connection, id: RequestId, method: String, requestJob: Job?, reason: String) {
        if (requestJob != null) {
            requestJob.cancel()
            return
        }
        // 规范禁止取消 initialize
        if (method == "initialize") return
        connection.scope.launch {
            try {
                connection.transport.send(
                    JsonRpcNotification("notifications/cancelled", withEnvelope(buildJsonObject {
                        put("requestId", id.json)
                        put("reason", reason)
                    })),
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                reportError(McpSdkException(SdkErrorCode.SendFailed, "Failed to send cancellation: ${e.message}", cause = e))
            }
        }
    }

    internal fun withEnvelope(params: JsonObject?): JsonObject? {
        val envelope = outboundEnvelope() ?: return params
        // 调用方显式写入的 _meta 优先
        return params + mapOf("_meta" to JsonObject(envelope + params?.get("_meta").objectOrNull.orEmpty()))
    }

    // ---- 出站通知 ----

    suspend fun notify(method: String, params: JsonObject? = null): Unit = notifyInternal(method, params, null)

    private suspend fun notifyInternal(method: String, params: JsonObject?, relatedRequestId: RequestId?) {
        val connection = connection ?: throw McpSdkException(SdkErrorCode.NotConnected, "Not connected")
        Wire.assertNotificationInEra(era, method)
        assertNotificationCapability(method)
        if (method in debouncedNotifications && params == null && relatedRequestId == null) {
            if (method in pendingDebounced.update { it + (method to Unit) }) return
            connection.scope.launch {
                yield()
                pendingDebounced.remove(method)
                try {
                    sendNotification(connection, method, null, null)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    reportError(e)
                }
            }.invokeOnCompletion { pendingDebounced.remove(method) }
            return
        }
        sendNotification(connection, method, params, relatedRequestId)
    }

    private suspend fun sendNotification(connection: Connection, method: String, params: JsonObject?, related: RequestId?) {
        val outbound = withEnvelope(params)
        val scope = instrumentation?.guarded(::reportError) {
            send(McpOperation(method, null, outbound, connection.transport.sessionId, negotiatedVersion))
        }
        scope.runGuarded {
            connection.transport.send(
                JsonRpcNotification(method, scope.injectTraceContext(outbound)),
                TransportSendOptions(relatedRequestId = related),
            )
        }
    }

    // ---- 处理器与中间件 ----

    /** 注册处理服务器请求的处理器；同一方法重复注册会覆盖之前的。 */
    fun setRequestHandler(method: String, handler: RequestHandler) {
        assertRequestHandlerCapability(method)
        requestHandlers[method] = wrapHandler(method, handler)
    }

    /** 带类型转换的 [setRequestHandler]；参数不合法时自动回复 Invalid params。 */
    fun <P, R> setRequestHandler(
        method: String,
        paramsSerializer: DeserializationStrategy<P>,
        resultSerializer: SerializationStrategy<R>,
        handler: suspend (params: P, context: RequestContext) -> R,
    ): Unit = setRequestHandler(method) { request, context ->
        val params = decodeParams(method, request.params, paramsSerializer)
        McpJson.encodeToJsonElement(resultSerializer, handler(params, context)) as JsonObject
    }

    fun removeRequestHandler(method: String) {
        requestHandlers.remove(method)
    }

    internal fun hasRequestHandler(method: String): Boolean = method in requestHandlers

    /** 注册通知处理器；同一方法重复注册会覆盖之前的。 */
    fun setNotificationHandler(method: String, handler: suspend (JsonRpcNotification) -> Unit) {
        require(method != "notifications/cancelled" && method != "notifications/progress") {
            "$method is handled by the SDK"
        }
        notificationHandlers[method] = handler
    }

    /** 带类型转换的 [setNotificationHandler]。 */
    fun <P> setNotificationHandler(
        method: String,
        paramsSerializer: DeserializationStrategy<P>,
        handler: suspend (P) -> Unit,
    ): Unit = setNotificationHandler(method) { handler(decodeParams(method, it.params, paramsSerializer)) }

    fun removeNotificationHandler(method: String) {
        notificationHandlers.remove(method)
    }

    internal fun <P> decodeParams(method: String, params: JsonObject?, serializer: DeserializationStrategy<P>): P = try {
        McpJson.decodeFromJsonElement(serializer, params ?: EmptyJsonObject)
    } catch (e: IllegalArgumentException) {
        throw McpProtocolException(ProtocolErrorCode.INVALID_PARAMS, "Invalid params for $method: ${e.message}", cause = e)
    }

    /** 拦截客户端发出的 [method] 请求；先注册的在外层。 */
    open fun use(method: String, middleware: OutgoingMiddleware): Registration {
        require(method in Wire.outgoingMethods) { "'$method' is not a request this client sends through middleware" }
        val entry = method to middleware
        outgoing.updateList { it + entry }
        return Registration { outgoing.updateList { list -> list.filter { it !== entry } } }
    }

    /** 拦截对服务器请求 [method] 的处理；先注册的在外层。 */
    fun useIncoming(method: String, middleware: IncomingMiddleware): Registration {
        val entry = method to middleware
        incoming.updateList { it + entry }
        return Registration { incoming.updateList { list -> list.filter { it !== entry } } }
    }

    internal fun acceptResultType(method: String, type: String) {
        while (true) {
            val current = acceptedResultTypes.load()
            if (acceptedResultTypes.compareAndSet(current, current + (method to type))) return
        }
    }

    private fun <T> AtomicReference<List<T>>.updateList(transform: (List<T>) -> List<T>) {
        while (true) {
            val current = load()
            if (compareAndSet(current, transform(current))) return
        }
    }
}

internal class RequestTimeoutException(message: String, timeoutMs: Long) :
    McpSdkException(SdkErrorCode.RequestTimeout, message, buildJsonObject { put("timeoutMs", timeoutMs) })
