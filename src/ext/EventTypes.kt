package mcp4k.ext

import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import mcp4k.types.McpProtocolException
import mcp4k.types.McpSdkException
import mcp4k.types.ProtocolErrorCode
import mcp4k.types.SdkErrorCode
import mcp4k.util.objectOrNull
import mcp4k.util.stringOrNull
import kotlin.time.Duration

/** 事件的投递方式。 */
@Serializable
enum class DeliveryMode {
    @SerialName("poll") Poll,
    @SerialName("push") Push,
    @SerialName("webhook") Webhook,
}

@Serializable
data class EventDescriptor(
    val name: String,
    /** 服务器支持的投递方式。 */
    val delivery: List<DeliveryMode>,
    val inputSchema: JsonObject,
    /** 规范要求必填，但不影响订阅，缺失时不报错。 */
    val payloadSchema: JsonObject? = null,
    val description: String? = null,
    @SerialName("_meta") val meta: JsonObject? = null,
)

@Serializable
data class ListEventsResult(
    val events: List<EventDescriptor>,
    val nextCursor: String? = null,
    @SerialName("_meta") val meta: JsonObject? = null,
)

@Serializable
data class EventOccurrence(
    val eventId: String,
    val name: String,
    val timestamp: String,
    val data: JsonObject,
    val cursor: String? = null,
    @SerialName("_meta") val meta: JsonObject? = null,
)

/** 服务器向 webhook 投递的状况。 */
@Serializable
data class DeliveryStatus(
    val active: Boolean,
    val lastDeliveryAt: String? = null,
    /** 如 `timeout`、`http_5xx`、`challenge_failed`。 */
    val lastError: String? = null,
    val failedSince: String? = null,
    val throttled: Boolean? = null,
    val retryAfterMs: Long? = null,
)

data class EventSubscribeOptions(
    val name: String,
    val arguments: JsonObject? = null,
    /** 指定投递方式；默认依次尝试 webhook、push、poll。 */
    val delivery: DeliveryMode? = null,
    /** 从该位置之后继续；null 表示从现在开始。 */
    val cursor: String? = null,
    /** 配合 [cursor]：不补发早于该时长的事件。 */
    val maxAge: Duration? = null,
    /** 有事件可能丢失时调用，参数是恢复后的位置。应用通常应重新同步状态。 */
    val onGap: ((cursor: String?) -> Unit)? = null,
)

/** 一个事件订阅；断线、游标失效等情况会自动恢复。用完必须 [close]。 */
interface EventSubscription {
    /** 已处理完的位置，可持久化后用于下次订阅。收集者处理完一个事件后才会前移。 */
    val cursor: String?
    val deliveryMode: DeliveryMode

    /** 仅 webhook。 */
    val deliveryStatus: DeliveryStatus?

    /**
     * 事件流，同一时刻只应有一个收集者。
     *
     * 订阅关闭时正常结束，无法恢复时抛出异常。停止收集不会关闭订阅，再次收集会继续。
     */
    val events: Flow<EventOccurrence>

    suspend fun close()
}

enum class EventsErrorKind(val code: Int) {
    InvalidParams(ProtocolErrorCode.INVALID_PARAMS),
    NotFound(-32023),
    Forbidden(-32024),
    ResourceExhausted(-32025),
    Unsupported(-32026),
    CallbackEndpointError(-32027),
}

/** 事件扩展定义的错误。 */
class EventsException(val kind: EventsErrorKind, message: String, data: JsonElement? = null, cause: Throwable? = null) :
    McpProtocolException(kind.code, message, data, cause) {
    internal fun dataField(name: String): JsonElement? = data.objectOrNull?.get(name)
}

internal fun eventsErrorOf(error: Throwable): Throwable {
    if (error !is McpProtocolException || error is EventsException) return error
    val kind = EventsErrorKind.entries.find { it.code == error.code } ?: return error
    return EventsException(kind, error.message.orEmpty(), error.data, error)
}

/** 服务器提供的投递方式客户端都不能用。 */
class NoCompatibleDeliveryModeException(val eventName: String, val offered: List<DeliveryMode>, val usable: List<DeliveryMode>) :
    McpSdkException(
        SdkErrorCode.CapabilityNotSupported,
        "No delivery mode fits event type '$eventName': the server offers $offered; this client can use $usable",
    )

/** 键排序后的 JSON 文本，用于比较两个值是否相同。 */
internal fun canonicalJson(value: JsonElement): String = when (value) {
    is JsonObject -> value.entries.sortedBy { it.key }.joinToString(",", "{", "}") { "${JsonPrimitive(it.key)}:${canonicalJson(it.value)}" }
    is JsonArray -> value.joinToString(",", "[", "]", transform = ::canonicalJson)
    else -> value.toString()
}

internal fun EventsException.isSchemaChange() = kind == EventsErrorKind.Unsupported && dataField("reason").stringOrNull == "schema_changed"
internal fun EventsException.isModeRefusal() = kind == EventsErrorKind.Unsupported && dataField("feature").stringOrNull == "deliveryMode"
internal fun EventsException.isVerificationLimit() =
    kind == EventsErrorKind.ResourceExhausted && dataField("limit").stringOrNull == "verification"
