package mcp4k.client

import mcp4k.types.DiscoverResult
import mcp4k.types.McpProtocol
import kotlin.time.Duration

sealed interface VersionNegotiationMode {
    /** 只使用 2025 年代的 `initialize` 握手，不探测。默认值。 */
    data object Legacy : VersionNegotiationMode

    /** 先用 `server/discover` 探测，服务器不支持时回退到 `initialize`。 */
    data object Auto : VersionNegotiationMode

    /** 只接受指定的 modern 版本，不回退。 */
    data class Pin(val version: String) : VersionNegotiationMode {
        init {
            require(McpProtocol.isModern(version)) {
                "'$version' is not a modern protocol revision; pinning is for ${McpProtocol.FIRST_MODERN_VERSION} and later"
            }
        }
    }
}

data class VersionNegotiationOptions(
    val mode: VersionNegotiationMode = VersionNegotiationMode.Legacy,
    /** 单次探测的超时；默认沿用 connect 的请求超时。 */
    val probeTimeout: Duration? = null,
    /** 探测超时后的重发次数。 */
    val probeMaxRetries: Int = 0,
)

/** 事先已知的服务器代际，用于跳过探测。缓存的时效由调用方负责。 */
sealed interface PriorDiscovery {
    data class Modern(val discover: DiscoverResult) : PriorDiscovery
    data object Legacy : PriorDiscovery
}
