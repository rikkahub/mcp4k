package mcp4k

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import mcp4k.client.CacheMode
import mcp4k.client.ClientOptions
import mcp4k.client.SubscriptionEnd
import mcp4k.ext.CallToolOutcome
import mcp4k.ext.TaskStatus
import mcp4k.ext.TasksExtension
import mcp4k.types.ClientCapabilities
import mcp4k.types.ElicitAction
import mcp4k.types.ElicitResult
import mcp4k.types.ElicitationCapability
import mcp4k.types.McpProtocol
import mcp4k.types.McpSdkException
import mcp4k.types.ProtocolEra
import mcp4k.types.SdkErrorCode
import mcp4k.types.SubscriptionFilter
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class ModernClientTest {
    @Test
    fun discoversAndSendsEnvelope() = runTest {
        val server = FakeServer(backgroundScope, """{"tools":{}}""").apply { supportModern() }
        server.on("tools/list") { json("""{"resultType":"complete","tools":[],"ttlMs":0,"cacheScope":"private"}""") }
        val client = server.connect(testClient(backgroundScope, modern = true))
        assertEquals(ProtocolEra.Modern, client.protocolEra)
        client.listTools()
        val meta = server.last("tools/list").meta!!
        assertEquals("2026-07-28", meta[McpProtocol.META_PROTOCOL_VERSION]!!.jsonPrimitive.content)
        assertTrue(McpProtocol.META_CLIENT_CAPABILITIES in meta)
        assertEquals(0, server.count("initialize"))
    }

    @Test
    fun fallsBackToLegacy() = runTest {
        val server = FakeServer(backgroundScope).apply { supportLegacy() }
        val client = server.connect(testClient(backgroundScope, modern = true))
        assertEquals(ProtocolEra.Legacy, client.protocolEra)
        assertEquals(1, server.count("server/discover"))
        assertEquals(1, server.count("initialize"))
    }

    @Test
    fun fulfillsRequiredInput() = runTest {
        val server = FakeServer(backgroundScope, """{"tools":{}}""").apply { supportModern() }
        server.on("tools/call") { request ->
            if ("inputResponses" !in request.params!!) {
                json(
                    """{"resultType":"input_required","requestState":"opaque","inputRequests":{"q":{"method":"elicitation/create",
                    "params":{"mode":"form","message":"?","requestedSchema":{"type":"object","properties":{"ok":{"type":"boolean"}}}}}}}""",
                )
            } else {
                json("""{"resultType":"complete","content":[]}""")
            }
        }
        val client = testClient(backgroundScope, ClientOptions(ClientCapabilities(elicitation = ElicitationCapability())), modern = true)
        client.setElicitationHandler { _, _ -> ElicitResult(ElicitAction.Accept, buildJsonObject { put("ok", true) }) }
        server.connect(client)
        client.callTool("ask")
        val (first, second) = server.requests.filter { it.method == "tools/call" }
        assertNotEquals(first.id, second.id)
        assertEquals("opaque", second.params!!["requestState"]!!.jsonPrimitive.content)
        assertEquals(
            json("""{"action":"accept","content":{"ok":true}}"""),
            second.params["inputResponses"]!!.jsonObject["q"],
        )
    }

    @Test
    fun rejectsMissingResultType() = runTest {
        val server = FakeServer(backgroundScope, """{"tools":{}}""").apply { supportModern() }
        server.on("tools/call") { json("""{"content":[]}""") }
        val client = server.connect(testClient(backgroundScope, modern = true))
        assertFailsWith<McpSdkException> { client.callTool("x") }
        assertEquals(1, server.count("tools/call"))
    }

    @Test
    fun cachesUntilNotified() = runTest {
        val server = FakeServer(backgroundScope, """{"resources":{"subscribe":true}}""").apply { supportModern() }
        server.on("resources/read") {
            json("""{"resultType":"complete","contents":[{"uri":"a:b","text":"x"}],"ttlMs":60000,"cacheScope":"private"}""")
        }
        val client = server.connect(testClient(backgroundScope, modern = true))
        repeat(2) { client.readResource("a:b") }
        assertEquals(1, server.count("resources/read"))
        client.readResource("a:b", cacheMode = CacheMode.Refresh)
        assertEquals(2, server.count("resources/read"))
        val seen = CompletableDeferred<Unit>()
        client.setNotificationHandler("notifications/resources/updated") { seen.complete(Unit) }
        server.notify("notifications/resources/updated", """{"uri":"a:b"}""")
        seen.await()
        client.readResource("a:b")
        assertEquals(3, server.count("resources/read"))
    }

    @Test
    fun listensUntilServerEnds() = runTest {
        val server = FakeServer(backgroundScope, """{"tools":{"listChanged":true}}""").apply { supportModern() }
        val finish = CompletableDeferred<Unit>()
        server.on("subscriptions/listen") { request ->
            val meta = """"_meta":{"${McpProtocol.META_SUBSCRIPTION_ID}":${request.id.json}}"""
            server.notify("notifications/subscriptions/acknowledged", """{"notifications":{"toolsListChanged":true},$meta}""")
            server.notify("notifications/tools/list_changed", "{$meta}")
            finish.await()
            json("""{"resultType":"complete"}""")
        }
        val client = server.connect(testClient(backgroundScope, modern = true))
        val changed = CompletableDeferred<Unit>()
        client.setNotificationHandler("notifications/tools/list_changed") { changed.complete(Unit) }
        val subscription = client.listen(SubscriptionFilter(toolsListChanged = true, promptsListChanged = true))
        assertEquals(SubscriptionFilter(toolsListChanged = true), subscription.honoredFilter)
        changed.await()
        finish.complete(Unit)
        assertEquals(SubscriptionEnd.Graceful, subscription.closed.await())
    }

    @Test
    fun runsToolAsTask() = runTest {
        fun task(status: String, extra: String = "") =
            """"taskId":"t1","status":"$status","createdAt":"2026-01-01T00:00:00Z","lastUpdatedAt":"2026-01-01T00:00:00Z","ttlMs":null,"pollIntervalMs":500$extra"""

        val server = FakeServer(backgroundScope, """{"tools":{},"extensions":{"${TasksExtension.ID}":{}}}""").apply { supportModern() }
        server.on("tools/call") { json("""{"resultType":"task",${task("working")}}""") }
        server.on("tasks/get") {
            val done = server.count("tasks/get") >= 3
            val body = if (done) task("completed", ""","result":{"content":[{"type":"text","text":"done"}]}""") else task("working")
            json("""{"resultType":"complete",$body}""")
        }
        server.on("tasks/update") { json("""{"resultType":"complete"}""") }
        val tasks = TasksExtension()
        val client = server.connect(testClient(backgroundScope, ClientOptions(extensions = listOf(tasks)), modern = true))
        val started = assertIs<CallToolOutcome.Started>(tasks.callTool("build"))
        val seen = mutableListOf<TaskStatus>()
        val finished = tasks.waitFor(started.task.taskId) { seen += it.status }
        assertEquals(listOf(TaskStatus.Working, TaskStatus.Working, TaskStatus.Completed), seen)
        assertEquals(1, finished.toolResult()!!.content.size)
        tasks.update("t1", mapOf("q" to json("""{"action":"accept"}""")))
        assertEquals("accept", server.last("tasks/update").params!!["inputResponses"]!!.jsonObject["q"]!!.jsonObject["action"]!!.jsonPrimitive.content)
        // 普通 callTool 没有声明能处理任务，应报错而不是返回残缺结果
        assertEquals(SdkErrorCode.UnsupportedResultType, assertFailsWith<McpSdkException> { client.callTool("build") }.code)
    }

}
