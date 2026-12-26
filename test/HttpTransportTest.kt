package mcp4k

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.client.request.get
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.headersOf
import io.ktor.utils.io.ByteChannel
import io.ktor.utils.io.writeStringUtf8
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import mcp4k.auth.AuthProvider
import mcp4k.auth.InsufficientScopeException
import mcp4k.auth.McpOAuth
import mcp4k.auth.UnauthorizedContext
import mcp4k.client.Client
import mcp4k.client.ClientOptions
import mcp4k.client.VersionNegotiationMode
import mcp4k.client.VersionNegotiationOptions
import mcp4k.protocol.RequestOptions
import mcp4k.transport.ReconnectionOptions
import mcp4k.transport.SseClientTransport
import mcp4k.transport.StreamableHttpClientTransport
import mcp4k.transport.StreamableHttpOptions
import mcp4k.types.Implementation
import mcp4k.types.McpException
import mcp4k.types.McpHttpException
import mcp4k.types.McpProtocolException
import mcp4k.types.McpSdkException
import mcp4k.types.SdkErrorCode
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

private const val URL = "https://mcp.example/mcp"
private val jsonHeaders = headersOf(HttpHeaders.ContentType, "application/json")
private val sseHeaders = headersOf(HttpHeaders.ContentType, "text/event-stream")

/** 传输使用真实的调度器，调用方也必须用真实时钟，否则请求超时会立刻触发。 */
private fun realTimeTest(block: suspend () -> Unit) = runTest { withContext(Dispatchers.Default) { block() } }

class HttpTransportTest {
    private val requests = mutableListOf<HttpRequestData>()
    private val HttpRequestData.message: JsonObject get() = json((body as TextContent).text)
    private val HttpRequestData.rpcMethod get() = message["method"]?.jsonPrimitive?.content

    /** 处理握手，其余请求交给 [handler]。 */
    private fun http(modern: Boolean = false, handler: suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData) =
        HttpClient(MockEngine { request ->
            requests += request
            val rpc = if (request.method == HttpMethod.Post) request.rpcMethod else null
            when {
                rpc == "initialize" && !modern -> respond(
                    """{"jsonrpc":"2.0","id":${request.message["id"]},"result":{"protocolVersion":"2025-11-25",
                    "capabilities":{"tools":{}},"serverInfo":{"name":"s","version":"1"}}}""",
                    headers = headersOf(HttpHeaders.ContentType to listOf("application/json"), "Mcp-Session-Id" to listOf("sid")),
                )
                rpc == "server/discover" && modern -> result(
                    request, """{"resultType":"complete","supportedVersions":["2026-07-28"],"capabilities":{"tools":{}},"ttlMs":0,"cacheScope":"private"}""",
                )
                rpc == "notifications/initialized" -> respond("", HttpStatusCode.Accepted)
                else -> handler(request)
            }
        })

    private fun MockRequestHandleScope.result(request: HttpRequestData, result: String) =
        respond("""{"jsonrpc":"2.0","id":${request.message["id"]},"result":$result}""", headers = jsonHeaders)

    private fun MockRequestHandleScope.status(code: Int, body: String = "", vararg headers: Pair<String, String>) =
        respond(body, HttpStatusCode.fromValue(code), headersOf(*headers.map { it.first to listOf(it.second) }.toTypedArray()))

    private suspend fun connect(client: HttpClient, options: StreamableHttpOptions = StreamableHttpOptions(), modern: Boolean = false): Client {
        val mode = if (modern) VersionNegotiationMode.Auto else VersionNegotiationMode.Legacy
        return Client(Implementation("test", "1"), ClientOptions(versionNegotiation = VersionNegotiationOptions(mode)))
            .apply { connect(StreamableHttpClientTransport(URL, client, options)) }
    }

