package mcp4k.types

import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import mcp4k.util.McpJson
import mcp4k.util.stringOrNull
import kotlin.jvm.JvmInline

/** JSON-RPC 请求 id（也用于 progressToken）：字符串或整数。 */
@JvmInline
@Serializable(with = RequestIdSerializer::class)
value class RequestId internal constructor(val json: JsonPrimitive) {
    constructor(value: String) : this(JsonPrimitive(value))
    constructor(value: Long) : this(JsonPrimitive(value))

    override fun toString(): String = json.content

    internal companion object {
        fun parse(element: JsonElement?): RequestId? {
            val primitive = element as? JsonPrimitive ?: return null
            if (primitive is JsonNull) return null
            if (primitive.isString) return RequestId(primitive)
            return primitive.content.toLongOrNull()?.let { RequestId(it) }
        }
    }
}

internal object RequestIdSerializer : KSerializer<RequestId> {
    private val delegate = JsonPrimitive.serializer()
    override val descriptor: SerialDescriptor = delegate.descriptor
    override fun serialize(encoder: Encoder, value: RequestId) = delegate.serialize(encoder, value.json)
    override fun deserialize(decoder: Decoder): RequestId =
        RequestId.parse(delegate.deserialize(decoder)) ?: throw SerializationException("id must be a string or an integer")
}

sealed interface JsonRpcMessage {
    fun toJson(): JsonObject

    companion object {
        /** 解析单条消息；不是合法 JSON-RPC 2.0 时抛出 [SerializationException]。 */
        fun parse(element: JsonElement): JsonRpcMessage {
            val obj = element as? JsonObject ?: throw SerializationException("JSON-RPC message must be an object")
            if (obj["jsonrpc"].stringOrNull != "2.0") throw SerializationException("JSON-RPC message must declare jsonrpc \"2.0\"")
            if ("method" in obj) {
                val method = obj["method"].stringOrNull ?: throw SerializationException("JSON-RPC method must be a string")
                val params = when (val p = obj["params"]) {
                    null -> null
                    is JsonObject -> p
                    else -> throw SerializationException("JSON-RPC params must be an object")
                }
                if ("id" !in obj) return JsonRpcNotification(method, params)
                val id = RequestId.parse(obj["id"]) ?: throw SerializationException("JSON-RPC request id must be a string or an integer")
                return JsonRpcRequest(id, method, params)
            }
            if ("error" in obj) {
                val error = obj["error"] as? JsonObject ?: throw SerializationException("JSON-RPC error must be an object")
                val code = (error["code"] as? JsonPrimitive)?.takeIf { !it.isString }?.content?.toDoubleOrNull()?.toInt()
                    ?: throw SerializationException("JSON-RPC error code must be a number")
                val message = error["message"].stringOrNull ?: throw SerializationException("JSON-RPC error message must be a string")
                return JsonRpcError(RequestId.parse(obj["id"]), code, message, error["data"])
            }
            val id = RequestId.parse(obj["id"]) ?: throw SerializationException("JSON-RPC response id must be a string or an integer")
            val result = obj["result"] as? JsonObject ?: throw SerializationException("JSON-RPC result must be an object")
            return JsonRpcResult(id, result)
        }

        fun parse(text: String): JsonRpcMessage = parse(McpJson.parseToJsonElement(text))
    }
}

data class JsonRpcRequest(val id: RequestId, val method: String, val params: JsonObject? = null) : JsonRpcMessage {
    val meta: JsonObject? get() = params?.get("_meta") as? JsonObject

    override fun toJson(): JsonObject = buildJsonObject {
        put("jsonrpc", "2.0")
        put("id", id.json)
        put("method", method)
        params?.let { put("params", it) }
    }
}

data class JsonRpcNotification(val method: String, val params: JsonObject? = null) : JsonRpcMessage {
    val meta: JsonObject? get() = params?.get("_meta") as? JsonObject

    override fun toJson(): JsonObject = buildJsonObject {
        put("jsonrpc", "2.0")
        put("method", method)
        params?.let { put("params", it) }
    }
}

sealed interface JsonRpcResponse : JsonRpcMessage {
    val id: RequestId?
}

data class JsonRpcResult(override val id: RequestId, val result: JsonObject) : JsonRpcResponse {
    override fun toJson(): JsonObject = buildJsonObject {
        put("jsonrpc", "2.0")
        put("id", id.json)
        put("result", result)
    }
}

data class JsonRpcError(
    override val id: RequestId?,
    val code: Int,
    val message: String,
    val data: JsonElement? = null,
) : JsonRpcResponse {
    override fun toJson(): JsonObject = buildJsonObject {
        put("jsonrpc", "2.0")
        id?.let { put("id", it.json) }
        put("error", buildJsonObject {
            put("code", code)
            put("message", message)
            data?.let { put("data", it) }
        })
    }
}
