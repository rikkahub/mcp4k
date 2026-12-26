package mcp4k.transport

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.future.await
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonElement
import mcp4k.types.JsonRpcMessage
import mcp4k.types.McpException
import mcp4k.types.McpSdkException
import mcp4k.types.SdkErrorCode
import mcp4k.util.McpJson
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.time.Duration.Companion.seconds

/** 子进程标准错误输出的去向。 */
sealed interface StdioStderr {
    /** 直接输出到当前进程的标准错误。 */
    data object Inherit : StdioStderr
    data object Discard : StdioStderr

    /** 逐行回调，在专用线程上执行。 */
    class Lines(val onLine: (String) -> Unit) : StdioStderr
}

data class StdioServerParameters(
    val command: String,
    val args: List<String> = emptyList(),
    /** 追加的环境变量。出于安全考虑，默认只继承 PATH、HOME 等少数变量。 */
    val env: Map<String, String> = emptyMap(),
    val workingDirectory: Path? = null,
    val stderr: StdioStderr = StdioStderr.Inherit,
    /** 单条消息的字节上限，超出时关闭连接。 */
    val maxMessageSize: Int = 10 * 1024 * 1024,
)

/** 启动本地 MCP 服务器子进程，并通过标准输入输出通信。 */
class StdioClientTransport(private val parameters: StdioServerParameters) : Transport {
    private class Outgoing(val bytes: ByteArray, val written: CompletableDeferred<Unit>)

    private val started = AtomicBoolean(false)
    private val outgoing = Channel<Outgoing>(Channel.UNLIMITED)

    @Volatile
    private var process: Process? = null

    override val kind: TransportKind get() = TransportKind.Stdio

    /** 子进程的 pid；未运行时为 null。 */
    val pid: Long? get() = process?.takeIf { it.isAlive }?.pid()

    override fun createProbeSibling(): Transport = StdioClientTransport(parameters.copy(stderr = StdioStderr.Discard))

    override suspend fun start(listener: TransportListener) {
        check(started.compareAndSet(false, true)) { "Transport already started; create a new one for each connection" }
        val process = withContext(Dispatchers.IO) { launchProcess() }
        this.process = process
        (parameters.stderr as? StdioStderr.Lines)?.let { sink ->
            thread(isDaemon = true, name = "mcp4k-stdio-stderr") {
                try {
                    process.errorStream.bufferedReader().forEachLine(sink.onLine)
                } catch (_: IOException) {
                    // 进程退出时流被关闭
                }
            }
        }
        thread(isDaemon = true, name = "mcp4k-stdio-writer") { writeLoop(process, listener) }
        thread(isDaemon = true, name = "mcp4k-stdio-reader") {
            try {
                readLoop(process.inputStream, listener)
            } catch (e: IOException) {
                if (process.isAlive) listener.onError(e)
            } finally {
                // stdout 关闭后不可能再收到应答，不论进程是否仍在运行
                shutDownWriter()
                listener.onClose()
                process.destroy()
            }
        }
    }

    private fun launchProcess(): Process {
        val builder = ProcessBuilder(listOf(resolveCommand(parameters.command)) + parameters.args)
        builder.environment().apply {
            val inherited = inheritedVariables.mapNotNull { name ->
                // 以 "()" 开头的是 shell 函数，存在注入风险
                System.getenv(name)?.takeUnless { it.startsWith("()") }?.let { name to it }
            }
            clear()
            putAll(inherited)
            putAll(parameters.env)
        }
        parameters.workingDirectory?.let { builder.directory(it.toFile()) }
        when (parameters.stderr) {
            StdioStderr.Inherit -> builder.redirectError(ProcessBuilder.Redirect.INHERIT)
            StdioStderr.Discard -> builder.redirectError(ProcessBuilder.Redirect.DISCARD)
            is StdioStderr.Lines -> Unit
        }
        return builder.start()
    }

    private fun writeLoop(process: Process, listener: TransportListener) = runBlocking {
        val stdin = process.outputStream
        for (item in outgoing) {
            try {
                stdin.write(item.bytes)
                stdin.flush()
                item.written.complete(Unit)
            } catch (e: IOException) {
                val error = McpSdkException(SdkErrorCode.SendFailed, "Failed to write to the server process: ${e.message}", cause = e)
                if (!item.written.completeExceptionally(error)) listener.onError(error)
            }
        }
        try {
            stdin.close()
        } catch (_: IOException) {
            // 进程已退出
        }
    }