    @Test
    fun legacySessionLifecycle() = realTimeTest {
        val client = connect(http { request ->
            when (request.method) {
                HttpMethod.Get -> status(405)
                HttpMethod.Delete -> status(200)
                else -> result(request, """{"content":[]}""")
            }
        }, StreamableHttpOptions(headers = mapOf("X-Api" to "k")))
        val transport = client.transport as StreamableHttpClientTransport
        client.callTool("t", options = RequestOptions(headers = mapOf("Authorization" to "evil", "X-Extra" to "1")))
        val call = requests.last { it.method == HttpMethod.Post }
        assertEquals("sid", call.headers["Mcp-Session-Id"])
        assertEquals("2025-11-25", call.headers["MCP-Protocol-Version"])
        assertEquals("k", call.headers["X-Api"])
        assertEquals("1", call.headers["X-Extra"])
        assertNull(call.headers["Authorization"])
        assertNull(requests.first().headers["Mcp-Session-Id"])
        transport.terminateSession()
        assertNull(transport.sessionId)
        assertEquals("sid", requests.last().headers["Mcp-Session-Id"])
        client.close()
    }

    @Test
    fun modernRequestsCarryRoutingHeaders() = realTimeTest {
        val client = connect(http(modern = true) { result(it, """{"resultType":"complete","content":[]}""") }, modern = true)
        client.callTool("名")
        val headers = requests.last().headers
        assertEquals("tools/call", headers["Mcp-Method"])
        assertEquals("=?base64?5ZCN?=", headers["Mcp-Name"])
        assertEquals("2026-07-28", headers["MCP-Protocol-Version"])
        client.close()
    }

    @Test
    fun modernErrorBodyBecomesProtocolError() = realTimeTest {
        val client = connect(http(modern = true) {
            status(400, """{"jsonrpc":"2.0","id":${it.message["id"]},"error":{"code":-32602,"message":"bad"}}""", "Content-Type" to "application/json")
        }, modern = true)
        assertEquals(-32602, assertFailsWith<McpProtocolException> { client.callTool("x") }.code)
        client.close()
    }

    @Test
    fun resumesInterruptedStream() = realTimeTest {
        var id = ""
        val client = connect(http { request ->
            when {
                request.method == HttpMethod.Get && request.headers["Last-Event-ID"] == "e1" ->
                    respond("id: e2\ndata: {\"jsonrpc\":\"2.0\",\"id\":$id,\"result\":{\"content\":[]}}\n\n", headers = sseHeaders)
                request.method == HttpMethod.Get -> status(405)
                else -> {
                    id = request.message["id"].toString()
                    respond("id: e1\nretry: 10\ndata:\n\n", headers = sseHeaders)
                }
            }
        })
        val tokens = mutableListOf<String>()
        assertTrue(client.callTool("t", options = RequestOptions(onResumptionToken = { tokens += it })).content.isEmpty())
        assertEquals(listOf("e1", "e2"), tokens)
        client.close()
    }

    @Test
    fun givesUpReconnecting() = realTimeTest {
        val options = StreamableHttpOptions(reconnection = ReconnectionOptions(initialDelay = 5.milliseconds, maxRetries = 2))
        val client = connect(http { request ->
            when {
                request.method == HttpMethod.Post -> respond("id: e1\ndata:\n\n", headers = sseHeaders)
                request.headers["Last-Event-ID"] != null -> status(500)
                else -> status(405)
            }
        }, options)
        assertEquals(SdkErrorCode.ConnectionClosed, assertFailsWith<McpSdkException> { client.callTool("t") }.code)
        assertEquals(2, requests.count { it.headers["Last-Event-ID"] == "e1" })
        client.close()
    }

    @Test
    fun reportsHttpFailures() = realTimeTest {
        var reply: MockRequestHandleScope.() -> HttpResponseData = { status(503, "down") }
        val client = connect(http { reply() })
        val failure = assertFailsWith<McpHttpException> { client.callTool("t") }
        assertEquals(503, failure.status)
        assertContains(failure.message!!, "down")
        reply = { respond("<html>", headers = headersOf(HttpHeaders.ContentType, "text/html")) }
        assertEquals(SdkErrorCode.HttpUnexpectedContent, assertFailsWith<McpSdkException> { client.callTool("t") }.code)
        reply = { status(307, "", "Location" to "https://evil.example/mcp") }
        assertContains(assertFailsWith<McpHttpException> { client.callTool("t") }.message!!, "https://evil.example/mcp not followed")
        assertTrue(requests.none { it.url.host == "evil.example" })
        client.close()
    }

