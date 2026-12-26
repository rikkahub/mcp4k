package mcp4k.types

import mcp4k.util.without
import kotlinx.serialization.json.JsonObject

/** 协议常量与两代协议（era）的划分。 */
object McpProtocol {
    const val LATEST_LEGACY_VERSION: String = "2025-11-25"
    const val FIRST_MODERN_VERSION: String = "2026-07-28"

    /** 默认支持的 legacy 版本（`initialize` 握手），新的在前。 */
    val SUPPORTED_LEGACY_VERSIONS: List<String> =
        listOf(LATEST_LEGACY_VERSION, "2025-06-18", "2025-03-26", "2024-11-05", "2024-10-07")

    /** 默认支持的 modern 版本（`server/discover`）。 */
    val SUPPORTED_MODERN_VERSIONS: List<String> = listOf(FIRST_MODERN_VERSION)

    const val META_PROTOCOL_VERSION: String = "io.modelcontextprotocol/protocolVersion"
    const val META_CLIENT_INFO: String = "io.modelcontextprotocol/clientInfo"
    const val META_CLIENT_CAPABILITIES: String = "io.modelcontextprotocol/clientCapabilities"
    const val META_LOG_LEVEL: String = "io.modelcontextprotocol/logLevel"
    const val META_SERVER_INFO: String = "io.modelcontextprotocol/serverInfo"
    const val META_SUBSCRIPTION_ID: String = "io.modelcontextprotocol/subscriptionId"
    const val META_TRACEPARENT: String = "traceparent"
    const val META_TRACESTATE: String = "tracestate"
    const val META_BAGGAGE: String = "baggage"

    /** 版本号是 ISO 日期，字典序即时间序。 */
    fun isModern(version: String): Boolean = version >= FIRST_MODERN_VERSION
}

enum class ProtocolEra {
    /** 2024-10-07 至 2025-11-25：`initialize` 握手、有会话。 */
    Legacy,

    /** 2026-07-28 起：`server/discover`、逐请求携带 `_meta` 信封。 */
    Modern,
}

private val reservedEnvelopeKeys = arrayOf(
    McpProtocol.META_PROTOCOL_VERSION,
    McpProtocol.META_CLIENT_INFO,
    McpProtocol.META_CLIENT_CAPABILITIES,
    McpProtocol.META_LOG_LEVEL,
)

/** 剥离只属于线路层的保留 `_meta` 键，不让它们进入用户处理器。 */
internal fun JsonObject.withoutEnvelope(): JsonObject {
    val meta = this["_meta"] as? JsonObject ?: return this
    val stripped = meta.without(*reservedEnvelopeKeys)
    return when {
        stripped === meta -> this
        stripped.isEmpty() -> without("_meta")
        else -> JsonObject(this + ("_meta" to stripped))
    }
}