    private fun readLoop(stdout: InputStream, listener: TransportListener) {
        val line = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            val count = stdout.read(buffer)
            if (count < 0) return
            var from = 0
            for (i in 0 until count) {
                if (buffer[i] != '\n'.code.toByte()) continue
                line.write(buffer, from, i - from)
                from = i + 1
                handleLine(line.toString(Charsets.UTF_8), listener)
                line.reset()
            }
            line.write(buffer, from, count - from)
            if (line.size() > parameters.maxMessageSize) {
                listener.onError(McpException("Server message exceeded the maximum size of ${parameters.maxMessageSize} bytes"))
                return
            }
        }
    }

    private fun handleLine(line: String, listener: TransportListener) {
        if (line.isBlank()) return
        val json: JsonElement = try {
            McpJson.parseToJsonElement(line)
        } catch (_: SerializationException) {
            return // 有些服务器会把日志误写到 stdout
        }
        val message = try {
            JsonRpcMessage.parse(json)
        } catch (e: SerializationException) {
            listener.onError(McpException("Ignoring malformed message from the server process: ${e.message}", e))
            return
        }
        listener.onMessage(message)
    }

    override suspend fun send(message: JsonRpcMessage, options: TransportSendOptions) {
        val written = CompletableDeferred<Unit>()
        val bytes = (message.toJson().toString() + "\n").encodeToByteArray()
        if (process == null || outgoing.trySend(Outgoing(bytes, written)).isFailure) {
            throw McpSdkException(SdkErrorCode.NotConnected, "Not connected")
        }
        // 写入在独立线程进行：服务器不读 stdin 时，调用方仍可以超时或取消
        written.await()
    }

    /** 拒绝新消息；已排队的写完后关闭 stdin。 */
    private fun shutDownWriter() {
        outgoing.close()
        if (process?.isAlive == false) {
            while (true) {
                val item = outgoing.tryReceive().getOrNull() ?: break
                item.written.completeExceptionally(McpSdkException(SdkErrorCode.ConnectionClosed, "Connection closed"))
            }
        }
    }

    /** 先关闭 stdin 等待服务器自行退出，超时后依次发送终止与强制终止信号。 */
    override suspend fun close() {
        val process = process ?: return
        shutDownWriter()
        val exit = process.onExit()
        if (withTimeoutOrNull(GRACE) { exit.await() } != null) return
        process.destroy()
        if (withTimeoutOrNull(GRACE) { exit.await() } != null) return
        process.destroyForcibly()
    }

    private companion object {
        val GRACE = 2.seconds
        val isWindows = System.getProperty("os.name").startsWith("Windows", ignoreCase = true)
        val inheritedVariables = if (isWindows) {
            listOf(
                "APPDATA", "COMSPEC", "HOMEDRIVE", "HOMEPATH", "LOCALAPPDATA", "PATH", "PATHEXT", "PROCESSOR_ARCHITECTURE",
                "PROGRAMDATA", "PROGRAMFILES", "PROGRAMFILES(X86)", "PROGRAMW6432", "SYSTEMDRIVE", "SYSTEMROOT", "TEMP",
                "USERNAME", "USERPROFILE", "WINDIR",
            )
        } else {
            listOf("HOME", "LOGNAME", "PATH", "SHELL", "TERM", "USER")
        }

        /** Windows 上 npx 等命令实际是 .cmd 脚本，需要按 PATHEXT 查找。 */
        fun resolveCommand(command: String): String {
            if (!isWindows || File(command).extension.isNotEmpty() || File(command).isAbsolute) return command
            val extensions = (System.getenv("PATHEXT") ?: ".COM;.EXE;.BAT;.CMD").split(';')
            return System.getenv("PATH").orEmpty().split(File.pathSeparatorChar).firstNotNullOfOrNull { directory ->
                extensions.map { File(directory, command + it) }.firstOrNull(File::isFile)
            }?.path ?: command
        }
    }
}
