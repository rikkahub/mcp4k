@file:OptIn(ExperimentalSerializationApi::class)

package mcp4k.types

import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonContentPolymorphicSerializer
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import mcp4k.util.stringOrNull

/** 服务器向用户索取信息的请求。 */
@Serializable(with = ElicitRequestParamsSerializer::class)
sealed interface ElicitRequestParams {
    val message: String
    val meta: JsonObject?
}

/** 表单模式：按 [requestedSchema] 渲染表单。 */
@Serializable
data class ElicitRequestFormParams(
    override val message: String,
    val requestedSchema: ElicitSchema,
    @SerialName("_meta") override val meta: JsonObject? = null,
) : ElicitRequestParams {
    @EncodeDefault
    val mode: String = "form"
}

/** URL 模式：引导用户在浏览器中打开 [url]。打开前应向用户展示完整地址并征得同意。 */
@Serializable
data class ElicitRequestUrlParams(
    override val message: String,
    val url: String,
    /** 2025-11-25 必填；2026-07-28 的内嵌形式没有该字段。 */
    val elicitationId: String? = null,
    @SerialName("_meta") override val meta: JsonObject? = null,
) : ElicitRequestParams {
    @EncodeDefault
    val mode: String = "url"
}

internal object ElicitRequestParamsSerializer :
    JsonContentPolymorphicSerializer<ElicitRequestParams>(ElicitRequestParams::class) {
    override fun selectDeserializer(element: JsonElement): DeserializationStrategy<ElicitRequestParams> =
        when (val mode = (element as? JsonObject)?.get("mode").stringOrNull) {
            null, "form" -> ElicitRequestFormParams.serializer()
            "url" -> ElicitRequestUrlParams.serializer()
            else -> throw SerializationException("unknown elicitation mode '$mode'")
        }
}

@Serializable
data class ElicitSchema(
    val properties: Map<String, PrimitiveSchema>,
    val required: List<String> = emptyList(),
) {
    @EncodeDefault
    val type: String = "object"
}

/** 表单字段的 schema，只允许扁平的基本类型。 */
@Serializable(with = PrimitiveSchemaSerializer::class)
sealed interface PrimitiveSchema {
    val title: String?
    val description: String?
}

@Serializable
data class StringSchema(
    override val title: String? = null,
    override val description: String? = null,
    val minLength: Int? = null,
    val maxLength: Int? = null,
    /** `email`、`uri`、`date` 或 `date-time`。 */
    val format: String? = null,
    val default: String? = null,
) : PrimitiveSchema {
    @EncodeDefault
    val type: String = "string"
}

@Serializable
data class NumberSchema(
    /** `number` 或 `integer`。 */
    val type: String,
    override val title: String? = null,
    override val description: String? = null,
    val minimum: Double? = null,
    val maximum: Double? = null,
    val default: Double? = null,
) : PrimitiveSchema

@Serializable
data class BooleanSchema(
    override val title: String? = null,
    override val description: String? = null,
    val default: Boolean? = null,
) : PrimitiveSchema {
    @EncodeDefault
    val type: String = "boolean"
}

@Serializable
data class EnumOption(@SerialName("const") val value: String, val title: String)

/** 单选或多选字段；[options] 统一了各种写法。 */
sealed interface EnumSchema : PrimitiveSchema {
    val options: List<EnumOption>
}

@Serializable
data class SingleSelectSchema(
    @SerialName("enum") val values: List<String>? = null,
    /** 旧写法的展示名，与 [values] 一一对应。 */
    val enumNames: List<String>? = null,
    val oneOf: List<EnumOption>? = null,
    override val title: String? = null,
    override val description: String? = null,
    val default: String? = null,
) : EnumSchema {
    @EncodeDefault
    val type: String = "string"

    override val options: List<EnumOption>
        get() = oneOf ?: values.orEmpty().mapIndexed { i, value -> EnumOption(value, enumNames?.getOrNull(i) ?: value) }
}

@Serializable
data class MultiSelectSchema(
    val items: Items,
    override val title: String? = null,
    override val description: String? = null,
    val minItems: Int? = null,
    val maxItems: Int? = null,
    val default: List<String>? = null,
) : EnumSchema {
    @EncodeDefault
    val type: String = "array"

    @Serializable
    data class Items(
        val type: String? = null,
        @SerialName("enum") val values: List<String>? = null,
        val anyOf: List<EnumOption>? = null,
    )

    override val options: List<EnumOption>
        get() = items.anyOf ?: items.values.orEmpty().map { EnumOption(it, it) }
}

internal object PrimitiveSchemaSerializer : JsonContentPolymorphicSerializer<PrimitiveSchema>(PrimitiveSchema::class) {
    override fun selectDeserializer(element: JsonElement): DeserializationStrategy<PrimitiveSchema> {
        val obj = element as? JsonObject ?: throw SerializationException("schema property must be an object")
        return when (val type = obj["type"].stringOrNull) {
            "string" -> if ("enum" in obj || "oneOf" in obj) SingleSelectSchema.serializer() else StringSchema.serializer()
            "number", "integer" -> NumberSchema.serializer()
            "boolean" -> BooleanSchema.serializer()
            "array" -> MultiSelectSchema.serializer()
            else -> throw SerializationException("unsupported elicitation property type '$type'")
        }
    }
}

@Serializable
enum class ElicitAction {
    @SerialName("accept") Accept,
    @SerialName("decline") Decline,
    @SerialName("cancel") Cancel,
}

@Serializable
data class ElicitResult(
    val action: ElicitAction,
    /** 仅 [ElicitAction.Accept] 时有意义；值只能是字符串、数字、布尔或字符串数组。 */
    val content: JsonObject? = null,
    @SerialName("_meta") val meta: JsonObject? = null,
)
