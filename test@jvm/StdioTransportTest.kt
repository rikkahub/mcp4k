package mcp4k

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mcp4k.client.Client
import mcp4k.client.ClientOptions
import mcp4k.client.VersionNegotiationMode
import mcp4k.client.VersionNegotiationOptions
import mcp4k.transport.StdioClientTransport
import mcp4k.transport.StdioServerParameters
import mcp4k.transport.StdioStderr
import mcp4k.types.Implementation
import mcp4k.types.McpException
import mcp4k.types.ProtocolEra
import mcp4k.types.TextContent
import java.io.IOException
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** 作为真实子进程启动的最小 MCP 服务器。 */
object StdioServerMain {
    @JvmStatic
    fun main(args: Array<String>) {
        System.err.println("started")
        println("this line is not JSON")
        for (line in generateSequence(::readlnOrNull)) {
            val message = json(line)
            val id = message["id"] ?: continue
            when (message["method"].toString().trim('"')) {
                "initialize" -> reply(id, """{"protocolVersion":"2025-11-25","capabilities":{"tools":{}},"serverInfo":{"name":"s","version":"1"}}""")
                "tools/call" -> when (args.firstOrNull()) {
                    "huge" -> println("x".repeat(200_000))
                    "crash" -> Runtime.getRuntime().halt(3)
                    else -> reply(id, """{"content":[{"type":"text","text":"${System.getenv("GIVEN")},${System.getenv("MCP4K_SECRET")}"}]}""")
                }
                // 模拟收到 initialize 之前的请求就退出的服务器
                else -> Runtime.getRuntime().halt(1)
            }
        }
    }

    private fun reply(id: Any, result: String) = println("""{"jsonrpc":"2.0","id":$id,"result":$result}""")
}

class StdioTransportTest {
    private val java = ProcessHandle.current().info().command().get()

    private fun parameters(mode: String = "", stderr: StdioStderr = StdioStderr.Discard, max: Int = 1 shl 20) = StdioServerParameters(
        java,
        listOf("-XX:TieredStopAtLevel=1", "-cp", System.getProperty("java.class.path"), "mcp4k.StdioServerMain", mode),
        env = mapOf("GIVEN" to "given"),
        stderr = stderr,
        maxMessageSize = max,
    )

    private fun test(block: suspend () -> Unit) = runBlocking { withTimeout(20.seconds) { block() } }

    @Test
    fun talksToChildProcess() = test {
        val stderr = ConcurrentLinkedQueue<String>()
        val transport = StdioClientTransport(parameters(stderr = StdioStderr.Lines { stderr += it }))
        val client = Client(Implementation("test", "1"))
        val closed = CompletableDeferred<Unit>()
        client.onClose = { closed.complete(Unit) }
        client.connect(transport)
        val process = ProcessHandle.of(transport.pid!!).get()
        // 只继承白名单内的变量，未声明的变量不应泄露给子进程
        assertEquals("given,null", (client.callTool("env").content.single() as TextContent).text)
        assertTrue("started" in stderr)
        client.close()
        closed.await()
        assertFalse(process.isAlive)
        assertNull(transport.pid)
    }

    @Test
    fun probesInSeparateProcess() = test {
        val options = ClientOptions(versionNegotiation = VersionNegotiationOptions(VersionNegotiationMode.Auto))
        val client = Client(Implementation("test", "1"), options)
        client.connect(StdioClientTransport(parameters()))
        assertEquals(ProtocolEra.Legacy, client.protocolEra)
        client.close()
    }

    @Test
    fun crashFailsPendingCall() = test {
        val client = Client(Implementation("test", "1"))
        client.connect(StdioClientTransport(parameters("crash")))
        assertFailsWith<McpException> { client.callTool("x") }
        assertNull(client.transport)
    }

    @Test
    fun oversizedMessageClosesConnection() = test {
        val client = Client(Implementation("test", "1"))
        client.connect(StdioClientTransport(parameters("huge", max = 100_000)))
        assertFailsWith<McpException> { client.callTool("x") }
    }

    @Test
    fun missingCommandFails() = test {
        assertFailsWith<IOException> { Client(Implementation("test", "1")).connect(StdioClientTransport(StdioServerParameters("no-such-mcp-server"))) }
    }
}
