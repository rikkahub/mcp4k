package mcp4k.client

import kotlinx.coroutines.Deferred
import kotlinx.serialization.json.JsonObject
import mcp4k.types.JsonRpcNotification
import mcp4k.types.SubscriptionFilter

enum class SubscriptionEnd {
    /** 本端调用了 close。 */
    Local,

    /** 服务器正常结束了订阅。 */
    Graceful,

    /** 流意外中断；SDK 不会自动重新订阅。 */
    Remote,
}

/** 一条打开着的 `subscriptions/listen` 流。通知仍经由普通的通知处理器送达。 */
interface McpSubscription {
    /** 服务器实际接受的订阅范围，可能小于请求的范围。 */
    val honoredFilter: SubscriptionFilter

    /** 订阅结束时完成。 */
    val closed: Deferred<SubscriptionEnd>

    suspend fun close()
}

internal sealed interface StreamEnd {
    data object Local : StreamEnd
    data class Graceful(val result: JsonObject) : StreamEnd
    data class Remote(val error: Throwable? = null) : StreamEnd
}

internal class StreamHandlers(
    /** 返回 true 表示通知已被消费，不再交给普通处理器。 */
    val onNotification: (JsonRpcNotification) -> Boolean,
    val onEnd: (StreamEnd) -> Unit,
)

internal interface StreamHandle {
    val id: String
    fun close()
}
