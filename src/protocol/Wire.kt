package mcp4k.protocol

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import mcp4k.types.McpProtocol
import mcp4k.types.McpSdkException
import mcp4k.types.ProtocolEra
import mcp4k.types.SdkErrorCode
import mcp4k.util.EmptyJsonObject
import mcp4k.util.objectOrNull
import mcp4k.util.stringOrNull
import mcp4k.util.without

internal sealed interface DecodedResult {
    data class Complete(val result: JsonObject) : DecodedResult
    data class InputRequired(val payload: InputRequiredPayload) : DecodedResult
}

/** 两代协议在线路上的差异都收敛在这里。 */
internal object Wire {
    private val sharedRequests = setOf(
        "completion/complete", "prompts/get", "prompts/list", "resources/list", "resources/templates/list",
        "resources/read", "tools/call", "tools/list",
    )
    private val legacyRequests = sharedRequests + setOf(
        "ping", "initialize", "logging/setLevel", "resources/subscribe", "resources/unsubscribe",
        "tasks/get", "tasks/result", "tasks/list", "tasks/cancel",
        "sampling/createMessage", "elicitation/create", "roots/list",
    )
    private val modernRequests = sharedRequests + setOf("server/discover", "subscriptions/listen")

    private val sharedNotifications = setOf(
        "notifications/cancelled", "notifications/progress", "notifications/message", "notifications/resources/updated",
        "notifications/resources/list_changed", "notifications/tools/list_changed", "notifications/prompts/list_changed",
    )
    private val legacyNotifications = sharedNotifications + setOf(
        "notifications/initialized", "notifications/roots/list_changed", "notifications/tasks/status",
        "notifications/elicitation/complete",
    )
    private val modernNotifications = sharedNotifications + "notifications/subscriptions/acknowledged"

    /** 2026-07-28 中可以内嵌在 `input_required` 结果里的请求。 */
    val inputRequestMethods = setOf("elicitation/create", "sampling/createMessage", "roots/list")

    /** 客户端发出且允许挂中间件的方法。 */
    val outgoingMethods = sharedRequests + setOf("logging/setLevel", "resources/subscribe", "resources/unsubscribe")

    /** Tasks 扩展沿用了核心协议曾用过的这两个方法名，任何一代都允许发送。 */
    private val extensionReused = setOf("tasks/get", "tasks/cancel")

    fun isSpecRequest(method: String) = method in legacyRequests || method in modernRequests

    fun isSpecNotification(method: String) = method in legacyNotifications || method in modernNotifications

    fun hasNotification(era: ProtocolEra, method: String) =
        method in if (era == ProtocolEra.Modern) modernNotifications else legacyNotifications

    fun assertRequestInEra(era: ProtocolEra, method: String) {
        val known = if (era == ProtocolEra.Modern) modernRequests else legacyRequests
        if (isSpecRequest(method) && method !in known && method !in extensionReused) {
            throw notSupported("Method '$method'", method, era)
        }
    }

    fun assertNotificationInEra(era: ProtocolEra, method: String) {
        if (isSpecNotification(method) && !hasNotification(era, method)) throw notSupported("Notification '$method'", method, era)
    }

    private fun notSupported(what: String, method: String, era: ProtocolEra) = McpSdkException(
        SdkErrorCode.MethodNotSupportedByProtocolVersion,
        "$what is not supported by the negotiated protocol version (${era.name.lowercase()} era)",
        buildJsonObject { put("method", method) },
    )

    fun decodeResult(era: ProtocolEra, method: String, raw: JsonObject): DecodedResult {
        if (era == ProtocolEra.Legacy) return DecodedResult.Complete(normalizeLegacy(method, raw.without("resultType")))

        val type = raw["resultType"] ?: throw invalid(
            method,
            "missing required resultType (mandatory for servers implementing ${McpProtocol.FIRST_MODERN_VERSION})",
        )
        return when (val kind = type.stringOrNull) {
            null -> throw invalid(method, "non-string resultType")
            "complete" -> DecodedResult.Complete(raw.without("resultType"))
            "input_required" -> {
                val requests = raw["inputRequests"].objectOrNull ?: EmptyJsonObject
                val state = raw["requestState"].stringOrNull
                if (requests.isEmpty() && state == null) {
                    throw invalid(method, "input_required carries neither inputRequests nor requestState")
                }
                DecodedResult.InputRequired(InputRequiredPayload(requests, state, raw["_meta"].objectOrNull))
            }
            else -> throw unsupportedResultType(method, kind)
        }
    }

    /** 旧服务器可能省略 tools/call 的 content，按空列表处理；带其他结果族标志字段的不改写。 */
    private fun normalizeLegacy(method: String, result: JsonObject): JsonObject {
        val foreign = "task" in result || "inputRequests" in result || "requestState" in result
        if (method != "tools/call" || "content" in result || foreign) return result
        return JsonObject(result + ("content" to JsonArray(emptyList())))
    }

    fun invalid(method: String, reason: String, cause: Throwable? = null) = McpSdkException(
        SdkErrorCode.InvalidResult,
        "Invalid result for $method: $reason",
        buildJsonObject { put("method", method) },
        cause,
    )

    fun unsupportedResultType(method: String, type: String, hint: String = "") = McpSdkException(
        SdkErrorCode.UnsupportedResultType,
        "Unsupported result type '$type' for $method$hint",
        buildJsonObject {
            put("method", method)
            put("resultType", type)
        },
    )
}
