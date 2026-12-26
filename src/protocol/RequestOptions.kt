package mcp4k.protocol

import kotlinx.serialization.json.JsonObject
import mcp4k.types.JsonRpcRequest
import mcp4k.types.Progress
import mcp4k.types.RequestId
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** 单次请求的选项。需要中途放弃时直接取消所在协程，SDK 会通知服务器。 */
data class RequestOptions(
    val timeout: Duration = DEFAULT_TIMEOUT,
    /** 收到进度通知时重新计时。 */
    val resetTimeoutOnProgress: Boolean = false,
    /** 总时长上限，不受进度通知影响。 */
    val maxTotalTimeout: Duration? = null,
    /** 设置后会向服务器请求进度通知。 */
    val onProgress: ((Progress) -> Unit)? = null,
    /** 附加 HTTP 头，仅 HTTP 传输有效。 */
    val headers: Map<String, String> = emptyMap(),
    /** 用于恢复之前中断的请求流。 */
    val resumptionToken: String? = null,
    val onResumptionToken: ((String) -> Unit)? = null,
    /** 合并进请求 `_meta` 的附加字段。 */
    val meta: JsonObject? = null,
    internal val relatedRequestId: RequestId? = null,
) {
    companion object {
        val DEFAULT_TIMEOUT: Duration = 60.seconds
        val Default: RequestOptions = RequestOptions()
    }
}

/**
 * 处理服务器发来的请求时的上下文。
 *
 * 服务器取消请求时，处理器所在的协程会被取消。
 */
class RequestContext internal constructor(
    val requestId: RequestId,
    val method: String,
    val meta: JsonObject?,
    val sessionId: String?,
    private val sendNotification: suspend (String, JsonObject?) -> Unit,
    private val sendRequest: suspend (String, JsonObject?, RequestOptions) -> JsonObject,
) {
    /** 发送与当前请求关联的通知。处理 2026-07-28 的内嵌请求时不可用。 */
    suspend fun notify(method: String, params: JsonObject? = null): Unit = sendNotification(method, params)

    /** 发送与当前请求关联的请求。处理 2026-07-28 的内嵌请求时不可用。 */
    suspend fun request(
        method: String,
        params: JsonObject? = null,
        options: RequestOptions = RequestOptions.Default,
    ): JsonObject = sendRequest(method, params, options)
}

typealias RequestHandler = suspend (request: JsonRpcRequest, context: RequestContext) -> JsonObject

/** 包裹客户端发出的请求；可改写参数、改写结果、重试或直接短路。 */
fun interface OutgoingMiddleware {
    suspend fun intercept(
        params: JsonObject?,
        options: RequestOptions,
        next: suspend (JsonObject?, RequestOptions) -> JsonObject,
    ): JsonObject
}

/** 包裹对服务器请求的处理。 */
fun interface IncomingMiddleware {
    suspend fun intercept(request: JsonRpcRequest, context: RequestContext, next: RequestHandler): JsonObject
}

/** 移除已注册的中间件、处理器等。 */
fun interface Registration {
    fun remove()
}
