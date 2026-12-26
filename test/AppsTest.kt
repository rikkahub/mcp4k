@file:OptIn(ExperimentalCoroutinesApi::class)

package mcp4k

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import mcp4k.client.ClientOptions
import mcp4k.ext.AppBridge
import mcp4k.ext.AppContainerDimensions
import mcp4k.ext.AppDisplayMode
import mcp4k.ext.AppHost
import mcp4k.ext.AppHostCapabilities
import mcp4k.ext.AppHostContext
import mcp4k.ext.AppMessageTransport
import mcp4k.ext.AppPermission
import mcp4k.ext.AppTheme
import mcp4k.ext.AppsExtension
import mcp4k.ext.isVisibleToApp
import mcp4k.ext.isVisibleToModel
import mcp4k.ext.uiResourceUri
import mcp4k.types.CallToolResult
import mcp4k.types.ContentBlock
import mcp4k.types.Implementation
import mcp4k.types.McpProtocolException
import mcp4k.types.McpSdkException
import mcp4k.types.ProtocolErrorCode
import mcp4k.types.SdkErrorCode
import mcp4k.types.TextContent
import mcp4k.types.Tool
import kotlin.io.encoding.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AppsTest {
    private fun tool(meta: String?) = Tool("t", JsonObject(emptyMap()), meta = meta?.let(::json))

    private suspend fun TestScope.start(vararg tools: String): Pair<FakeServer, AppsExtension> {
        val server = FakeServer(backgroundScope, """{"tools":{},"resources":{}}""").apply { supportLegacy() }
        server.on("tools/list") { json("""{"tools":[${tools.joinToString()}]}""") }
        server.on("tools/call") { json("""{"content":[{"type":"text","text":"ok"}]}""") }
        server.on("resources/list") { json("""{"resources":[]}""") }
        val apps = AppsExtension()
        server.connect(testClient(backgroundScope, ClientOptions(extensions = listOf(apps))))
        return server to apps
    }

    private fun FakeServer.resource(content: String) = on("resources/read") { json("""{"contents":[$content]}""") }

    @Test
    fun readsToolMetadata() {
        val plain = tool(null)
        assertNull(plain.uiResourceUri)
        assertTrue(plain.isVisibleToModel && plain.isVisibleToApp)

        assertEquals("ui://a", tool("""{"ui":{"resourceUri":"ui://a"}}""").uiResourceUri)
        assertEquals("ui://b", tool("""{"ui/resourceUri":"ui://b"}""").uiResourceUri)
        assertNull(tool("""{"ui":{"resourceUri":"https://a"}}""").uiResourceUri)

        val appOnly = tool("""{"ui":{"visibility":["app"]}}""")
        assertTrue(!appOnly.isVisibleToModel && appOnly.isVisibleToApp)
        val modelOnly = tool("""{"ui":{"visibility":["model"]}}""")
        assertTrue(modelOnly.isVisibleToModel && !modelOnly.isVisibleToApp)
    }

    @Test
    fun declaresSupportAndReadsResource() = runTest {
        val (server, apps) = start()
        assertEquals(
            json("""{"${AppsExtension.ID}":{"mimeTypes":["text/html;profile=mcp-app"]}}"""),
            server.last("initialize").params!!["capabilities"]!!.jsonObject["extensions"],
        )

        server.resource(
            """{"uri":"ui://a","mimeType":"text/html;profile=mcp-app","text":"<p>",
               "_meta":{"ui":{"csp":{"connectDomains":["https://api.a.com","https://b.com; script-src *","*"],"resourceDomains":["https://*.cdn.com"]},
               "permissions":{"camera":{}},"prefersBorder":true}}}""",
        )
        val resource = apps.read("ui://a")
        assertEquals("<p>", resource.html)
        assertEquals(listOf("https://api.a.com"), resource.csp?.connectDomains)
        assertEquals(setOf(AppPermission.Camera), resource.permissions)
        assertEquals(true, resource.prefersBorder)
        val policy = resource.contentSecurityPolicy.split("; ")
        assertTrue("connect-src https://api.a.com" in policy)
        assertTrue("script-src 'self' 'unsafe-inline' https://*.cdn.com" in policy)
        assertTrue("frame-src 'none'" in policy)
        assertEquals(0, server.count("resources/list"))
    }

    @Test
    fun fallsBackToListedMetadata() = runTest {
        val (server, apps) = start()
        server.resource("""{"uri":"ui://a","mimeType":"text/html; profile=\"mcp-app\"","blob":"${Base64.encode("页面".encodeToByteArray())}"}""")
        val bare = apps.read("ui://a")
        assertEquals("页面", bare.html)
        assertNull(bare.csp)
        assertTrue("connect-src 'none'" in bare.contentSecurityPolicy)

        server.on("resources/list") {
            json("""{"resources":[{"uri":"ui://a","name":"a","_meta":{"ui":{"csp":{"connectDomains":["https://a.com"]}}}}]}""")
        }
        assertEquals(listOf("https://a.com"), apps.read("ui://a").csp?.connectDomains)
    }

    @Test
    fun rejectsOtherContentTypes() = runTest {
        val (server, apps) = start()
        server.resource("""{"uri":"ui://a","mimeType":"text/html","text":"<p>"}""")
        assertEquals(SdkErrorCode.InvalidResult, assertFailsWith<McpSdkException> { apps.read("ui://a") }.code)
        assertFailsWith<IllegalArgumentException> { apps.read("https://a.com") }
    }

    @Test
    fun appsOnlyCallToolsOpenToThem() = runTest {
        val (server, apps) = start(
            """{"name":"open","inputSchema":{}}""",
            """{"name":"hidden","inputSchema":{},"_meta":{"ui":{"visibility":["model"]}}}""",
        )
        assertEquals("ok", (apps.callTool("open").content.single() as TextContent).text)
        assertFailsWith<McpProtocolException> { apps.callTool("hidden") }
        assertFailsWith<McpProtocolException> { apps.callTool("missing") }
        assertEquals(1, server.count("tools/call"))
    }

    private fun modernTools(visibility: String, ttlMs: Int) = json(
        """{"resultType":"complete","ttlMs":$ttlMs,"cacheScope":"private","tools":[{"name":"t",
           "inputSchema":{"type":"object","properties":{"a":{"type":"string","x-mcp-header":"A"}}},
           "_meta":{"ui":{"visibility":["$visibility"]}}}]}""",
    )

    private suspend fun TestScope.startModern(): Pair<FakeServer, AppsExtension> {
        val server = FakeServer(backgroundScope, """{"tools":{}}""").apply { supportModern() }
        val apps = AppsExtension()
        val client = server.connect(testClient(backgroundScope, ClientOptions(extensions = listOf(apps)), modern = true))
        server.on("tools/list") { modernTools("app", ttlMs = 0) }
        server.on("tools/call") { json("""{"resultType":"complete","content":[]}""") }
        client.listTools()
        return server to apps
    }

    @Test
    fun checksVisibilityAgainstFreshTools() = runTest {
        val (server, apps) = startModern()
        server.on("tools/list") { modernTools("model", ttlMs = 60_000) }
        assertFailsWith<McpProtocolException> { apps.callTool("t") }
        assertEquals(0, server.count("tools/call"))

        // 有效期内不重复获取
        assertFailsWith<McpProtocolException> { apps.callTool("t") }
        assertEquals(2, server.count("tools/list"))
    }

    @Test
    fun checksVisibilityAgainBeforeRetrying() = runTest {
        for (after in listOf("app", "model")) {
            val (server, apps) = startModern()
            server.on("tools/list") { modernTools("app", ttlMs = 60_000) }
            server.on("tools/call") {
                if (server.count("tools/call") > 1) return@on json("""{"resultType":"complete","content":[]}""")
                server.on("tools/list") { modernTools(after, ttlMs = 60_000) }
                throw McpProtocolException(ProtocolErrorCode.HEADER_MISMATCH, "mismatch")
            }
            val outcome = runCatching { apps.callTool("t", json("""{"a":"x"}""")) }
            assertEquals(after == "app", outcome.isSuccess)
            assertEquals(if (after == "app") 2 else 1, server.count("tools/call"))
        }
    }

    // ---- 与界面通信 ----

    /** 只收发 JSON 文本的界面。 */
    private class View(private val scope: TestScope, host: AppHost, capabilities: AppHostCapabilities, context: AppHostContext) {
        val received = mutableListOf<JsonObject>()
        val errors = mutableListOf<Throwable>()
        private val transport = AppMessageTransport { received += json(it) }
        val bridge = AppBridge(host, Implementation("app", "1"), capabilities, context, scope.backgroundScope.coroutineContext)
            .also { it.onError = errors::add }

        suspend fun connect() = bridge.connect(transport)
        fun send(text: String) = transport.receive(text)
        fun methods() = received.map { it["method"]?.toString()?.trim('"') }

        fun handshake(capabilities: String = "{}") {
            send(
                """{"jsonrpc":"2.0","id":1,"method":"ui/initialize",
                   "params":{"protocolVersion":"2026-01-26","appInfo":{"name":"view","version":"2"},"appCapabilities":$capabilities}}""",
            )
            scope.runCurrent()
            confirm()
        }

        fun confirm() = send("""{"jsonrpc":"2.0","method":"ui/notifications/initialized","params":{}}""")
    }

    private suspend fun TestScope.view(
        host: AppHost = object : AppHost {},
        capabilities: AppHostCapabilities = AppHostCapabilities(),
        context: AppHostContext = AppHostContext(),
    ) = View(this, host, capabilities, context).also { it.connect() }

    @Test
    fun handshakeThenInputThenResult() = runTest {
        val view = view(
            capabilities = AppHostCapabilities(serverTools = true, permissions = setOf(AppPermission.Camera)),
            context = AppHostContext(theme = AppTheme.Dark, containerDimensions = AppContainerDimensions(width = 320.0)),
        )
        // 结果先准备好，也要等握手和参数
        val result = launch { view.bridge.sendToolResult(CallToolResult(listOf(TextContent("done")), structuredContent = json("""{"n":1}"""))) }
        val input = launch { view.bridge.sendToolInput(json("""{"q":"x"}""")) }
        runCurrent()
        assertTrue(view.received.isEmpty())

        view.handshake()
        runCurrent()
        result.join()
        input.join()
        assertEquals("view", view.bridge.appInfo?.name)
        assertEquals(
            json(
                """{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":"2026-01-26","hostInfo":{"name":"app","version":"1"},
                   "hostCapabilities":{"serverTools":{},"sandbox":{"permissions":{"camera":{}}}},
                   "hostContext":{"theme":"dark","containerDimensions":{"width":320.0}}}}""",
            ),
            view.received.first(),
        )
        assertEquals(listOf("ui/notifications/tool-input", "ui/notifications/tool-result"), view.methods().drop(1))
        assertEquals(json("""{"arguments":{"q":"x"}}"""), view.received[1]["params"])
        assertEquals(json("""{"content":[{"type":"text","text":"done"}],"structuredContent":{"n":1}}"""), view.received[2]["params"])

        view.bridge.sendToolInputPartial(json("{}"))
        assertEquals(3, view.received.size)
    }

    @Test
    fun servesRequests() = runTest {
        val messages = mutableListOf<ContentBlock>()
        val sizes = mutableListOf<Pair<Double?, Double?>>()
        val view = view(object : AppHost {
            override suspend fun callTool(name: String, arguments: JsonObject?) = CallToolResult(listOf(TextContent("$name $arguments")))
            override suspend fun openLink(url: String) = throw McpProtocolException(-32000, "denied")
            override suspend fun sendMessage(content: List<ContentBlock>) {
                messages += content
            }
            override suspend fun onSizeChanged(width: Double?, height: Double?) {
                sizes += width to height
            }
        })
        view.handshake()
        runCurrent()
        view.received.clear()

        view.send("""{"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"t","arguments":{"a":1}}}""")
        view.send("""{"jsonrpc":"2.0","id":3,"method":"ui/open-link","params":{"url":"https://a.com"}}""")
        view.send("""{"jsonrpc":"2.0","id":4,"method":"ui/message","params":{"role":"user","content":[{"type":"text","text":"a"}]}}""")
        view.send("""{"jsonrpc":"2.0","id":5,"method":"ui/message","params":{"role":"user","content":{"type":"text","text":"b"}}}""")
        view.send("""{"jsonrpc":"2.0","id":6,"method":"resources/read","params":{"uri":"ui://a"}}""")
        view.send("""{"jsonrpc":"2.0","id":7,"method":"tools/call","params":{}}""")
        view.send("""{"jsonrpc":"2.0","id":8,"method":"ping"}""")
        view.send("""{"jsonrpc":"2.0","method":"ui/notifications/size-changed","params":{"height":120.5}}""")
        view.send("not json")
        runCurrent()

        val replies = view.received.associateBy { it["id"].toString() }
        fun code(id: Int) = replies.getValue("$id")["error"]!!.jsonObject["code"].toString().toInt()
        assertEquals(json("""{"content":[{"type":"text","text":"t {\"a\":1}"}]}"""), replies.getValue("2")["result"])
        assertEquals(-32000, code(3))
        assertEquals(listOf("a", "b"), messages.map { (it as TextContent).text })
        assertEquals(-32601, code(6))
        assertEquals(-32602, code(7))
        assertEquals(json("{}"), replies.getValue("8")["result"])
        assertEquals(listOf<Pair<Double?, Double?>>(null to 120.5), sizes)
        assertEquals(1, view.errors.size)
    }

    @Test
    fun cancelsToolCallWhenAppGivesUp() = runTest {
        var cancelled = false
        val view = view(object : AppHost {
            override suspend fun callTool(name: String, arguments: JsonObject?): CallToolResult = try {
                awaitCancellation()
            } finally {
                cancelled = true
            }
        })
        view.handshake()
        view.send("""{"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"t"}}""")
        runCurrent()
        assertFalse(cancelled)
        view.send("""{"jsonrpc":"2.0","method":"notifications/cancelled","params":{"requestId":2}}""")
        runCurrent()
        assertTrue(cancelled)
    }

    @Test
    fun switchesOnlyToSupportedDisplayModes() = runTest {
        val asked = mutableListOf<AppDisplayMode>()
        val view = view(
            object : AppHost {
                override suspend fun requestDisplayMode(mode: AppDisplayMode) = mode.also { asked += it }
            },
            context = AppHostContext(availableDisplayModes = listOf(AppDisplayMode.Inline, AppDisplayMode.Fullscreen, AppDisplayMode.Pip)),
        )
        view.handshake("""{"availableDisplayModes":["inline","fullscreen"]}""")
        for ((id, mode) in listOf(2 to "fullscreen", 3 to "pip", 4 to "unknown")) {
            view.send("""{"jsonrpc":"2.0","id":$id,"method":"ui/request-display-mode","params":{"mode":"$mode"}}""")
        }
        runCurrent()
        assertEquals(listOf(AppDisplayMode.Fullscreen), asked)
        val modes = view.received.filter { it["id"].toString() != "1" }.associate { it["id"].toString() to it["result"] }
        assertEquals(json("""{"mode":"fullscreen"}"""), modes["2"])
        assertEquals(json("""{"mode":"inline"}"""), modes["3"])
        assertEquals(json("""{"mode":"inline"}"""), modes["4"])
    }

    @Test
    fun notifiesOnlyChangedContext() = runTest {
        val view = view(context = AppHostContext(theme = AppTheme.Light, locale = "zh-CN"))
        view.bridge.updateHostContext(AppHostContext(theme = AppTheme.Dark, locale = "zh-CN"))
        assertTrue(view.received.isEmpty())
        view.handshake()
        runCurrent()
        assertEquals(json("""{"theme":"dark","locale":"zh-CN"}"""), view.received.single()["result"]!!.jsonObject["hostContext"])

        view.bridge.updateHostContext(AppHostContext(theme = AppTheme.Light, locale = "zh-CN"))
        view.bridge.updateHostContext(AppHostContext(theme = AppTheme.Light, locale = "zh-CN"))
        assertEquals(2, view.received.size)
        assertEquals(json("""{"theme":"light"}"""), view.received.last()["params"])
    }

    @Test
    fun announcesContextChangedDuringHandshake() = runTest {
        val view = view(context = AppHostContext(theme = AppTheme.Light, locale = "zh-CN"))
        view.send("""{"jsonrpc":"2.0","id":1,"method":"ui/initialize","params":{}}""")
        runCurrent()
        view.bridge.updateHostContext(AppHostContext(theme = AppTheme.Dark, locale = "zh-CN"))
        assertEquals(1, view.received.size)

        view.confirm()
        runCurrent()
        assertEquals("ui/notifications/host-context-changed", view.methods().last())
        assertEquals(json("""{"theme":"dark"}"""), view.received.last()["params"])
        view.bridge.updateHostContext(AppHostContext(theme = AppTheme.Dark, locale = "zh-CN"))
        assertEquals(2, view.received.size)
    }

    @Test
    fun ignoresConfirmationBeforeInitialize() = runTest {
        val view = view()
        val input = launch { view.bridge.sendToolInput(json("{}")) }
        view.confirm()
        runCurrent()
        assertTrue(view.received.isEmpty())
        assertEquals(1, view.errors.size)

        view.handshake()
        runCurrent()
        input.join()
        assertEquals(listOf(null, "ui/notifications/tool-input"), view.methods())
    }

    @Test
    fun teardownClosesEvenWithoutReply() = runTest {
        val view = view()
        view.handshake()
        runCurrent()
        view.bridge.teardown()
        assertEquals("ui/resource-teardown", view.methods()[1])
        assertEquals(1000, currentTime)
        assertFailsWith<McpSdkException> { view.bridge.sendToolInput(json("{}")) }

        val unready = view()
        val waiting = async { runCatching { unready.bridge.awaitInitialized() } }
        runCurrent()
        unready.bridge.teardown()
        assertEquals(SdkErrorCode.ConnectionClosed, (waiting.await().exceptionOrNull() as McpSdkException).code)
        assertTrue(unready.received.isEmpty())
    }
}
