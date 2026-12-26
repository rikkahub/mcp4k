package mcp4k.types

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonTransformingSerializer

@Serializable
data class SamplingMessage(
    val role: Role,
    @Serializable(with = SamplingContentSerializer::class) val content: List<SamplingContentBlock>,
    @SerialName("_meta") val meta: JsonObject? = null,
) {
    constructor(role: Role, content: SamplingContentBlock) : this(role, listOf(content))
}

@Serializable
data class ModelHint(val name: String? = null)

@Serializable
data class ModelPreferences(
    val hints: List<ModelHint>? = null,
    val costPriority: Double? = null,
    val speedPriority: Double? = null,
    val intelligencePriority: Double? = null,
)

@Serializable
data class ToolChoice(
    /** `auto`、`required` 或 `none`。 */
    val mode: String? = null,
)

/** 服务器请求客户端调用 LLM。 */
@Serializable
data class CreateMessageRequestParams(
    val messages: List<SamplingMessage>,
    val maxTokens: Int,
    val modelPreferences: ModelPreferences? = null,
    val systemPrompt: String? = null,
    /** `none`、`thisServer` 或 `allServers`。 */
    val includeContext: String? = null,
    val temperature: Double? = null,
    val stopSequences: List<String>? = null,
    val metadata: JsonObject? = null,
    val tools: List<Tool>? = null,
    val toolChoice: ToolChoice? = null,
    @SerialName("_meta") val meta: JsonObject? = null,
)

@Serializable
data class CreateMessageResult(
    val model: String,
    val role: Role,
    @Serializable(with = SamplingContentSerializer::class) val content: List<SamplingContentBlock>,
    /** 例如 `endTurn`、`stopSequence`、`maxTokens`、`toolUse`。 */
    val stopReason: String? = null,
    @SerialName("_meta") val meta: JsonObject? = null,
) {
    constructor(model: String, role: Role, content: SamplingContentBlock, stopReason: String? = null) :
        this(model, role, listOf(content), stopReason)
}

/** 线路上 content 可以是单个块或数组；单个块按对象写出，兼容不认识数组形式的旧服务器。 */
internal object SamplingContentSerializer :
    JsonTransformingSerializer<List<SamplingContentBlock>>(ListSerializer(SamplingContentBlock.serializer())) {
    override fun transformDeserialize(element: JsonElement): JsonElement =
        if (element is JsonArray) element else JsonArray(listOf(element))

    override fun transformSerialize(element: JsonElement): JsonElement =
        (element as? JsonArray)?.singleOrNull() ?: element
}
