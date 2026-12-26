@file:OptIn(ExperimentalAtomicApi::class, ExperimentalUuidApi::class)

package mcp4k.client

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import mcp4k.protocol.Connection
import mcp4k.protocol.OutgoingMiddleware
import mcp4k.protocol.ParamHeaderScan
import mcp4k.protocol.ParamHeaders
import mcp4k.protocol.ProbeExchange
import mcp4k.protocol.ProbePlan
import mcp4k.protocol.ProbeResult
import mcp4k.protocol.Protocol
import mcp4k.protocol.Registration
import mcp4k.protocol.RequestContext
import mcp4k.protocol.RequestHandler
import mcp4k.protocol.RequestOptions
import mcp4k.protocol.RequestTimeoutException
import mcp4k.protocol.negotiateViaSibling
import mcp4k.protocol.negotiationFailed
import mcp4k.transport.Transport
import mcp4k.transport.TransportKind
import mcp4k.transport.TransportSendOptions
import mcp4k.types.CallToolResult
import mcp4k.types.ClientCapabilities
import mcp4k.types.CompleteResult
import mcp4k.types.CompletionReference
import mcp4k.types.CreateMessageRequestParams
import mcp4k.types.CreateMessageResult
import mcp4k.types.DiscoverResult
import mcp4k.types.ElicitAction
import mcp4k.types.ElicitRequestFormParams
import mcp4k.types.ElicitRequestParams
import mcp4k.types.ElicitResult
import mcp4k.types.GetPromptResult
import mcp4k.types.Implementation
import mcp4k.types.InitializeResult
import mcp4k.types.JsonRpcError
import mcp4k.types.JsonRpcNotification
import mcp4k.types.JsonRpcRequest
import mcp4k.types.JsonRpcResponse
import mcp4k.types.JsonRpcResult
import mcp4k.types.ListPromptsResult
import mcp4k.types.ListResourceTemplatesResult
import mcp4k.types.ListResourcesResult
import mcp4k.types.ListRootsResult
import mcp4k.types.ListToolsResult
import mcp4k.types.LoggingLevel
import mcp4k.types.McpException
import mcp4k.types.McpProtocol
import mcp4k.types.McpProtocolException
import mcp4k.types.McpSdkException
import mcp4k.types.ProtocolEra
import mcp4k.types.ProtocolErrorCode
import mcp4k.types.ReadResourceResult
import mcp4k.types.RequestId
import mcp4k.types.SdkErrorCode
import mcp4k.types.ServerCapabilities
import mcp4k.types.SubscriptionFilter
import mcp4k.types.Tool
import mcp4k.types.ToolResultContent
import mcp4k.types.ToolUseContent
import mcp4k.util.AtomicMap
import mcp4k.util.EmptyJsonObject
import mcp4k.util.McpJson
import mcp4k.util.arrayOrNull
import mcp4k.util.numberOrNull
import mcp4k.util.objectOrNull
import mcp4k.util.stringOrNull
import mcp4k.util.without
import kotlin.concurrent.Volatile
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.fetchAndIncrement
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

/**
 * MCP 客户端。
 *
 * 一个实例同一时间对应一条连接，[close] 之后可以再次 [connect]。所有方法线程安全。
 *
 * ```
 * val client = Client(Implementation("my-app", "1.0.0"))
 * client.connect(StreamableHttpClientTransport("https://example.com/mcp", httpClient))
 * val tools = client.listTools().tools
 * ```
 */
