package mcp4k

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import mcp4k.client.Client
import mcp4k.client.ClientOptions
import mcp4k.client.VersionNegotiationMode
import mcp4k.client.VersionNegotiationOptions
import mcp4k.transport.InMemoryTransport
import mcp4k.transport.TransportListener
import mcp4k.types.Implementation
import mcp4k.types.JsonRpcError
import mcp4k.types.JsonRpcMessage
import mcp4k.types.JsonRpcNotification
import mcp4k.types.JsonRpcRequest
import mcp4k.types.JsonRpcResponse
import mcp4k.types.JsonRpcResult
import mcp4k.types.McpProtocolException
import mcp4k.types.ProtocolErrorCode

fun json(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject

/** 按方法名应答的内存服务器。处理器返回 null 表示不应答。 */
class FakeServer(private val scope: CoroutineScope, private val capabilities: String = "{}") {
    val requests = mutableListOf<JsonRpcRequest>()
    val notifications = Channel<JsonRpcNotification>(Channel.UNLIMITED)
    val responses = Channel<JsonRpcResponse>(Channel.UNLIMITED)
    private val handlers = mutableMapOf<String, suspend (JsonRpcRequest) -> JsonObject?>()
    private lateinit var transport: InMemoryTransport

    fun on(method: String, handler: suspend (JsonRpcRequest) -> JsonObject?) {
        handlers[method] = handler
    }

    fun count(method: String) = requests.count { it.method == method }
    fun last(method: String) = requests.last { it.method == method }

    fun supportLegacy() = on("initialize") {
        json("""{"protocolVersion":"2025-11-25","capabilities":$capabilities,"serverInfo":{"name":"fake","version":"1"}}""")
    }

    fun supportModern() = on("server/discover") {
        json("""{"resultType":"complete","supportedVersions":["2026-07-28"],"capabilities":$capabilities,"ttlMs":0,"cacheScope":"private"}""")
    }

    suspend fun send(message: JsonRpcMessage) = transport.send(message)
    suspend fun notify(method: String, params: String? = null) = send(JsonRpcNotification(method, params?.let(::json)))
    suspend fun disconnect() = transport.close()

    suspend fun connect(client: Client): Client {
        val (clientSide, serverSide) = InMemoryTransport.createLinkedPair()
        transport = serverSide
        serverSide.start(object : TransportListener {
            override fun onMessage(message: JsonRpcMessage) {
                when (message) {
                    is JsonRpcRequest -> {
                        requests += message
                        scope.launch { answer(message) }
                    }
                    is JsonRpcNotification -> notifications.trySend(message)
                    is JsonRpcResponse -> responses.trySend(message)
                }
            }

            override fun onError(error: Throwable) = throw error
            override fun onClose() = Unit
        })
        client.connect(clientSide)
        return client
    }

    private suspend fun answer(request: JsonRpcRequest) {
        val response = try {
            val handler = handlers[request.method]
                ?: throw McpProtocolException(ProtocolErrorCode.METHOD_NOT_FOUND, "Method not found: ${request.method}")
            JsonRpcResult(request.id, handler(request) ?: return)
        } catch (e: CancellationException) {
            throw e
        } catch (e: McpProtocolException) {
            JsonRpcError(request.id, e.code, e.message.orEmpty(), e.data)
        }
        transport.send(response)
    }
}

fun testClient(scope: CoroutineScope, options: ClientOptions = ClientOptions(), modern: Boolean = false) = Client(
    Implementation("test", "1"),
    options.copy(
        coroutineContext = scope.coroutineContext,
        versionNegotiation = VersionNegotiationOptions(if (modern) VersionNegotiationMode.Auto else VersionNegotiationMode.Legacy),
    ),
)
