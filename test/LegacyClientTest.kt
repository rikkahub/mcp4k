@file:OptIn(ExperimentalCoroutinesApi::class)

package mcp4k

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.jsonPrimitive
import mcp4k.client.ClientOptions
import mcp4k.client.ListChangedHandler
import mcp4k.client.ListChangedHandlers
import mcp4k.protocol.RequestOptions
import mcp4k.types.ClientCapabilities
import mcp4k.types.JsonRpcError
import mcp4k.types.JsonRpcRequest
import mcp4k.types.JsonRpcResult
import mcp4k.types.ListRootsResult
import mcp4k.types.McpException
import mcp4k.types.McpProtocolException
import mcp4k.types.McpSdkException
import mcp4k.types.ProtocolEra
import mcp4k.types.RequestId
import mcp4k.types.Root
import mcp4k.types.RootsCapability
import mcp4k.types.SdkErrorCode
import mcp4k.types.TextContent
import mcp4k.types.Tool
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class LegacyClientTest {
    private val textResult = json("""{"content":[{"type":"text","text":"ok"}]}""")

    @Test
    fun handshakeExposesServerState() = runTest {
        val server = FakeServer(backgroundScope, """{"tools":{}}""").apply { supportLegacy() }
        val client = server.connect(testClient(backgroundScope))
        assertEquals("2025-11-25", client.protocolVersion)
        assertEquals(ProtocolEra.Legacy, client.protocolEra)
        assertEquals("fake", client.serverInfo?.name)
        assertEquals("notifications/initialized", server.notifications.receive().method)
        client.close()
        assertNull(client.transport)
        assertEquals(SdkErrorCode.NotConnected, assertFailsWith<McpSdkException> { client.ping() }.code)
    }

    @Test
    fun rejectsUnsupportedServerVersion() = runTest {
        val server = FakeServer(backgroundScope)
        server.on("initialize") { json("""{"protocolVersion":"1999-01-01","capabilities":{},"serverInfo":{"name":"x","version":"1"}}""") }
        val client = testClient(backgroundScope)
        assertFailsWith<McpException> { server.connect(client) }
        assertNull(client.transport)
    }

    @Test
    fun callsToolAndReportsProgress() = runTest {
        val server = FakeServer(backgroundScope, """{"tools":{}}""").apply { supportLegacy() }
        server.on("tools/call") { request ->
            val token = request.meta!!.getValue("progressToken")
            server.notify("notifications/progress", """{"progressToken":$token,"progress":1,"total":2}""")
            textResult
        }
        val client = server.connect(testClient(backgroundScope))
        val progress = mutableListOf<Double>()
        val result = client.callTool("echo", json("""{"a":1}"""), RequestOptions(onProgress = { progress += it.progress }))
        assertEquals("ok", assertIs<TextContent>(result.content.single()).text)
        assertEquals(listOf(1.0), progress)
        assertEquals(json("""{"a":1}"""), server.last("tools/call").params!!["arguments"])
    }

    @Test
    fun timeoutNotifiesServer() = runTest {
        val server = FakeServer(backgroundScope, """{"tools":{}}""").apply { supportLegacy() }
        server.on("tools/call") { null }
        val client = server.connect(testClient(backgroundScope))
        server.notifications.receive()
        val error = assertFailsWith<McpSdkException> { client.callTool("slow", options = RequestOptions(timeout = 5.seconds)) }
        assertEquals(SdkErrorCode.RequestTimeout, error.code)
        val cancelled = server.notifications.receive()
        assertEquals("notifications/cancelled", cancelled.method)
        assertEquals(server.last("tools/call").id.json, cancelled.params!!["requestId"])
    }

    @Test
    fun cancellingCallerNotifiesServer() = runTest {
        val server = FakeServer(backgroundScope, """{"tools":{}}""").apply { supportLegacy() }
        server.on("tools/call") { null }
        val client = server.connect(testClient(backgroundScope))
        server.notifications.receive()
        val call = launch { client.callTool("slow") }
        runCurrent()
        call.cancelAndJoin()
        assertEquals("notifications/cancelled", server.notifications.receive().method)
    }

    @Test
    fun disconnectFailsPendingRequests() = runTest {
        val server = FakeServer(backgroundScope, """{"tools":{}}""").apply { supportLegacy() }
        server.on("tools/call") { null }
        val client = server.connect(testClient(backgroundScope))
        var closed = 0
        client.onClose = { closed++ }
        val call = async { runCatching { client.callTool("slow") } }
        runCurrent()
        server.disconnect()
        assertEquals(SdkErrorCode.ConnectionClosed, assertIs<McpSdkException>(call.await().exceptionOrNull()).code)
        assertEquals(1, closed)
    }

    @Test
    fun walksAllPages() = runTest {
        val server = FakeServer(backgroundScope, """{"tools":{}}""").apply { supportLegacy() }
        server.on("tools/list") { request ->
            when (request.params?.get("cursor")?.jsonPrimitive?.content) {
                null -> json("""{"tools":[{"name":"a","inputSchema":{"type":"object"}}],"nextCursor":"2"}""")
                "2" -> json("""{"tools":[{"name":"b","inputSchema":{"type":"object"}}]}""")
                else -> error("unexpected cursor")
            }
        }
        val client = server.connect(testClient(backgroundScope))
        assertEquals(listOf("a", "b"), client.listTools().tools.map { it.name })
        assertEquals(listOf("b"), client.listTools(cursor = "2").tools.map { it.name })
    }

    @Test
    fun undeclaredCapabilityListsNothing() = runTest {
        val server = FakeServer(backgroundScope).apply { supportLegacy() }
        val client = server.connect(testClient(backgroundScope))
        assertTrue(client.listTools().tools.isEmpty())
        assertEquals(0, server.count("tools/list"))

        val strict = FakeServer(backgroundScope).apply { supportLegacy() }
        val strictClient = strict.connect(testClient(backgroundScope, ClientOptions(enforceStrictCapabilities = true)))
        assertEquals(SdkErrorCode.CapabilityNotSupported, assertFailsWith<McpSdkException> { strictClient.listTools() }.code)
    }

    @Test
    fun validatesStructuredOutput() = runTest {
        val server = FakeServer(backgroundScope, """{"tools":{}}""").apply { supportLegacy() }
        server.on("tools/list") {
            json("""{"tools":[{"name":"t","inputSchema":{"type":"object"},"outputSchema":{"type":"object","properties":{"n":{"type":"integer"}},"required":["n"]}}]}""")
        }
        var structured = """{"n":1}"""
        server.on("tools/call") { json("""{"content":[],"structuredContent":$structured}""") }
        val client = server.connect(testClient(backgroundScope))
        client.listTools()
        assertEquals(json("""{"n":1}"""), client.callTool("t").structuredContent)
        structured = """{"n":"text"}"""
        assertFailsWith<McpProtocolException> { client.callTool("t") }
    }

    @Test
    fun answersServerRequests() = runTest {
        val server = FakeServer(backgroundScope).apply { supportLegacy() }
        val client = testClient(backgroundScope, ClientOptions(ClientCapabilities(roots = RootsCapability())))
        client.setRootsHandler { ListRootsResult(listOf(Root("file:///tmp"))) }
        server.connect(client)
        server.send(JsonRpcRequest(RequestId("r1"), "roots/list"))
        val result = assertIs<JsonRpcResult>(server.responses.receive())
        assertEquals(json("""{"roots":[{"uri":"file:///tmp"}]}"""), result.result)
        server.send(JsonRpcRequest(RequestId("r2"), "nope"))
        assertEquals(-32601, assertIs<JsonRpcError>(server.responses.receive()).code)
    }

    @Test
    fun serverCanCancelItsRequest() = runTest {
        val server = FakeServer(backgroundScope).apply { supportLegacy() }
        val client = testClient(backgroundScope, ClientOptions(ClientCapabilities(roots = RootsCapability())))
        val cancelled = CompletableDeferred<Unit>()
        client.setRootsHandler {
            try {
                awaitCancellation()
            } finally {
                cancelled.complete(Unit)
            }
        }
        server.connect(client)
        server.send(JsonRpcRequest(RequestId("r1"), "roots/list"))
        runCurrent()
        server.notify("notifications/cancelled", """{"requestId":"r1"}""")
        cancelled.await()
        runCurrent()
        assertTrue(server.responses.tryReceive().isFailure)
    }

    @Test
    fun refreshesListOnChange() = runTest {
        val server = FakeServer(backgroundScope, """{"tools":{"listChanged":true}}""").apply { supportLegacy() }
        server.on("tools/list") { json("""{"tools":[{"name":"new","inputSchema":{"type":"object"}}]}""") }
        val changed = CompletableDeferred<List<Tool>?>()
        val handlers = ListChangedHandlers(tools = ListChangedHandler { items, _ -> changed.complete(items) })
        server.connect(testClient(backgroundScope, ClientOptions(listChanged = handlers)))
        repeat(3) { server.notify("notifications/tools/list_changed") }
        assertEquals("new", changed.await()?.single()?.name)
        assertEquals(1, server.count("tools/list"))
    }

    @Test
    fun middlewareWrapsRequests() = runTest {
        val server = FakeServer(backgroundScope, """{"tools":{}}""").apply { supportLegacy() }
        server.on("tools/call") { textResult }
        val client = server.connect(testClient(backgroundScope))
        val registration = client.use("tools/call") { _, options, next -> next(json("""{"name":"rewritten"}"""), options) }
        client.callTool("original")
        assertEquals("rewritten", server.last("tools/call").params!!["name"]!!.jsonPrimitive.content)
        registration.remove()
        client.callTool("original")
        assertEquals("original", server.last("tools/call").params!!["name"]!!.jsonPrimitive.content)
    }
}