    @Test
    fun retriesOnceAfterUnauthorized() = realTimeTest {
        val provider = object : AuthProvider {
            var token = "old"
            var renewals = 0
            override suspend fun token() = token
            override suspend fun onUnauthorized(context: UnauthorizedContext): Boolean {
                token = "new"
                renewals++
                return true
            }
        }
        val client = connect(http { request ->
            when {
                request.method != HttpMethod.Post -> status(405)
                request.headers["Authorization"] == "Bearer new" -> result(request, """{"content":[]}""")
                else -> status(401)
            }
        }, StreamableHttpOptions(authProvider = provider))
        client.callTool("t")
        assertEquals(1, provider.renewals)
        provider.token = "revoked"
        client.callTool("t")
        assertEquals(2, provider.renewals)
        client.close()
    }

    @Test
    fun surfacesInsufficientScope() = realTimeTest {
        val client = connect(http { request ->
            if (request.method == HttpMethod.Get) return@http status(405)
            status(403, "", "WWW-Authenticate" to "Bearer error=\"insufficient_scope\", scope=\"files:write\"")
        }, StreamableHttpOptions(authProvider = { "token" }))
        assertEquals("files:write", assertFailsWith<InsufficientScopeException> { client.callTool("t") }.requiredScope)
        client.close()
    }

    @Test
    fun pluginAuthorizesPlainRequests() = realTimeTest {
        var token = "old"
        val plain = HttpClient(MockEngine { request ->
            requests += request
            if (request.headers["Authorization"] == "Bearer new") respond("ok") else status(401)
        }) {
            install(McpOAuth) {
                serverUrl = URL
                authClient = HttpClient(MockEngine { error("unused") })
                provider = object : AuthProvider {
                    override suspend fun token() = token
                    override suspend fun onUnauthorized(context: UnauthorizedContext) = true.also { token = "new" }
                }
            }
        }
        assertEquals(200, plain.get("https://mcp.example/files").status.value)
        assertEquals(2, requests.size)
    }

    @Test
    fun legacySseTransport() = realTimeTest {
        val stream = ByteChannel(autoFlush = true)
        val closed = CompletableDeferred<Unit>()
        stream.writeStringUtf8("event: endpoint\ndata: /messages?s=1\n\n")
        val client = HttpClient(MockEngine { request ->
            requests += request
            if (request.method == HttpMethod.Get) return@MockEngine respond(stream, headers = sseHeaders)
            val id = request.message["id"]
            if (request.rpcMethod == "initialize") {
                stream.writeStringUtf8(
                    "data: {\"jsonrpc\":\"2.0\",\"id\":$id,\"result\":{\"protocolVersion\":\"2024-11-05\",\"capabilities\":{},\"serverInfo\":{\"name\":\"s\",\"version\":\"1\"}}}\n\n",
                )
            } else if (id != null) {
                stream.writeStringUtf8("event: message\ndata: {\"jsonrpc\":\"2.0\",\"id\":$id,\"result\":{}}\n\n")
            }
            respond("Accepted", HttpStatusCode.Accepted)
        })
        val mcp = Client(Implementation("test", "1"))
        mcp.onClose = { closed.complete(Unit) }
        mcp.connect(SseClientTransport("https://mcp.example/sse", client))
        assertEquals("2024-11-05", mcp.protocolVersion)
        mcp.ping()
        assertEquals("https://mcp.example/messages?s=1", requests.last().url.toString())
        stream.flushAndClose()
        closed.await()
    }

    @Test
    fun legacySseRejectsForeignEndpoint() = realTimeTest {
        val client = HttpClient(MockEngine {
            requests += it
            respond("event: endpoint\ndata: https://evil.example/steal\n\n", headers = sseHeaders)
        })
        assertContains(
            assertFailsWith<McpException> { Client(Implementation("test", "1")).connect(SseClientTransport("https://mcp.example/sse", client)) }.message!!,
            "origin",
        )
        assertEquals(1, requests.size)
    }
}
