package mcp4k.util

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** SDK 统一使用的 JSON 配置：忽略未知字段，省略 null 与默认值。 */
val McpJson: Json = Json {
    ignoreUnknownKeys = true
    explicitNulls = false
    encodeDefaults = false
}

internal val JsonElement?.stringOrNull: String?
    get() = (this as? JsonPrimitive)?.takeIf { it.isString }?.content

internal val JsonElement?.objectOrNull: JsonObject? get() = this as? JsonObject

internal val JsonElement?.arrayOrNull: JsonArray? get() = this as? JsonArray

internal val JsonElement?.numberOrNull: Double?
    get() = (this as? JsonPrimitive)?.takeIf { !it.isString && it !is JsonNull }?.content?.toDoubleOrNull()

internal val EmptyJsonObject = JsonObject(emptyMap())

internal operator fun JsonObject?.plus(entries: Map<String, JsonElement>): JsonObject =
    if (this == null) JsonObject(entries) else JsonObject(LinkedHashMap(this).apply { putAll(entries) })

internal fun JsonObject.without(vararg keys: String): JsonObject =
    if (keys.none { it in this }) this else JsonObject(filterKeys { it !in keys })
