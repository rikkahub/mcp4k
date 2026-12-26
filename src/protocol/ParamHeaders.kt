package mcp4k.protocol

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import mcp4k.util.stringOrNull
import kotlin.io.encoding.Base64
import kotlin.math.abs

/** 工具参数到 HTTP 头的镜像声明（SEP-2243 的 `x-mcp-header`）。 */
internal data class ParamHeaderDeclaration(val path: List<String>, val headerName: String)

internal sealed interface ParamHeaderScan {
    data class Valid(val declarations: List<ParamHeaderDeclaration>) : ParamHeaderScan
    data class Invalid(val reason: String) : ParamHeaderScan
}

internal object ParamHeaders {
    private const val KEY = "x-mcp-header"
    private const val PREFIX = "Mcp-Param-"
    private const val SENTINEL_START = "=?base64?"
    private const val SENTINEL_END = "?="
    private const val MAX_SAFE_INTEGER = 9007199254740991.0
    private val token = Regex("^[!#$%&'*+\\-.^_`|~0-9A-Za-z]+$")
    private val permittedTypes = setOf("string", "integer", "boolean")

    /** 这些关键字下的子 schema 不能从根静态到达，出现声明即非法。 */
    private val unreachable = listOf(
        "items", "prefixItems", "contains", "additionalProperties", "unevaluatedProperties", "unevaluatedItems",
        "propertyNames", "patternProperties", "dependentSchemas", "oneOf", "anyOf", "allOf", "not", "if", "then", "else",
        "\$defs", "definitions",
    )
    private val objectValued = setOf("patternProperties", "dependentSchemas", "\$defs", "definitions")

    fun scan(inputSchema: JsonObject): ParamHeaderScan {
        val declarations = mutableListOf<ParamHeaderDeclaration>()
        val seen = mutableMapOf<String, String>()

        fun visit(node: JsonElement?, path: List<String>, reachable: Boolean): String? {
            val schema = node as? JsonObject ?: return null
            val where = path.joinToString(".").ifEmpty { "<root>" }
            schema[KEY]?.let { declared ->
                if (!reachable || path.isEmpty()) {
                    return "$where: x-mcp-header is only permitted on properties reachable via a chain of 'properties' keys"
                }
                val name = declared.stringOrNull?.ifEmpty { null } ?: return "$where: x-mcp-header MUST be a non-empty string"
                if (!token.matches(name)) return "$where: x-mcp-header '$name' is not a valid RFC 9110 token"
                val type = schema["type"].stringOrNull
                if (type !in permittedTypes) {
                    return "$where: x-mcp-header is only permitted on string, integer or boolean properties; got ${type ?: "<none>"}"
                }
                seen.put(name.lowercase(), name)?.let { prior ->
                    return "x-mcp-header '$name' is not case-insensitively unique (also declared as '$prior')"
                }
                declarations += ParamHeaderDeclaration(path, name)
            }
            (schema["properties"] as? JsonObject)?.forEach { (key, child) ->
                visit(child, path + key, reachable)?.let { return it }
            }
            for (keyword in unreachable) {
                val sub = schema[keyword] ?: continue
                val branches: Collection<JsonElement> = when {
                    sub is JsonArray -> sub
                    sub is JsonObject && keyword in objectValued -> sub.values
                    else -> listOf(sub)
                }
                for (branch in branches) visit(branch, path + "<$keyword>", false)?.let { return it }
            }
            return null
        }

        return visit(inputSchema, emptyList(), true)?.let { ParamHeaderScan.Invalid(it) } ?: ParamHeaderScan.Valid(declarations)
    }

    fun build(declarations: List<ParamHeaderDeclaration>, arguments: JsonObject?): Map<String, String> = buildMap {
        for (declaration in declarations) {
            val value = declaration.path.fold<String, JsonElement?>(arguments) { node, key -> (node as? JsonObject)?.get(key) }
            primitiveToString(value)?.let { put(PREFIX + declaration.headerName, encode(it)) }
        }
    }

    private fun primitiveToString(value: JsonElement?): String? {
        val primitive = value as? JsonPrimitive ?: return null
        if (primitive is JsonNull) return null
        if (primitive.isString || primitive.content == "true" || primitive.content == "false") return primitive.content
        val number = primitive.content.toDoubleOrNull()?.takeIf { it.isFinite() } ?: return null
        if (number % 1.0 != 0.0) return primitive.content
        // 超出安全整数范围的值在其他语言里无法精确比较，不镜像
        return if (abs(number) <= MAX_SAFE_INTEGER) number.toLong().toString() else null
    }

    /** 不能安全放进 HTTP 头的值用 Base64 哨兵形式编码。 */
    fun encode(value: String): String {
        val plain = value.isNotEmpty() &&
            !(value.startsWith(SENTINEL_START) && value.endsWith(SENTINEL_END)) &&
            value == value.trim() &&
            value.all { it == '\t' || it in ' '..'~' }
        return if (plain) value else SENTINEL_START + Base64.encode(value.encodeToByteArray()) + SENTINEL_END
    }

    /** `Mcp-Name` 头的取值来源。 */
    fun mcpName(method: String, params: JsonObject?): String? = when (method) {
        "tools/call", "prompts/get", "events/poll", "events/stream", "events/subscribe", "events/unsubscribe" ->
            params?.get("name").stringOrNull
        "resources/read" -> params?.get("uri").stringOrNull
        "tasks/get", "tasks/update", "tasks/cancel" -> params?.get("taskId").stringOrNull
        else -> null
    }
}
