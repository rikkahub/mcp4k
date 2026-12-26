package mcp4k.ext

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import mcp4k.protocol.Connection
import mcp4k.protocol.InputRequiredOptions
import mcp4k.protocol.Protocol
import mcp4k.protocol.RequestOptions
import mcp4k.transport.Transport
import mcp4k.transport.TransportListener
import mcp4k.transport.TransportSendOptions
import mcp4k.types.CallToolResult
import mcp4k.types.ContentBlock
import mcp4k.types.Implementation
import mcp4k.types.JsonRpcMessage
import mcp4k.types.JsonRpcRequest
import mcp4k.types.LoggingMessage
import mcp4k.types.McpException
import mcp4k.types.McpProtocolException
import mcp4k.types.McpSdkException
import mcp4k.types.ProtocolErrorCode
import mcp4k.types.ReadResourceResult
import mcp4k.types.SdkErrorCode
import mcp4k.util.EmptyJsonObject
import mcp4k.util.McpJson
import mcp4k.util.arrayOrNull
import mcp4k.util.numberOrNull
import mcp4k.util.objectOrNull
import mcp4k.util.stringOrNull
import kotlin.concurrent.Volatile
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * 应用处理界面请求的入口。界面的内容不可信，是否需要用户确认由实现决定。
 *
 * 没有覆盖的请求会回复 Method not found；拒绝请求时抛出 [McpProtocolException]，其消息会交给界面。
 */
interface AppHost {
    /** 调用界面所属服务器上的工具，通常转给 [AppsExtension.callTool]，它会检查工具是否对界面开放。 */
    suspend fun callTool(name: String, arguments: JsonObject?): CallToolResult = unsupported("tools/call")

    /** 读取界面所属服务器上的资源，通常转给 `Client.readResource`。 */
    suspend fun readResource(uri: String): ReadResourceResult = unsupported("resources/read")

    /** 在浏览器中打开链接。[url] 未经检查，打开前应确认协议是 `https` 等安全的类型。 */
    suspend fun openLink(url: String): Unit = unsupported("ui/open-link")

    /** 以用户身份向对话发送消息。 */
    suspend fun sendMessage(content: List<ContentBlock>): Unit = unsupported("ui/message")

    /** 更新提供给模型的上下文，每次都覆盖该界面之前提供的内容，在下一轮对话生效。 */
    suspend fun updateModelContext(content: List<ContentBlock>, structuredContent: JsonObject?): Unit =
        unsupported("ui/update-model-context")

    /**
     * 切换显示方式，返回实际采用的方式。
     *
     * 只会收到应用在 [AppHostContext.availableDisplayModes] 中列出、且界面也支持的方式。
     */
    suspend fun requestDisplayMode(mode: AppDisplayMode): AppDisplayMode = unsupported("ui/request-display-mode")

    /** 界面内容的尺寸变化，单位为 CSS 像素；null 表示该方向没有变化。 */
    suspend fun onSizeChanged(width: Double?, height: Double?) {}

    suspend fun onLog(message: LoggingMessage) {}

    /** 界面希望关闭自己；同意时调用 [AppBridge.teardown]。 */
    suspend fun onTeardownRequested() {}
}

private fun unsupported(method: String): Nothing =
    throw McpProtocolException(ProtocolErrorCode.METHOD_NOT_FOUND, "$method is not supported by this host")

/**
 * MCP Apps 中应用与单个界面之间的通信：完成握手、处理界面的请求、把工具的参数和结果交给界面。
 *
 * 每个界面使用一个实例。先 [connect] 再加载 HTML，以免错过界面发出的第一条消息：
 *
 * ```kotlin
 * val transport = AppMessageTransport { text -> postToWebView(text) }
 * val bridge = AppBridge(host, Implementation("my-app", "1.0.0"), AppHostCapabilities(serverTools = true))
 * bridge.connect(transport)
 * // 加载 HTML；收到界面的消息时调用 transport.receive(text)
 * bridge.sendToolInput(arguments)
 * bridge.sendToolResult(result)
 * bridge.teardown()
 * ```
 *
 * 规范之外的方法可用 [setRequestHandler]、[setNotificationHandler] 自行处理。
 */
