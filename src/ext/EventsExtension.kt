package mcp4k.ext

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import mcp4k.client.Client
import mcp4k.client.ClientExtension
import mcp4k.client.ClientExtensionContext
import mcp4k.protocol.ParamHeaderDeclaration
import mcp4k.protocol.ParamHeaderScan
import mcp4k.protocol.ParamHeaders
import mcp4k.protocol.Registration
import mcp4k.protocol.RequestOptions
import mcp4k.transport.TransportKind
import mcp4k.types.LoggingLevel
import mcp4k.types.McpSdkException
import mcp4k.types.ProtocolEra
import mcp4k.types.SdkErrorCode
import mcp4k.util.EmptyJsonObject
import kotlin.concurrent.Volatile
import kotlin.coroutines.ContinuationInterceptor
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/**
 * 事件扩展（SEP-3415）：订阅服务器上的事件，支持轮询、推送与 webhook 三种投递方式。
 *
 * 只能用于 2026-07-28 起的协议版本。一个实例只能装入一个 Client。
 *
 * @param webhook 配置后才会使用 webhook 投递。
 * @param minPollInterval 轮询与续订的最小间隔，服务器要求更短时以此为准。
 */
class EventsExtension internal constructor(
    private val webhook: WebhookOptions?,
    private val minPollInterval: Duration,
    private val now: () -> Instant,
) : ClientExtension {
    constructor(webhook: WebhookOptions? = null, minPollInterval: Duration = 1.seconds) : this(webhook, minPollInterval, systemNow)

    override val id: String get() = ID

    private val receiver = WebhookReceiver(now)
    private val webhooks = webhook?.let { WebhookSubscriptions(it, receiver, minPollInterval) }

    @Volatile
    private var attached: EventsConnection? = null

    init {
        require(minPollInterval.isPositive() && minPollInterval.isFinite()) { "minPollInterval must be positive and finite" }
    }

    override fun setup(context: ClientExtensionContext) {
        check(attached == null) { "EventsExtension is already installed on a client" }
        attached = EventsConnection(context.client, now)
    }

    /** 当前连接的服务器是否支持事件。 */
    val isSupported: Boolean
        get() = attached?.client?.let { it.protocolEra == ProtocolEra.Modern && it.serverCapabilities?.extensions?.get(ID) != null } == true

    /** 列出事件类型；不传 [cursor] 时自动取完所有页。 */
    suspend fun list(cursor: String? = null): ListEventsResult = require("events/list").run { withContext(dispatcher) { list(cursor) } }

    /** 订阅事件。首次订阅成功后返回；之后的临时故障会自动恢复。 */
    suspend fun subscribe(options: EventSubscribeOptions): EventSubscription {
        val connection = require("subscribe")
        val floor = if (options.cursor != null && options.maxAge != null) now() - options.maxAge else null
        return withContext(connection.dispatcher) {
            val descriptor = connection.descriptor(options.name)
                ?: connection.run { list(); descriptor(options.name) }
                ?: throw eventNotFound()
            val mode = select(options, descriptor)
            try {
                subscribeIn(mode, descriptor, options, connection, floor)
            } catch (e: EventsException) {
                if (!e.isModeRefusal()) throw e
                // 缓存的描述可能过时，刷新后换一种方式
                val fresh = try {
                    connection.list()
                    connection.descriptor(options.name)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    null
                } ?: throw e
                val again = select(options, fresh)
                if (again == mode) throw e
                subscribeIn(again, fresh, options, connection, floor)
            }
        }
    }

    /** 处理服务器发到 webhook 地址的请求，返回值应原样回复。 */
    suspend fun handleWebhook(request: WebhookRequest): WebhookResponse {
        val connection = attached ?: return WebhookResponse(503)
        return withContext(connection.dispatcher) { receiver.handle(request) }
    }

    private fun select(options: EventSubscribeOptions, descriptor: EventDescriptor): DeliveryMode {
        val usable = listOf(DeliveryMode.Webhook, DeliveryMode.Push, DeliveryMode.Poll).filter {
            (it != DeliveryMode.Webhook || webhook != null) && (options.delivery == null || options.delivery == it)
        }
        return usable.find { it in descriptor.delivery } ?: throw NoCompatibleDeliveryModeException(options.name, descriptor.delivery, usable)
    }

    private suspend fun subscribeIn(
        mode: DeliveryMode,
        descriptor: EventDescriptor,
        options: EventSubscribeOptions,
        connection: EventsConnection,
        floor: Instant?,
    ): EventSubscription {
        val canFallBack = options.delivery == null && mode == DeliveryMode.Push && DeliveryMode.Poll in descriptor.delivery
        return try {
            start(mode, options, connection, floor, canFallBack)
        } catch (e: PushUnavailableException) {
            connection.report(e)
            start(DeliveryMode.Poll, options, connection, floor, canFallBack = false)
        }
    }

    private suspend fun start(
        mode: DeliveryMode,
        options: EventSubscribeOptions,
        connection: EventsConnection,
        floor: Instant?,
        canFallBack: Boolean,
    ): EventSubscription {
        val queue = SubscriptionQueue(mode, options, connection)
        val target = SubscriptionTarget(options, queue, connection, floor)
        val driver = when (mode) {
            DeliveryMode.Poll -> PollDriver(target, minPollInterval)
            DeliveryMode.Push -> PushDriver(target, canFallBack)
            DeliveryMode.Webhook -> webhooks!!.driver(target)
        }
        queue.onClose = driver::stop
        try {
            driver.start()
        } catch (e: Throwable) {
            withContext(NonCancellable) { queue.close() }
            throw e
        }
        return queue
    }

    private fun require(method: String): EventsConnection {
        val connection = checkNotNull(attached) { "Pass this EventsExtension in ClientOptions.extensions before calling $method" }
        if (!isSupported) {
            throw McpSdkException(SdkErrorCode.CapabilityNotSupported, "The server does not support the $ID extension (required for $method)")
        }
        return connection
    }

    companion object {
        const val ID: String = "io.modelcontextprotocol/events"
    }
}

