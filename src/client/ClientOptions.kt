package mcp4k.client

import mcp4k.protocol.InputRequiredOptions
import mcp4k.protocol.McpInstrumentation
import mcp4k.types.ClientCapabilities
import mcp4k.types.LoggingLevel
import mcp4k.types.McpProtocol
import mcp4k.types.Prompt
import mcp4k.types.Resource
import mcp4k.types.Tool
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/** SDK 自身的诊断日志；与服务器发来的日志通知无关。 */
fun interface McpLogger {
    fun log(level: LoggingLevel, message: String)
}

data class ListChangedHandler<T>(
    /** 收到变更通知后是否自动重新拉取列表。为 false 时回调的 items 为 null。 */
    val autoRefresh: Boolean = true,
    /** 合并该时间窗口内的多次通知。 */
    val debounce: Duration = 300.milliseconds,
    /** 拉取失败时 items 为 null 且 error 非空。 */
    val onChanged: suspend (items: List<T>?, error: Throwable?) -> Unit,
)

/** 列表变更回调。2026-07-28 连接会自动打开所需的订阅流。 */
data class ListChangedHandlers(
    val tools: ListChangedHandler<Tool>? = null,
    val prompts: ListChangedHandler<Prompt>? = null,
    val resources: ListChangedHandler<Resource>? = null,
)

data class ClientOptions(
    val capabilities: ClientCapabilities = ClientCapabilities(),
    val extensions: List<ClientExtension> = emptyList(),
    val versionNegotiation: VersionNegotiationOptions = VersionNegotiationOptions(),
    /** 支持的协议版本，按偏好排序。 */
    val supportedProtocolVersions: List<String> =
        McpProtocol.SUPPORTED_MODERN_VERSIONS + McpProtocol.SUPPORTED_LEGACY_VERSIONS,
    val inputRequired: InputRequiredOptions = InputRequiredOptions(),
    val listChanged: ListChangedHandlers? = null,
    /** 自动翻页的页数上限，0 表示不限。 */
    val listMaxPages: Int = 64,
    /** 响应缓存的存储；默认每个 Client 独立的内存存储。 */
    val responseCacheStore: ResponseCacheStore? = null,
    /** 多个用户共享同一存储时，用它隔离私有条目（例如填用户 id）。 */
    val cachePartition: String = "",
    /** 服务器未给出 `ttlMs` 时使用的缓存时长。 */
    val defaultCacheTtl: Duration = Duration.ZERO,
    /** 为 true 时，调用服务器未声明的能力会直接抛异常，而不是照常发送或返回空列表。 */
    val enforceStrictCapabilities: Boolean = false,
    /** 对这些无参通知，合并同一时刻的多次发送。 */
    val debouncedNotifications: Set<String> = emptySet(),
    val jsonSchemaCompiler: JsonSchemaCompiler = DefaultJsonSchemaCompiler,
    val instrumentation: McpInstrumentation? = null,
    val logger: McpLogger? = null,
    /** 后台协程的上下文，可用于指定调度器或父 Job。 */
    val coroutineContext: CoroutineContext = EmptyCoroutineContext,
)