class AppBridge(
    private val host: AppHost,
    private val hostInfo: Implementation,
    private val capabilities: AppHostCapabilities = AppHostCapabilities(),
    hostContext: AppHostContext = AppHostContext(),
    coroutineContext: CoroutineContext = EmptyCoroutineContext,
) : Protocol(
    coroutineContext,
    InputRequiredOptions(),
    enforceStrictCapabilities = false,
    debouncedNotifications = emptySet(),
    instrumentation = null,
) {
    private val initialized = CompletableDeferred<Unit>()
    private val toolInputSent = CompletableDeferred<Unit>()

    /** 保证环境的变化与握手的进展按顺序处理。 */
    private val contextMutex = Mutex()

    /** 界面已经得知的环境。 */
    private var announcedContext = EmptyJsonObject

    /** 界面的信息；握手之前为 null。 */
    @Volatile
    var appInfo: AppInfo? = null
        private set

    @Volatile
    var hostContext: AppHostContext = hostContext
        private set

    init {
        setRequestHandler("ui/initialize") { request, _ -> initialize(request) }
        setNotificationHandler("ui/notifications/initialized") { onInitialized() }

        setRequestHandler("tools/call") { request, _ ->
            val name = request.string("name")
            val arguments = request.params?.get("arguments")
            if (arguments != null && arguments !is JsonObject) throw invalidParams(request, "arguments must be an object")
            McpJson.encodeToJsonElement(CallToolResult.serializer(), host.callTool(name, arguments.objectOrNull)) as JsonObject
        }
        setRequestHandler("resources/read") { request, _ ->
            McpJson.encodeToJsonElement(ReadResourceResult.serializer(), host.readResource(request.string("uri"))) as JsonObject
        }
        setRequestHandler("ui/open-link") { request, _ ->
            host.openLink(request.string("url"))
            EmptyJsonObject
        }
        setRequestHandler("ui/message") { request, _ ->
            if (request.string("role") != "user") throw invalidParams(request, "role must be \"user\"")
            host.sendMessage(request.content() ?: throw invalidParams(request, "content is required"))
            EmptyJsonObject
        }
        setRequestHandler("ui/update-model-context") { request, _ ->
            host.updateModelContext(request.content().orEmpty(), request.params?.get("structuredContent").objectOrNull)
            EmptyJsonObject
        }
        setRequestHandler("ui/request-display-mode") { request, _ ->
            val mode = displayModeOf(request.string("mode"))
            val current = this.hostContext
            val available = mode != null &&
                mode in current.availableDisplayModes.orEmpty() &&
                appInfo?.availableDisplayModes?.contains(mode) != false
            val actual = if (available) host.requestDisplayMode(mode) else current.displayMode ?: AppDisplayMode.Inline
            buildJsonObject { put("mode", McpJson.encodeToJsonElement(AppDisplayMode.serializer(), actual)) }
        }

        setNotificationHandler("ui/notifications/size-changed") {
            host.onSizeChanged(it.params?.get("width").numberOrNull, it.params?.get("height").numberOrNull)
        }
        setNotificationHandler("ui/notifications/request-teardown") { host.onTeardownRequested() }
        setNotificationHandler("notifications/message", LoggingMessage.serializer()) { host.onLog(it) }
    }

    /** 开始接收界面的消息；应在加载 HTML 之前调用。 */
    suspend fun connect(transport: Transport) {
        open(transport)
    }

    /** 等待界面完成握手。连接关闭时抛出 [McpSdkException]。 */
    suspend fun awaitInitialized(): Unit = initialized.await()

    /** 模型仍在生成参数时，把已补全为合法 JSON 的部分参数交给界面预览。可选。 */
    suspend fun sendToolInputPartial(arguments: JsonObject) {
        awaitInitialized()
        // 完整参数发出后不能再发送部分参数
        if (!toolInputSent.isCompleted) notify("ui/notifications/tool-input-partial", argumentsParams(arguments))
    }

    /** 把工具调用的完整参数交给界面。界面尚未就绪时会等待。 */
    suspend fun sendToolInput(arguments: JsonObject) {
        awaitInitialized()
        notify("ui/notifications/tool-input", argumentsParams(arguments))
        toolInputSent.complete(Unit)
    }

    /** 把工具结果交给界面。规范要求先发送参数，所以会等待 [sendToolInput] 完成。 */
    suspend fun sendToolResult(result: CallToolResult) {
        toolInputSent.await()
        notify("ui/notifications/tool-result", McpJson.encodeToJsonElement(CallToolResult.serializer(), result) as JsonObject)
    }

    /** 告知界面工具调用已取消，不会再有结果。 */
    suspend fun sendToolCancelled(reason: String? = null) {
        awaitInitialized()
        notify("ui/notifications/tool-cancelled", reasonParams(reason))
    }

    /** 更新环境信息，只把有变化的字段通知界面。协议不能表达删除，改为 null 的字段界面会继续沿用旧值。 */
    suspend fun updateHostContext(context: AppHostContext): Unit = contextMutex.withLock {
        hostContext = context
        // 握手完成之前不能通知界面，由 onInitialized 补发
        if (initialized.isCompleted) announceContext()
    }

    private suspend fun announceContext() {
        val current = encode(hostContext)
        val changed = current.filter { (key, value) -> announcedContext[key] != value }
        announcedContext = current
        if (changed.isNotEmpty()) notify("ui/notifications/host-context-changed", JsonObject(changed))
    }

    /** 移除界面之前调用：给界面留出保存数据的时间，然后关闭连接。界面没有及时应答时照常关闭。 */
    suspend fun teardown(reason: String? = null, timeout: Duration = 1.seconds) {
        try {
            if (initialized.isCompleted) requestRaw("ui/resource-teardown", reasonParams(reason), RequestOptions(timeout = timeout))
        } catch (e: McpException) {
            reportError(e)
        } finally {
            withContext(NonCancellable) { close() }
        }
    }

    internal override fun onDisconnected(connection: Connection) {
        val error = McpSdkException(SdkErrorCode.ConnectionClosed, "The app is closed")
        initialized.completeExceptionally(error)
        toolInputSent.completeExceptionally(error)
    }

    private suspend fun onInitialized() {
        if (appInfo == null) throw McpException("The app sent ui/notifications/initialized before ui/initialize")
        contextMutex.withLock {
            try {
                announceContext()
            } finally {
                initialized.complete(Unit)
            }
        }
    }

    private suspend fun initialize(request: JsonRpcRequest): JsonObject = contextMutex.withLock {
        val info = request.params?.get("appInfo").objectOrNull
        val declared = request.params?.get("appCapabilities").objectOrNull ?: EmptyJsonObject
        appInfo = AppInfo(
            name = info?.get("name").stringOrNull,
            version = info?.get("version").stringOrNull,
            availableDisplayModes = declared["availableDisplayModes"].arrayOrNull?.mapNotNull { displayModeOf(it.stringOrNull) },
            capabilities = declared,
        )
        announcedContext = encode(hostContext)
        buildJsonObject {
            // 目前只有一个版本；界面不支持时由它自行断开
            put("protocolVersion", PROTOCOL_VERSION)
            put("hostInfo", McpJson.encodeToJsonElement(Implementation.serializer(), hostInfo))
            put("hostCapabilities", encode(capabilities))
            put("hostContext", announcedContext)
        }
    }

    private fun encode(context: AppHostContext) = McpJson.encodeToJsonElement(AppHostContext.serializer(), context) as JsonObject

    private fun encode(capabilities: AppHostCapabilities) = buildJsonObject {
        if (capabilities.openLinks) put("openLinks", EmptyJsonObject)
        if (capabilities.serverTools) put("serverTools", EmptyJsonObject)
        if (capabilities.serverResources) put("serverResources", EmptyJsonObject)
        if (capabilities.logging) put("logging", EmptyJsonObject)
        if (capabilities.message) putJsonObject("message") { put("text", EmptyJsonObject) }
        if (capabilities.updateModelContext) {
            putJsonObject("updateModelContext") {
                put("text", EmptyJsonObject)
                put("structuredContent", EmptyJsonObject)
            }
        }
        putJsonObject("sandbox") {
            putJsonObject("permissions") { capabilities.permissions.forEach { put(it.key, EmptyJsonObject) } }
            capabilities.csp?.let { put("csp", it.toJson()) }
        }
    }

    private fun argumentsParams(arguments: JsonObject) = buildJsonObject { put("arguments", arguments) }

    private fun reasonParams(reason: String?) = buildJsonObject { reason?.let { put("reason", it) } }

    private fun displayModeOf(value: String?): AppDisplayMode? = when (value) {
        "inline" -> AppDisplayMode.Inline
        "fullscreen" -> AppDisplayMode.Fullscreen
        "pip" -> AppDisplayMode.Pip
        else -> null
    }

    private fun JsonRpcRequest.string(key: String): String =
        params?.get(key).stringOrNull ?: throw invalidParams(this, "$key must be a string")

    /** 规范正文写的是单个内容块，官方 SDK 发送的是数组，两种都接受。 */
    private fun JsonRpcRequest.content(): List<ContentBlock>? {
        val value = params?.get("content")
        if (value == null || value is JsonNull) return null
        return try {
            McpJson.decodeFromJsonElement(ListSerializer(ContentBlock.serializer()), value as? JsonArray ?: JsonArray(listOf(value)))
        } catch (e: IllegalArgumentException) {
            throw invalidParams(this, e.message.orEmpty())
        }
    }

    private fun invalidParams(request: JsonRpcRequest, reason: String) =
        McpProtocolException(ProtocolErrorCode.INVALID_PARAMS, "Invalid params for ${request.method}: $reason")

    companion object {
        /** 界面与应用之间的协议版本，与 MCP 本身的版本无关。 */
        const val PROTOCOL_VERSION: String = "2026-01-26"
    }
}

/**
 * 以文本收发消息的传输，用于连接 WebView 等只能传递字符串的信道。
 *
 * @param post 把一条 JSON 文本送到界面，界面侧应以 `message` 事件的形式收到解析后的对象。
 */
class AppMessageTransport(private val post: suspend (text: String) -> Unit) : Transport {
    @Volatile
    private var listener: TransportListener? = null

    override suspend fun start(listener: TransportListener) {
        check(this.listener == null) { "AppMessageTransport already started" }
        this.listener = listener
    }

    /** 收到界面发来的一条 JSON 文本时调用，可在任意线程调用。连接之前和关闭之后的消息会被忽略。 */
    fun receive(text: String) {
        val listener = listener ?: return
        val message = try {
            JsonRpcMessage.parse(text)
        } catch (e: IllegalArgumentException) {
            listener.onError(McpException("The app sent an invalid message: ${e.message}", e))
            return
        }
        listener.onMessage(message)
    }

    override suspend fun send(message: JsonRpcMessage, options: TransportSendOptions) {
        if (listener == null) throw McpSdkException(SdkErrorCode.NotConnected, "Not connected")
        post(message.toJson().toString())
    }

    override suspend fun close() {
        val closing = listener ?: return
        listener = null
        closing.onClose()
    }
}
