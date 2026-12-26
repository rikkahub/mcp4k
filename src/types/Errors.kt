package mcp4k.types

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.put
import mcp4k.util.McpJson
import mcp4k.util.arrayOrNull
import mcp4k.util.objectOrNull
import mcp4k.util.stringOrNull

/** SDK 抛出的所有异常的基类。 */
open class McpException(message: String, cause: Throwable? = null) : Exception(message, cause)

object ProtocolErrorCode {
    const val PARSE_ERROR: Int = -32700
    const val INVALID_REQUEST: Int = -32600
    const val METHOD_NOT_FOUND: Int = -32601
    const val INVALID_PARAMS: Int = -32602
    const val INTERNAL_ERROR: Int = -32603
    const val RESOURCE_NOT_FOUND: Int = -32002
    const val HEADER_MISMATCH: Int = -32020
    const val MISSING_REQUIRED_CLIENT_CAPABILITY: Int = -32021
    const val UNSUPPORTED_PROTOCOL_VERSION: Int = -32022
    const val URL_ELICITATION_REQUIRED: Int = -32042
}

/** 对端返回的 JSON-RPC 错误；处理器抛出它可控制返回给对端的错误码。 */
open class McpProtocolException(
    val code: Int,
    message: String,
    val data: JsonElement? = null,
    cause: Throwable? = null,
) : McpException(message, cause) {
    companion object {
        /** 依据错误码与 data 还原为更具体的异常类型。 */
        fun from(code: Int, message: String, data: JsonElement? = null): McpProtocolException {
            val obj = data.objectOrNull
            when (code) {
                ProtocolErrorCode.URL_ELICITATION_REQUIRED -> obj?.get("elicitations").arrayOrNull?.let { raw ->
                    try {
                        val parsed = raw.map { McpJson.decodeFromJsonElement<ElicitRequestUrlParams>(it) }
                        return UrlElicitationRequiredException(parsed, message, obj)
                    } catch (_: SerializationException) {
                        // data 不符合约定时退回通用异常，保留原始内容
                    }
                }

                ProtocolErrorCode.UNSUPPORTED_PROTOCOL_VERSION -> {
                    val supported = obj?.get("supported").arrayOrNull?.map { it.stringOrNull }
                    val requested = obj?.get("requested").stringOrNull
                    if (supported != null && requested != null && null !in supported) {
                        return UnsupportedProtocolVersionException(supported.filterNotNull(), requested, message)
                    }
                }

                ProtocolErrorCode.INVALID_PARAMS, ProtocolErrorCode.RESOURCE_NOT_FOUND -> {
                    val uri = obj?.get("uri").stringOrNull
                    if (uri != null && (code == ProtocolErrorCode.RESOURCE_NOT_FOUND || obj?.size == 1)) {
                        return ResourceNotFoundException(uri, message)
                    }
                }

                ProtocolErrorCode.MISSING_REQUIRED_CLIENT_CAPABILITY ->
                    obj?.get("requiredCapabilities").objectOrNull?.let {
                        return MissingRequiredClientCapabilityException(it, message)
                    }
            }
            return McpProtocolException(code, message, data)
        }
    }
}

class ResourceNotFoundException(val uri: String, message: String = "Resource not found: $uri") :
    McpProtocolException(ProtocolErrorCode.INVALID_PARAMS, message, buildJsonObject { put("uri", uri) })

/** 服务器要求先完成 URL 模式的交互（通常是第三方授权），完成后重试原请求。 */
class UrlElicitationRequiredException(
    val elicitations: List<ElicitRequestUrlParams>,
    message: String,
    data: JsonElement?,
) : McpProtocolException(ProtocolErrorCode.URL_ELICITATION_REQUIRED, message, data)

class UnsupportedProtocolVersionException(
    val supported: List<String>,
    val requested: String,
    message: String = "Unsupported protocol version: $requested",
) : McpProtocolException(
    ProtocolErrorCode.UNSUPPORTED_PROTOCOL_VERSION,
    message,
    buildJsonObject {
        put("supported", kotlinx.serialization.json.JsonArray(supported.map(::JsonPrimitive)))
        put("requested", requested)
    },
)

class MissingRequiredClientCapabilityException(val requiredCapabilities: JsonObject, message: String) :
    McpProtocolException(
        ProtocolErrorCode.MISSING_REQUIRED_CLIENT_CAPABILITY,
        message,
        buildJsonObject { put("requiredCapabilities", requiredCapabilities) },
    )

enum class SdkErrorCode {
    NotConnected,
    AlreadyConnected,
    CapabilityNotSupported,
    RequestTimeout,
    ConnectionClosed,
    SendFailed,
    InvalidResult,
    UnsupportedResultType,
    InputRequiredRoundsExceeded,
    ListPaginationExceeded,
    MethodNotSupportedByProtocolVersion,
    EraNegotiationFailed,
    HttpRequestFailed,
    HttpAuthentication,
    HttpForbidden,
    HttpUnexpectedContent,
    HttpFailedToOpenStream,
    HttpFailedToTerminateSession,
}

/** SDK 本地产生的错误（超时、断连、能力不支持等），不是对端返回的。 */
open class McpSdkException(
    val code: SdkErrorCode,
    message: String,
    val data: JsonObject? = null,
    cause: Throwable? = null,
) : McpException(message, cause)

/** 带 HTTP 状态码的传输错误。 */
class McpHttpException(
    code: SdkErrorCode,
    message: String,
    val status: Int,
    val statusText: String? = null,
    val body: String? = null,
    cause: Throwable? = null,
) : McpSdkException(code, message, buildJsonObject {
    put("status", status)
    statusText?.let { put("statusText", it) }
}, cause)
