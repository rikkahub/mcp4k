package mcp4k.protocol

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import mcp4k.types.JsonRpcRequest
import mcp4k.types.McpSdkException
import mcp4k.types.Progress
import mcp4k.types.RequestId
import mcp4k.types.SdkErrorCode
import mcp4k.util.objectOrNull
import mcp4k.util.plus
import mcp4k.util.stringOrNull
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeMark

/** 服务器要求补充输入后才能完成原请求（2026-07-28 起，SEP-2322）。 */
data class InputRequiredPayload(
    /** key → 内嵌请求（`method` + `params`）。重试时 `inputResponses` 使用相同的 key。 */
    val inputRequests: JsonObject,
    /** 不透明状态，重试时必须原样带回。 */
    val requestState: String? = null,
    val meta: JsonObject? = null,
) {
    /** 构造携带应答的重试参数。 */
    fun retryParams(original: JsonObject?, inputResponses: Map<String, JsonElement>): JsonObject? {
        if (inputResponses.isEmpty() && requestState == null) return original
        return original + buildMap {
            if (inputResponses.isNotEmpty()) put("inputResponses", JsonObject(inputResponses))
            requestState?.let { put("requestState", JsonPrimitive(it)) }
        }
    }
}

/** 手动处理多轮输入时的返回值。 */
sealed interface InputRequiredOutcome<out T> {
    data class Complete<T>(val value: T) : InputRequiredOutcome<T>
    data class InputRequired(val payload: InputRequiredPayload) : InputRequiredOutcome<Nothing>
}

data class InputRequiredOptions(
    /** 是否自动调用已注册的处理器完成内嵌请求并重试。 */
    val autoFulfill: Boolean = true,
    /** 单次调用最多允许的轮数。 */
    val maxRounds: Int = 10,
)

/** 只有 requestState、没有内嵌请求时，两次重试之间的间隔。 */
private val STATE_ONLY_PACING = 250.milliseconds

/** 反复完成内嵌请求并重试，直到服务器给出最终结果。 */
internal suspend fun runInputRequiredFlow(
    config: InputRequiredOptions,
    method: String,
    originalParams: JsonObject?,
    first: InputRequiredPayload,
    options: RequestOptions,
    startedAt: TimeMark,
    dispatch: suspend (key: String, request: JsonRpcRequest) -> JsonObject,
    retry: suspend (JsonObject?, RequestOptions) -> DecodedResult,
): JsonObject {
    var payload = first
    for (round in 1..config.maxRounds) {
        options.onProgress?.invoke(
            Progress(round.toDouble(), message = "Fulfilling input required by '$method' (round $round)"),
        )
        val requests = payload.inputRequests
        val responses: Map<String, JsonElement> = if (requests.isEmpty()) {
            delay(STATE_ONLY_PACING)
            emptyMap()
        } else {
            // 任一失败会取消同轮的其他处理器
            coroutineScope {
                requests.map { (key, entry) -> async { key to dispatch(key, parseInputRequest(key, entry)) } }.awaitAll().toMap()
            }
        }
        val remaining: Duration? = options.maxTotalTimeout?.let { it - startedAt.elapsedNow() }
        if (remaining != null && !remaining.isPositive()) throw maxTotalTimeoutExceeded(options.maxTotalTimeout)

        // 每一轮只携带本轮的应答，不累积
        val legOptions = options.copy(maxTotalTimeout = remaining, resumptionToken = null, onResumptionToken = null)
        when (val result = retry(payload.retryParams(originalParams, responses), legOptions)) {
            is DecodedResult.Complete -> return result.result
            is DecodedResult.InputRequired -> payload = result.payload
        }
    }
    throw McpSdkException(
        SdkErrorCode.InputRequiredRoundsExceeded,
        "Multi-round-trip request '$method' still required input after ${config.maxRounds} rounds",
        buildJsonObject {
            put("rounds", config.maxRounds)
            put("inputRequests", payload.inputRequests)
        },
    )
}

private fun parseInputRequest(key: String, entry: JsonElement): JsonRpcRequest {
    val obj = entry.objectOrNull
    val method = obj?.get("method").stringOrNull ?: throw McpSdkException(
        SdkErrorCode.InvalidResult,
        "Invalid input request '$key': each inputRequests entry must be an embedded request object with a method",
    )
    if (method !in Wire.inputRequestMethods) {
        throw McpSdkException(
            SdkErrorCode.InvalidResult,
            "Invalid input request '$key': '$method' cannot be embedded " +
                "(expected elicitation/create, sampling/createMessage, or roots/list)",
        )
    }
    return JsonRpcRequest(RequestId(key), method, obj?.get("params").objectOrNull)
}

internal fun maxTotalTimeoutExceeded(limit: Duration) = McpSdkException(
    SdkErrorCode.RequestTimeout,
    "Maximum total timeout exceeded",
    buildJsonObject { put("maxTotalTimeoutMs", limit.inWholeMilliseconds) },
)
