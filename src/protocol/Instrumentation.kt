package mcp4k.protocol

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import mcp4k.types.McpException
import mcp4k.types.RequestId
import mcp4k.util.objectOrNull
import mcp4k.util.plus

/** 一次收发操作。 */
class McpOperation internal constructor(
    val method: String,
    /** 通知没有 id。 */
    val id: RequestId?,
    val params: JsonObject?,
    val sessionId: String?,
    val protocolVersion: String?,
)

/** 一次操作对应的观测区间，通常包装一个 trace span。 */
interface McpOperationScope {
    /** 注入到出站消息 `_meta` 的链路上下文，键为 `traceparent`、`tracestate`、`baggage`。 */
    val traceContext: Map<String, String> get() = emptyMap()

    /** 操作结束；[error] 为 null 表示成功，取消时为 [CancellationException]。 */
    fun end(error: Throwable?)
}

/**
 * 链路追踪与指标的接入点。
 *
 * SDK 不依赖具体的观测库，可在这里桥接 OpenTelemetry 等实现。回调抛出的异常只会进入 `onError`，不影响协议流程。
 */
interface McpInstrumentation {
    fun send(operation: McpOperation): McpOperationScope? = null
    fun receive(operation: McpOperation): McpOperationScope? = null
}

internal class GuardedScope(private val scope: McpOperationScope, private val report: (Throwable) -> Unit) {
    fun end(error: Throwable?) = try {
        scope.end(error)
    } catch (e: Exception) {
        report(McpException("Instrumentation failed: ${e.message}", e))
    }

    fun traceContext(): Map<String, String> = try {
        scope.traceContext
    } catch (e: Exception) {
        report(McpException("Instrumentation failed: ${e.message}", e))
        emptyMap()
    }
}

internal inline fun McpInstrumentation.guarded(
    noinline report: (Throwable) -> Unit,
    start: McpInstrumentation.() -> McpOperationScope?,
): GuardedScope? = try {
    start()?.let { GuardedScope(it, report) }
} catch (e: Exception) {
    report(McpException("Instrumentation failed: ${e.message}", e))
    null
}

internal suspend inline fun <T> GuardedScope?.runGuarded(crossinline block: suspend () -> T): T {
    val result = try {
        block()
    } catch (e: Throwable) {
        this?.end(e)
        throw e
    }
    this?.end(null)
    return result
}

/** 调用方已写入的链路上下文优先。 */
internal fun GuardedScope?.injectTraceContext(params: JsonObject?): JsonObject? {
    val context = this?.traceContext().orEmpty()
    if (context.isEmpty()) return params
    val meta = params?.get("_meta").objectOrNull.orEmpty()
    return params + mapOf("_meta" to JsonObject(context.mapValues { JsonPrimitive(it.value) } + meta))
}