class Client(
    private val clientInfo: Implementation,
    private val options: ClientOptions = ClientOptions(),
) : Protocol(
    options.coroutineContext,
    options.inputRequired,
    options.enforceStrictCapabilities,
    options.debouncedNotifications,
    options.instrumentation,
) {
    private val cache = ClientResponseCache(
        store = options.responseCacheStore ?: InMemoryResponseCacheStore(),
        userSupplied = options.responseCacheStore != null,
        partition = options.cachePartition,
        reportError = ::reportError,
        clock = Clock.System,
    )
    private val streams = AtomicMap<String, StreamHandlers>()
    private val nextStreamId = AtomicLong(0)
    private val closeListeners = AtomicMap<Any, () -> Unit>()
    private val listChangedTimers = AtomicMap<String, Job>()

    @Volatile
    private var capabilities: ClientCapabilities = options.capabilities

    /** 服务器声明的能力；连接完成前为 null。 */
    @Volatile
    var serverCapabilities: ServerCapabilities? = null
        private set

    /** 服务器的名称与版本；2026-07-28 服务器可以不提供。 */
    @Volatile
    var serverInfo: Implementation? = null
        private set

    /** 服务器给模型的使用说明。 */
    @Volatile
    var instructions: String? = null
        private set

    /** 最近一次 `server/discover` 的结果，可保存下来供下次 [connect] 跳过探测。 */
    @Volatile
    var discoverResult: DiscoverResult? = null
        private set

    /** 因配置了 [ClientOptions.listChanged] 而自动打开的订阅。 */
    @Volatile
    var autoOpenedSubscription: McpSubscription? = null
        private set

    /** 协商得到的协议版本；连接完成前为 null。 */
    val protocolVersion: String? get() = negotiatedVersion

    val protocolEra: ProtocolEra? get() = if (negotiatedVersion == null) null else era

    internal val strictCapabilities: Boolean get() = options.enforceStrictCapabilities

    init {
        val installed = mutableSetOf<String>()
        for (extension in options.extensions) {
            require(extension.id.count { it == '/' } == 1 && !extension.id.startsWith("/") && !extension.id.endsWith("/")) {
                "Extension id '${extension.id}' must have the form 'vendor/name'"
            }
            require(extension.id !in installed) { "Extension '${extension.id}' is installed twice" }
            require(extension.id !in options.capabilities.extensions.orEmpty()) {
                "capabilities.extensions['${extension.id}'] is owned by the installed extension"
            }
            extension.setup(ClientExtensionContext(this, extension.id, installed.toSet()))
            installed += extension.id
        }
    }

    internal fun log(level: LoggingLevel, message: String) {
        options.logger?.log(level, message)
    }

    internal fun declareExtension(id: String, settings: JsonObject) {
        check(transport == null) { "Cannot register capabilities after connecting to a transport" }
        capabilities = capabilities.copy(extensions = capabilities.extensions.orEmpty() + (id to settings))
    }

    // ---- 连接 ----

    /**
     * 连接服务器并完成协议协商。
     *
     * 失败或被取消时连接会被关闭。[transport] 已带有会话 id 时视为恢复原会话，不重新握手。
     *
     * @param prior 已知的服务器代际，用于跳过探测。
     */
    suspend fun connect(
        transport: Transport,
        options: RequestOptions = RequestOptions.Default,
        prior: PriorDiscovery? = null,
    ) {
        if (transport.sessionId != null && prior !is PriorDiscovery.Modern) {
            open(transport)
            negotiatedVersion?.let(transport::setProtocolVersion)
            return
        }
        if (connection != null) {
            throw McpSdkException(SdkErrorCode.AlreadyConnected, "Client is already connected; call close() first or use another Client")
        }
        resetState()
        try {
            when {
                prior is PriorDiscovery.Modern -> connectFromPrior(transport, prior.discover)
                prior is PriorDiscovery.Legacy || this.options.versionNegotiation.mode == VersionNegotiationMode.Legacy -> {
                    open(transport)
                    legacyHandshake(transport, options)
                }
                else -> connectNegotiated(transport, options)
            }
        } catch (e: Throwable) {
            withContext(NonCancellable) {
                try {
                    if (connection?.transport === transport) close() else transport.close()
                } catch (suppressed: Exception) {
                    e.addSuppressed(suppressed)
                }
            }
            throw e
        }
    }

    private suspend fun legacyHandshake(transport: Transport, options: RequestOptions) {
        val versions = this.options.supportedProtocolVersions.filterNot(McpProtocol::isModern)
        val offered = versions.firstOrNull() ?: throw negotiationFailed(
            "Cannot run the initialize handshake: supportedProtocolVersions contains no pre-${McpProtocol.FIRST_MODERN_VERSION} version",
        )
        val result = request(
            "initialize",
            buildJsonObject {
                put("protocolVersion", offered)
                put("capabilities", McpJson.encodeToJsonElement(ClientCapabilities.serializer(), capabilities))
                put("clientInfo", McpJson.encodeToJsonElement(Implementation.serializer(), clientInfo))
            },
            InitializeResult.serializer(),
            options,
        )
        if (result.protocolVersion !in versions) {
            throw negotiationFailed("Server's protocol version is not supported: ${result.protocolVersion}")
        }
        serverCapabilities = result.capabilities
        serverInfo = result.serverInfo
        instructions = result.instructions
        cache.setServerIdentity(serverIdentity(transport))
        transport.setProtocolVersion(result.protocolVersion)
        // 先注册再宣告就绪，避免漏掉紧随其后的变更通知
        installListChangedHandlers()
        notify("notifications/initialized")
        negotiatedVersion = result.protocolVersion
    }

    private suspend fun connectNegotiated(transport: Transport, options: RequestOptions) {
        val negotiation = this.options.versionNegotiation
        val supported = this.options.supportedProtocolVersions
        val pinned = (negotiation.mode as? VersionNegotiationMode.Pin)?.version
        val sibling = transport.createProbeSibling()
        val modern = if (pinned != null) listOf(pinned) else supported.filter(McpProtocol::isModern)
        if (modern.isEmpty()) {
            open(transport)
            legacyHandshake(transport, options)
            return
        }
        val plan = ProbePlan(
            modernVersions = modern,
            pinned = pinned,
            fallbackAvailable = pinned == null && supported.any { !McpProtocol.isModern(it) },
            timeout = negotiation.probeTimeout ?: options.timeout,
            maxRetries = negotiation.probeMaxRetries,
            disposable = sibling != null,
            metaFor = ::envelopeFor,
        )
        val result = if (sibling != null) {
            negotiateViaSibling(sibling, plan).also { open(transport) }
        } else {
            val probe = ProbeExchange()
            val connection = open(transport, probe)
            probe.negotiate(transport, plan).also { connection.probe = null }
        }
        when (result) {
            ProbeResult.Legacy -> legacyHandshake(transport, options)
            is ProbeResult.Modern -> {
                adoptDiscover(transport, result.discover, result.version)
                installListChangedHandlers()
                openListChangedSubscription(options)
            }
        }
    }

    private suspend fun connectFromPrior(transport: Transport, discover: DiscoverResult) {
        val version = options.supportedProtocolVersions.filter(McpProtocol::isModern).firstOrNull { it in discover.supportedVersions }
            ?: throw negotiationFailed(
                "The supplied DiscoverResult and this client's supportedProtocolVersions have no modern version in common; " +
                    "use PriorDiscovery.Legacy for a server known to be legacy, or VersionNegotiationMode.Auto to probe again",
            )
        open(transport)
        adoptDiscover(transport, discover, version)
        installListChangedHandlers()
    }

    private fun adoptDiscover(transport: Transport, discover: DiscoverResult, version: String) {
        serverCapabilities = discover.capabilities
        serverInfo = discover.meta?.get(McpProtocol.META_SERVER_INFO)?.let {
            try {
                McpJson.decodeFromJsonElement(Implementation.serializer(), it)
            } catch (_: IllegalArgumentException) {
                null // 仅作展示用途，格式不对时视为未提供
            }
        }
        instructions = discover.instructions
        discoverResult = discover
        cache.setServerIdentity(serverIdentity(transport))
        negotiatedVersion = version
        transport.setProtocolVersion(version)
    }

    private fun serverIdentity(transport: Transport): String =
        serverInfo?.let { "${it.name}@${it.version}" } ?: transport.sessionId ?: "anonymous:${Uuid.random()}"

    override suspend fun close() {
        try {
            super.close()
        } finally {
            withContext(NonCancellable) { resetState() }
        }
    }

    private suspend fun resetState() {
        negotiatedVersion = null
        serverCapabilities = null
        serverInfo = null
        instructions = null
        discoverResult = null
        autoOpenedSubscription = null
        cache.reset()
    }

    internal override fun onDisconnected(connection: Connection) {
        listChangedTimers.drain()
        val error = McpSdkException(SdkErrorCode.ConnectionClosed, "Connection closed")
        val callbacks = streams.drain().values.map { { it.onEnd(StreamEnd.Remote(error)) } } + closeListeners.snapshot.values
        for (callback in callbacks) {
            try {
                callback()
            } catch (e: Exception) {
                reportError(e)
            }
        }
    }

    internal fun addCloseListener(listener: () -> Unit): Registration {
        val key = Any()
        closeListeners[key] = listener
        return Registration { closeListeners.remove(key) }
    }

    private fun envelopeFor(version: String): JsonObject = buildJsonObject {
        put(McpProtocol.META_PROTOCOL_VERSION, version)
        put(McpProtocol.META_CLIENT_INFO, McpJson.encodeToJsonElement(Implementation.serializer(), clientInfo))
        put(McpProtocol.META_CLIENT_CAPABILITIES, McpJson.encodeToJsonElement(ClientCapabilities.serializer(), capabilities))
    }

    internal override fun outboundEnvelope(): JsonObject? = negotiatedVersion?.takeIf(McpProtocol::isModern)?.let(::envelopeFor)

    // ---- 能力检查 ----

    internal override fun assertCapabilityForMethod(method: String) {
        val server = serverCapabilities
        fun need(present: Boolean, what: String) {
            if (!present) throw McpSdkException(SdkErrorCode.CapabilityNotSupported, "Server does not support $what (required for $method)")
        }
        when (method) {
            "logging/setLevel" -> need(server?.logging != null, "logging")
            "prompts/get", "prompts/list" -> need(server?.prompts != null, "prompts")
            "resources/list", "resources/templates/list", "resources/read", "resources/unsubscribe" ->
                need(server?.resources != null, "resources")
            "resources/subscribe" -> {
                need(server?.resources != null, "resources")
                need(server?.resources?.subscribe == true, "resource subscriptions")
            }
            "tools/call", "tools/list" -> need(server?.tools != null, "tools")
            "completion/complete" -> need(server?.completions != null, "completions")
        }
    }

    internal override fun assertNotificationCapability(method: String) {
        if (method == "notifications/roots/list_changed" && capabilities.roots?.listChanged != true) {
            throw McpSdkException(SdkErrorCode.CapabilityNotSupported, "Client does not declare roots.listChanged (required for $method)")
        }
    }

    internal override fun assertRequestHandlerCapability(method: String) {
        val declared = when (method) {
            "sampling/createMessage" -> capabilities.sampling != null
            "elicitation/create" -> capabilities.elicitation != null
            "roots/list" -> capabilities.roots != null
            else -> true
        }
        if (!declared) {
            throw McpSdkException(
                SdkErrorCode.CapabilityNotSupported,
                "Declare the matching capability in ClientOptions.capabilities before registering a handler for $method",
            )
        }
    }

    // ---- 服务器请求的处理器 ----

    /** 处理服务器对用户的信息征询。需要声明 `elicitation` 能力。 */
    fun setElicitationHandler(handler: suspend (ElicitRequestParams, RequestContext) -> ElicitResult): Unit =
        setRequestHandler("elicitation/create", ElicitRequestParams.serializer(), ElicitResult.serializer(), handler)

    /** 处理服务器的 LLM 调用请求。需要声明 `sampling` 能力。 */
    fun setSamplingHandler(handler: suspend (CreateMessageRequestParams, RequestContext) -> CreateMessageResult): Unit =
        setRequestHandler("sampling/createMessage", CreateMessageRequestParams.serializer(), CreateMessageResult.serializer(), handler)

    /** 向服务器提供根目录列表。需要声明 `roots` 能力。 */
    fun setRootsHandler(handler: suspend (RequestContext) -> ListRootsResult): Unit =
        setRequestHandler("roots/list", JsonObject.serializer(), ListRootsResult.serializer()) { _, context -> handler(context) }

    internal override fun wrapHandler(method: String, handler: RequestHandler): RequestHandler = when (method) {
        "elicitation/create" -> { request, context -> handleElicitation(request, context, handler) }
        "sampling/createMessage" -> { request, context -> handleSampling(request, context, handler) }
        else -> handler
    }

    private suspend fun handleElicitation(request: JsonRpcRequest, context: RequestContext, handler: RequestHandler): JsonObject {
        val params = decodeParams(request.method, request.params, ElicitRequestParams.serializer())
        val capability = capabilities.elicitation
        val form = params is ElicitRequestFormParams
        val supported = capability != null && if (form) capability.supportsForm else capability.supportsUrl
        if (!supported) {
            throw McpProtocolException(
                ProtocolErrorCode.INVALID_PARAMS,
                "Client does not support ${if (form) "form" else "URL"}-mode elicitation requests",
            )
        }
        val result = handler(request, context)
        val parsed = checkHandlerResult(request.method, result, ElicitResult.serializer())
        if (!form || capability.form?.applyDefaults != true || parsed.action != ElicitAction.Accept || parsed.content == null) return result
        val defaults = request.params?.get("requestedSchema").objectOrNull?.get("properties").objectOrNull.orEmpty()
            .mapNotNull { (key, schema) -> schema.objectOrNull?.get("default")?.let { key to it } }
        return JsonObject(result + ("content" to JsonObject(defaults.toMap() + parsed.content)))
    }

    private suspend fun handleSampling(request: JsonRpcRequest, context: RequestContext, handler: RequestHandler): JsonObject {
        val params = decodeParams(request.method, request.params, CreateMessageRequestParams.serializer())
        val result = handler(request, context)
        val parsed = checkHandlerResult(request.method, result, CreateMessageResult.serializer())
        val withTools = params.tools != null || params.toolChoice != null
        if (!withTools && (parsed.content.size != 1 || parsed.content.any { it is ToolUseContent || it is ToolResultContent })) {
            throw McpProtocolException(
                ProtocolErrorCode.INVALID_PARAMS,
                "Invalid sampling result: a request without tools must be answered with a single text, image or audio block",
            )
        }
        return result
    }

    private fun <T> checkHandlerResult(method: String, result: JsonObject, serializer: DeserializationStrategy<T>): T = try {
        McpJson.decodeFromJsonElement(serializer, result)
    } catch (e: IllegalArgumentException) {
        throw McpProtocolException(ProtocolErrorCode.INVALID_PARAMS, "Invalid $method result: ${e.message}", cause = e)
    }

    // ---- 服务器功能 ----

    /** 检查连接是否存活。2026-07-28 协议没有该方法。 */
    suspend fun ping(options: RequestOptions = RequestOptions.Default) {
        requestRaw("ping", null, options)
    }

    /** 重新获取服务器能力；仅 2026-07-28 连接可用。 */
    suspend fun discover(options: RequestOptions = RequestOptions.Default): DiscoverResult =
        request("server/discover", null, DiscoverResult.serializer(), options).also { discoverResult = it }

    /** 设置服务器日志级别。2026-07-28 连接请改用 [RequestOptions.meta] 携带 [McpProtocol.META_LOG_LEVEL]。 */
    suspend fun setLoggingLevel(level: LoggingLevel, options: RequestOptions = RequestOptions.Default) {
        requestRaw(
            "logging/setLevel",
            buildJsonObject { put("level", McpJson.encodeToJsonElement(LoggingLevel.serializer(), level)) },
            options,
        )
    }

    /** 请求提示词参数或资源模板变量的补全建议。[context] 为已经确定的其他参数。 */
    suspend fun complete(
        ref: CompletionReference,
        argumentName: String,
        argumentValue: String,
        context: Map<String, String> = emptyMap(),
        options: RequestOptions = RequestOptions.Default,
    ): CompleteResult = request(
        "completion/complete",
        buildJsonObject {
            put("ref", McpJson.encodeToJsonElement(CompletionReference.serializer(), ref))
            put("argument", buildJsonObject {
                put("name", argumentName)
                put("value", argumentValue)
            })
            if (context.isNotEmpty()) {
                put("context", buildJsonObject { put("arguments", JsonObject(context.mapValues { JsonPrimitive(it.value) })) })
            }
        },
        CompleteResult.serializer(),
        options,
    )

    suspend fun getPrompt(
        name: String,
        arguments: Map<String, String>? = null,
        options: RequestOptions = RequestOptions.Default,
    ): GetPromptResult = request(
        "prompts/get",
        buildJsonObject {
            put("name", name)
            arguments?.let { put("arguments", JsonObject(it.mapValues { (_, value) -> JsonPrimitive(value) })) }
        },
        GetPromptResult.serializer(),
        options,
    )

    /** 列出提示词。不传 [cursor] 时自动翻页并返回完整列表；传入时只取那一页。 */
    suspend fun listPrompts(
        cursor: String? = null,
        options: RequestOptions = RequestOptions.Default,
        cacheMode: CacheMode = CacheMode.Use,
    ): ListPromptsResult {
        if (skipUndeclared(serverCapabilities?.prompts, "prompts/list")) return ListPromptsResult(emptyList())
        return decode("prompts/list", list("prompts/list", "prompts", cursor, options, cacheMode), ListPromptsResult.serializer())
    }

    /** 列出资源。翻页规则同 [listPrompts]。 */
    suspend fun listResources(
        cursor: String? = null,
        options: RequestOptions = RequestOptions.Default,
        cacheMode: CacheMode = CacheMode.Use,
    ): ListResourcesResult {
        if (skipUndeclared(serverCapabilities?.resources, "resources/list")) return ListResourcesResult(emptyList())
        return decode("resources/list", list("resources/list", "resources", cursor, options, cacheMode), ListResourcesResult.serializer())
    }

    /** 列出资源模板。翻页规则同 [listPrompts]。 */
    suspend fun listResourceTemplates(
        cursor: String? = null,
        options: RequestOptions = RequestOptions.Default,
        cacheMode: CacheMode = CacheMode.Use,
    ): ListResourceTemplatesResult {
        val method = "resources/templates/list"
        if (skipUndeclared(serverCapabilities?.resources, method)) return ListResourceTemplatesResult(emptyList())
        return decode(method, list(method, "resourceTemplates", cursor, options, cacheMode), ListResourceTemplatesResult.serializer())
    }

    /** 列出工具。翻页规则同 [listPrompts]。 */
    suspend fun listTools(
        cursor: String? = null,
        options: RequestOptions = RequestOptions.Default,
        cacheMode: CacheMode = CacheMode.Use,
    ): ListToolsResult {
        if (skipUndeclared(serverCapabilities?.tools, "tools/list")) return ListToolsResult(emptyList())
        val raw = list("tools/list", "tools", cursor, options, cacheMode, ::excludeInvalidHeaderTools)
        return decode("tools/list", raw, ListToolsResult.serializer())
    }

    suspend fun readResource(
        uri: String,
        options: RequestOptions = RequestOptions.Default,
        cacheMode: CacheMode = CacheMode.Use,
    ): ReadResourceResult = readResourceTracked(uri, options, cacheMode).first

    /** 第二个值表示结果是否来自缓存。 */
    internal suspend fun readResourceTracked(uri: String, options: RequestOptions, cacheMode: CacheMode): Pair<ReadResourceResult, Boolean> {
        val method = "resources/read"
        fromCache(method, uri, cacheMode)?.let { return decode(method, it, ReadResourceResult.serializer()) to true }
        val generation = cache.captureGeneration(method, uri)
        val epoch = tokenTracker?.epoch
        val raw = requestRaw(method, buildJsonObject { put("uri", uri) }, options)
        val result = decode(method, raw, ReadResourceResult.serializer())
        if (cacheMode != CacheMode.Bypass) {
            val freshness = freshnessOf(raw)
            if (freshness.expiresAt > cache.now()) {
                store(method, uri, raw, generation, freshness, epoch)
            } else if (cacheMode == CacheMode.Refresh) {
                cache.evict(method, uri)
            }
        }
        return result to false
    }

    /** 订阅资源更新通知。2026-07-28 连接请改用 [listen]。 */
    suspend fun subscribeResource(uri: String, options: RequestOptions = RequestOptions.Default) {
        requestRaw("resources/subscribe", buildJsonObject { put("uri", uri) }, options)
    }

    suspend fun unsubscribeResource(uri: String, options: RequestOptions = RequestOptions.Default) {
        requestRaw("resources/unsubscribe", buildJsonObject { put("uri", uri) }, options)
    }

    /** 通知服务器根目录列表已变化；仅 2025 年代的连接可用。 */
    suspend fun sendRootsListChanged(): Unit = notify("notifications/roots/list_changed")

    /**
     * 调用工具。
     *
     * 工具声明了 `outputSchema` 时会校验返回的 `structuredContent`；工具自身执行失败时不抛异常，
     * 而是返回 [CallToolResult.isError] 为 true 的结果。
     *
     * @param toolDefinition 工具定义；默认使用最近一次 [listTools] 得到的定义。
     */
    suspend fun callTool(
        name: String,
        arguments: JsonObject? = null,
        options: RequestOptions = RequestOptions.Default,
        toolDefinition: Tool? = null,
    ): CallToolResult {
        val call = callToolRaw(name, arguments, options, toolDefinition, acceptExtensionTypes = false)
        val result = decode("tools/call", call.raw, CallToolResult.serializer())
        call.validateOutput(call.raw)
        return result
    }

    internal class ToolCall(val raw: JsonObject, val validateOutput: (JsonObject) -> Unit)

    private class CompiledOutput(val validator: JsonSchemaValidator?, val error: Throwable?)

    internal suspend fun callToolRaw(
        name: String,
        arguments: JsonObject?,
        options: RequestOptions,
        toolDefinition: Tool?,
        acceptExtensionTypes: Boolean,
    ): ToolCall {
        val params = buildJsonObject {
            put("name", name)
            arguments?.let { put("arguments", it) }
        }

        suspend fun compiled(): CompiledOutput? {
            val output = if (toolDefinition != null) compileOutput(toolDefinition) else cache.toolArtifact(name, ::compileOutput)
            output?.error?.let {
                throw McpProtocolException(
                    ProtocolErrorCode.INVALID_PARAMS,
                    "Tool '$name' has an invalid outputSchema: ${it.message.orEmpty().take(200)}",
                    cause = it,
                )
            }
            return output
        }

        suspend fun send(): JsonObject {
            val definition = if (era == ProtocolEra.Modern) toolDefinition ?: cache.toolDefinition(name) else null
            val declarations = definition?.let { (ParamHeaders.scan(it.inputSchema) as? ParamHeaderScan.Valid)?.declarations }.orEmpty()
            val mirror: ((JsonObject?) -> Map<String, String>)? =
                if (declarations.isEmpty()) null else { sent -> ParamHeaders.build(declarations, sent?.get("arguments").objectOrNull) }
            return requestThroughMiddleware("tools/call", params, options, acceptExtensionTypes, mirror)
        }

        var output = compiled()
        val raw = try {
            send()
        } catch (e: McpProtocolException) {
            // 工具定义已过期导致镜像头不匹配：刷新定义后重试一次
            if (e.code != ProtocolErrorCode.HEADER_MISMATCH || era != ProtocolEra.Modern || toolDefinition != null) throw e
            cache.evict("tools/list")
            try {
                listTools(options = RequestOptions(timeout = options.timeout), cacheMode = CacheMode.Refresh)
            } catch (refreshError: McpException) {
                reportError(refreshError)
            }
            output = compiled()
            send()
        }
        return ToolCall(raw) { checkToolOutput(name, output?.validator, it) }
    }

    private fun compileOutput(tool: Tool): CompiledOutput? {
        val schema = tool.outputSchema ?: return null
        return try {
            CompiledOutput(options.jsonSchemaCompiler.compile(schema), null)
        } catch (e: Exception) {
            CompiledOutput(null, e)
        }
    }

    private fun checkToolOutput(name: String, validator: JsonSchemaValidator?, result: JsonObject) {
        if (validator == null || (result["isError"] as? JsonPrimitive)?.content == "true") return
        val structured = result["structuredContent"] ?: throw McpProtocolException(
            ProtocolErrorCode.INVALID_REQUEST,
            "Tool $name has an output schema but did not return structured content",
        )
        val problem = try {
            validator.validate(structured)
        } catch (e: Exception) {
            throw McpProtocolException(ProtocolErrorCode.INVALID_PARAMS, "Failed to validate structured content: ${e.message}", cause = e)
        }
        if (problem != null) {
            throw McpProtocolException(
                ProtocolErrorCode.INVALID_PARAMS,
                "Structured content does not match the tool's output schema: $problem",
            )
        }
    }

    /** 规范要求 HTTP 客户端忽略 `x-mcp-header` 声明非法的工具。 */
    private fun excludeInvalidHeaderTools(result: JsonObject): JsonObject {
        if (era != ProtocolEra.Modern || transport?.kind == TransportKind.Stdio) return result
        val tools = result["tools"].arrayOrNull ?: return result
        val kept = tools.filter { tool ->
            val schema = tool.objectOrNull?.get("inputSchema").objectOrNull ?: return@filter true
            val scan = ParamHeaders.scan(schema)
            if (scan is ParamHeaderScan.Invalid) {
                val name = tool.objectOrNull?.get("name").stringOrNull
                log(LoggingLevel.Warning, "Excluding tool '$name' from tools/list: invalid x-mcp-header declaration: ${scan.reason}")
            }
            scan is ParamHeaderScan.Valid
        }
        return if (kept.size == tools.size) result else JsonObject(result + ("tools" to JsonArray(kept)))
    }

    // ---- 翻页与缓存 ----

    private val tokenTracker: TokenTracker? get() = transport?.tokenTracker()

    private fun skipUndeclared(capability: Any?, method: String): Boolean {
        if (capability != null || strictCapabilities) return false
        if (connection == null) throw McpSdkException(SdkErrorCode.NotConnected, "Not connected")
        log(LoggingLevel.Debug, "The server does not declare the capability for $method; returning an empty list")
        return true
    }

    private suspend fun list(
        method: String,
        itemsKey: String,
        cursor: String?,
        options: RequestOptions,
        cacheMode: CacheMode,
        finalize: (JsonObject) -> JsonObject = { it },
    ): JsonObject {
        if (cursor != null) return finalize(requestRaw(method, buildJsonObject { put("cursor", cursor) }, options))
        fromCache(method, "", cacheMode)?.let { return it }
        val generation = cache.captureGeneration(method)
        val epoch = tokenTracker?.epoch
        val result = finalize(walkPages(method, EmptyJsonObject, itemsKey, options))
        // 即使已过期也写入：工具定义还要用于请求头镜像和输出校验
        if (cacheMode != CacheMode.Bypass) store(method, "", result, generation, freshnessOf(result), epoch)
        return result
    }

    internal suspend fun walkPages(method: String, params: JsonObject, itemsKey: String, options: RequestOptions): JsonObject {
        fun itemsOf(page: JsonObject): JsonArray = page[itemsKey].arrayOrNull ?: JsonArray(emptyList())
        val first = requestRaw(method, params.ifEmpty { null }?.let { params }, options)
        var cursor = first["nextCursor"].stringOrNull ?: return first.without("nextCursor")
        val items = itemsOf(first).toMutableList()
        var previous: List<JsonElement> = itemsOf(first)
        var pages = 1
        while (true) {
            if (this.options.listMaxPages != 0 && pages >= this.options.listMaxPages) {
                throw McpSdkException(
                    SdkErrorCode.ListPaginationExceeded,
                    "$method: exceeded listMaxPages (${this.options.listMaxPages}); server pagination did not terminate",
                )
            }
            val page = requestRaw(method, JsonObject(params + ("cursor" to JsonPrimitive(cursor))), options)
            val pageItems = itemsOf(page)
            val next = page["nextCursor"].stringOrNull
            // 有些服务器忽略 cursor，总是返回同一页
            if (next == cursor && pageItems == previous) break
            items.addAll(pageItems)
            previous = pageItems
            pages++
            cursor = next ?: break
        }
        return JsonObject(first.without("nextCursor") + (itemsKey to JsonArray(items)))
    }

    private suspend fun fromCache(method: String, params: String, cacheMode: CacheMode): JsonObject? {
        if (cacheMode != CacheMode.Use) return null
        if (connection == null) throw McpSdkException(SdkErrorCode.NotConnected, "Not connected")
        return try {
            cache.read(method, params, tokenTracker)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            reportError(e)
            null
        }
    }

    private suspend fun store(method: String, params: String, raw: JsonObject, generation: Long, freshness: Freshness, epoch: AuthEpoch?) {
        // 中间件可能没有真正发请求；此时补读一次令牌，让之后的换令牌可以被察觉
        if (cache.isLocal(method)) tokenTracker?.read()
        cache.write(method, params, raw, generation, freshness, epoch)
    }

    private fun freshnessOf(raw: JsonObject): Freshness {
        val ttl = raw["ttlMs"].numberOrNull?.milliseconds ?: options.defaultCacheTtl
        return Freshness(
            expiresAt = cache.now() + ttl.coerceIn(Duration.ZERO, ClientResponseCache.MAX_TTL),
            scope = if (raw["cacheScope"].stringOrNull == "public") CacheScope.Public else CacheScope.Private,
        )
    }

    /** 挂了中间件的方法改用本地缓存，避免改写过的结果进入共享存储。 */
    override fun use(method: String, middleware: OutgoingMiddleware): Registration =
        super.use(method, middleware).also { cache.keepLocal(method) }

    // ---- 订阅 ----

    /**
     * 打开一条变更通知流；仅 2026-07-28 连接可用，服务器确认后返回。
     *
     * 通知经由 [setNotificationHandler] 注册的处理器送达。流中断后不会自动重连，请观察 [McpSubscription.closed]。
     */
    suspend fun listen(filter: SubscriptionFilter, options: RequestOptions = RequestOptions.Default): McpSubscription {
        if (connection == null) throw McpSdkException(SdkErrorCode.NotConnected, "Not connected")
        if (era != ProtocolEra.Modern) {
            throw McpSdkException(
                SdkErrorCode.MethodNotSupportedByProtocolVersion,
                "subscriptions/listen requires a ${McpProtocol.FIRST_MODERN_VERSION} connection (negotiated: $negotiatedVersion); " +
                    "on earlier versions use ClientOptions.listChanged and subscribeResource()",
            )
        }
        val acknowledged = CompletableDeferred<SubscriptionFilter>()
        val closed = CompletableDeferred<SubscriptionEnd>()
        val handle = openStream(
            "subscriptions/listen",
            buildJsonObject { put("notifications", McpJson.encodeToJsonElement(SubscriptionFilter.serializer(), filter)) },
            StreamHandlers(
                onNotification = { notification ->
                    val isAck = notification.method == "notifications/subscriptions/acknowledged"
                    if (isAck) acknowledged.complete(honoredFilter(notification))
                    isAck
                },
                onEnd = { end ->
                    closed.complete(
                        when (end) {
                            StreamEnd.Local -> SubscriptionEnd.Local
                            is StreamEnd.Graceful -> SubscriptionEnd.Graceful
                            is StreamEnd.Remote -> SubscriptionEnd.Remote
                        },
                    )
                    acknowledged.completeExceptionally(
                        (end as? StreamEnd.Remote)?.error ?: McpSdkException(
                            SdkErrorCode.ConnectionClosed,
                            "subscriptions/listen ended before the server acknowledged it",
                        ),
                    )
                },
            ),
            prefix = "listen",
        )
        val honored = try {
            withTimeoutOrNull(options.timeout) { acknowledged.await() }
                ?: throw RequestTimeoutException("subscriptions/listen was not acknowledged in time", options.timeout.inWholeMilliseconds)
        } catch (e: Throwable) {
            handle.close()
            throw e
        }
        return object : McpSubscription {
            override val honoredFilter: SubscriptionFilter = honored
            override val closed: Deferred<SubscriptionEnd> = closed
            override suspend fun close() = handle.close()
        }
    }

    private fun honoredFilter(notification: JsonRpcNotification): SubscriptionFilter = try {
        notification.params?.get("notifications")?.let { McpJson.decodeFromJsonElement(SubscriptionFilter.serializer(), it) }
    } catch (_: IllegalArgumentException) {
        null
    } ?: SubscriptionFilter()

    /** 打开一条由请求承载的长期流；结束时恰好回调一次 [StreamHandlers.onEnd]。 */
    internal fun openStream(
        method: String,
        params: JsonObject,
        handlers: StreamHandlers,
        headers: Map<String, String> = emptyMap(),
        prefix: String = "stream",
    ): StreamHandle {
        val connection = connection ?: throw McpSdkException(SdkErrorCode.NotConnected, "Not connected")
        val transport = connection.transport
        val id = "$prefix:${nextStreamId.fetchAndIncrement()}"
        val requestJob = Job(connection.job)

        fun end(outcome: StreamEnd): Boolean {
            if (!streams.remove(id, handlers)) return false
            requestJob.cancel()
            handlers.onEnd(outcome)
            return true
        }

        streams[id] = handlers
        requestJob.invokeOnCompletion { end(StreamEnd.Remote()) }
        val message = JsonRpcRequest(RequestId(id), method, withEnvelope(params))
        connection.scope.launch {
            val sender = this.coroutineContext[Job]
            val abort = requestJob.invokeOnCompletion { sender?.cancel() }
            try {
                transport.send(
                    message,
                    TransportSendOptions(headers = headers, requestJob = requestJob, onStreamEnd = { end(StreamEnd.Remote()) }),
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                end(StreamEnd.Remote(e))
            } finally {
                abort.dispose()
            }
        }
        return object : StreamHandle {
            override val id = id
            override fun close() {
                if (!end(StreamEnd.Local)) return
                if (era == ProtocolEra.Modern && transport.hasPerRequestStream) return
                connection.scope.launch {
                    try {
                        notify("notifications/cancelled", buildJsonObject { put("requestId", id) })
                    } catch (e: McpException) {
                        reportError(e)
                    }
                }
            }
        }
    }

    internal override fun interceptNotification(notification: JsonRpcNotification): Boolean {
        val streamId = notification.meta?.get(McpProtocol.META_SUBSCRIPTION_ID).stringOrNull
        if (streamId != null) {
            val stream = streams[streamId]
            if (stream != null) {
                if (stream.onNotification(notification)) return true
            } else if (streamId.startsWith("stream:")) {
                return true // 已关闭的扩展流的迟到通知
            }
        }
        when (notification.method) {
            "notifications/resources/updated" ->
                notification.params?.get("uri").stringOrNull?.let { evictNow("resources/read", it) }
            "notifications/tools/list_changed" -> evictNow("tools/list")
            "notifications/prompts/list_changed" -> evictNow("prompts/list")
            "notifications/resources/list_changed" -> {
                evictNow("resources/list")
                evictNow("resources/templates/list")
            }
            "notifications/cancelled" -> {
                val id = notification.params?.get("requestId").stringOrNull
                val stream = id?.let { streams[it] } ?: return false
                if (streams.remove(id, stream)) {
                    stream.onEnd(StreamEnd.Remote(McpSdkException(SdkErrorCode.ConnectionClosed, "The server cancelled the stream")))
                }
                return true
            }
        }
        return false
    }

    /** 先于通知处理器完成代际递增，处理器里重新拉取时不会读到旧缓存。 */
    private fun evictNow(method: String, params: String = "") {
        connection?.scope?.launch(start = CoroutineStart.UNDISPATCHED) { cache.evict(method, params) }
    }

    internal override fun interceptResponse(response: JsonRpcResponse): Boolean {
        val id = response.id?.json?.stringOrNull ?: return false
        val stream = streams[id] ?: return false
        if (!streams.remove(id, stream)) return true
        stream.onEnd(
            when (response) {
                is JsonRpcResult -> StreamEnd.Graceful(response.result)
                is JsonRpcError -> StreamEnd.Remote(McpProtocolException.from(response.code, response.message, response.data))
            },
        )
        return true
    }

    // ---- 列表变更 ----

    private fun installListChangedHandlers() {
        val config = options.listChanged ?: return
        val server = serverCapabilities
        config.tools?.takeIf { server?.tools?.listChanged == true }?.let { handler ->
            onListChanged("notifications/tools/list_changed", handler) { listTools(cacheMode = CacheMode.Refresh).tools }
        }
        config.prompts?.takeIf { server?.prompts?.listChanged == true }?.let { handler ->
            onListChanged("notifications/prompts/list_changed", handler) { listPrompts(cacheMode = CacheMode.Refresh).prompts }
        }
        config.resources?.takeIf { server?.resources?.listChanged == true }?.let { handler ->
            onListChanged("notifications/resources/list_changed", handler) { listResources(cacheMode = CacheMode.Refresh).resources }
        }
    }

    private fun <T> onListChanged(method: String, handler: ListChangedHandler<T>, fetch: suspend () -> List<T>) {
        setNotificationHandler(method) {
            val scope = connection?.scope ?: return@setNotificationHandler
            val timer = scope.launch(start = CoroutineStart.LAZY) {
                delay(handler.debounce)
                // 另起协程：之后的通知只取消计时，不打断已经开始的刷新
                scope.launch { refreshList(handler, fetch) }
            }
            listChangedTimers.update { it + (method to timer) }[method]?.cancel()
            timer.start()
        }
    }

    private suspend fun <T> refreshList(handler: ListChangedHandler<T>, fetch: suspend () -> List<T>) {
        try {
            if (!handler.autoRefresh) return handler.onChanged(null, null)
            val items = try {
                fetch()
            } catch (e: McpException) {
                return handler.onChanged(null, e)
            }
            handler.onChanged(items, null)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            reportError(e)
        }
    }

    private suspend fun openListChangedSubscription(options: RequestOptions) {
        val config = this.options.listChanged ?: return
        val server = serverCapabilities
        val filter = SubscriptionFilter(
            toolsListChanged = true.takeIf { config.tools != null && server?.tools?.listChanged == true },
            promptsListChanged = true.takeIf { config.prompts != null && server?.prompts?.listChanged == true },
            resourcesListChanged = true.takeIf { config.resources != null && server?.resources?.listChanged == true },
        )
        if (filter == SubscriptionFilter()) return
        try {
            autoOpenedSubscription = listen(filter, RequestOptions(timeout = options.timeout))
        } catch (e: McpException) {
            // 收不到变更通知不影响其他功能，连接仍然可用
            reportError(e)
        }
    }
}