/** 需要镜像到 HTTP 头的参数来源。 */
internal class ParamMirror(val name: String, val arguments: JsonObject?)

/** 扩展与 Client 之间的接口，并缓存事件描述。除构造外都在 [dispatcher] 上使用。 */
internal class EventsConnection(val client: Client, val now: () -> Instant) {
    private class Cached(val descriptor: EventDescriptor, val declarations: List<ParamHeaderDeclaration>)

    val dispatcher: CoroutineDispatcher = (client.baseContext[ContinuationInterceptor] as CoroutineDispatcher).limitedParallelism(1)
    val scope = CoroutineScope(client.baseContext + dispatcher + SupervisorJob(client.baseContext[Job]))
    private val descriptors = HashMap<String, Cached>()

    val mirrorsHeaders: Boolean get() = client.protocolEra == ProtocolEra.Modern

    fun onClose(listener: () -> Unit): Registration = client.addCloseListener { scope.launch { listener() } }

    fun report(error: Throwable) = client.reportError(error)

    fun descriptor(name: String): EventDescriptor? = descriptors[name]?.descriptor

    /** 错误是否意味着连接已经断开。 */
    fun closedErrorOf(error: Throwable): McpSdkException? = when {
        error is McpSdkException && error.code == SdkErrorCode.ConnectionClosed -> error
        error is McpSdkException && error.code == SdkErrorCode.NotConnected || client.transport == null -> connectionClosed(error)
        else -> null
    }

    suspend fun list(cursor: String? = null): ListEventsResult {
        val method = "events/list"
        val page = try {
            if (cursor == null) {
                client.walkPages(method, EmptyJsonObject, "events", RequestOptions.Default)
            } else {
                client.requestRaw(method, buildJsonObject { put("cursor", cursor) })
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw eventsErrorOf(e)
        }
        val result = client.decode(method, page, ListEventsResult.serializer())
        if (cursor == null) descriptors.clear()
        return result.copy(events = result.events.filter(::remember))
    }

    private fun remember(descriptor: EventDescriptor): Boolean {
        val scan = ParamHeaders.scan(descriptor.inputSchema)
        if (scan is ParamHeaderScan.Invalid && client.transport?.kind != TransportKind.Stdio) {
            descriptors -= descriptor.name
            client.log(LoggingLevel.Warning, "Ignoring event type '${descriptor.name}': invalid x-mcp-header declaration: ${scan.reason}")
            return false
        }
        descriptors[descriptor.name] = Cached(descriptor, (scan as? ParamHeaderScan.Valid)?.declarations.orEmpty())
        return true
    }

    fun paramHeaders(mirror: ParamMirror): Map<String, String> {
        val declarations = if (mirrorsHeaders) descriptors[mirror.name]?.declarations.orEmpty() else emptyList()
        return ParamHeaders.build(declarations, mirror.arguments)
    }

    suspend fun <T> request(method: String, params: JsonObject, serializer: KSerializer<T>, mirror: ParamMirror): T {
        suspend fun send() = client.request(method, params, serializer, RequestOptions(headers = paramHeaders(mirror)))
        return try {
            try {
                send()
            } catch (e: Exception) {
                if (!isHeaderMismatch(e) || !mirrorsHeaders) throw e
                list()
                send()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw eventsErrorOf(e)
        }
    }
}
