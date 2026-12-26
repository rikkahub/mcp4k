@file:OptIn(ExperimentalSerializationApi::class)

package mcp4k.types

import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonClassDiscriminator
import kotlinx.serialization.json.JsonContentPolymorphicSerializer
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/** 工具结果与提示词消息中的内容块。 */
@Serializable
@JsonClassDiscriminator("type")
sealed interface ContentBlock

/** sampling 消息中的内容块。 */
@Serializable
@JsonClassDiscriminator("type")
sealed interface SamplingContentBlock

@Serializable
@SerialName("text")
data class TextContent(
    val text: String,
    val annotations: Annotations? = null,
    @SerialName("_meta") val meta: JsonObject? = null,
) : ContentBlock, SamplingContentBlock

@Serializable
@SerialName("image")
data class ImageContent(
    /** Base64 编码的数据。 */
    val data: String,
    val mimeType: String,
    val annotations: Annotations? = null,
    @SerialName("_meta") val meta: JsonObject? = null,
) : ContentBlock, SamplingContentBlock

@Serializable
@SerialName("audio")
data class AudioContent(
    /** Base64 编码的数据。 */
    val data: String,
    val mimeType: String,
    val annotations: Annotations? = null,
    @SerialName("_meta") val meta: JsonObject? = null,
) : ContentBlock, SamplingContentBlock

@Serializable
@SerialName("resource_link")
data class ResourceLink(
    val uri: String,
    val name: String,
    val title: String? = null,
    val description: String? = null,
    val mimeType: String? = null,
    val size: Double? = null,
    val annotations: Annotations? = null,
    val icons: List<Icon>? = null,
    @SerialName("_meta") val meta: JsonObject? = null,
) : ContentBlock

@Serializable
@SerialName("resource")
data class EmbeddedResource(
    val resource: ResourceContents,
    val annotations: Annotations? = null,
    @SerialName("_meta") val meta: JsonObject? = null,
) : ContentBlock

@Serializable
@SerialName("tool_use")
data class ToolUseContent(
    val id: String,
    val name: String,
    val input: JsonObject,
    @SerialName("_meta") val meta: JsonObject? = null,
) : SamplingContentBlock

@Serializable
@SerialName("tool_result")
data class ToolResultContent(
    val toolUseId: String,
    val content: List<ContentBlock> = emptyList(),
    val structuredContent: JsonElement? = null,
    val isError: Boolean? = null,
    @SerialName("_meta") val meta: JsonObject? = null,
) : SamplingContentBlock

@Serializable(with = ResourceContentsSerializer::class)
sealed interface ResourceContents {
    val uri: String
    val mimeType: String?
    val meta: JsonObject?
}

@Serializable
data class TextResourceContents(
    override val uri: String,
    val text: String,
    override val mimeType: String? = null,
    @SerialName("_meta") override val meta: JsonObject? = null,
) : ResourceContents

@Serializable
data class BlobResourceContents(
    override val uri: String,
    /** Base64 编码的数据。 */
    val blob: String,
    override val mimeType: String? = null,
    @SerialName("_meta") override val meta: JsonObject? = null,
) : ResourceContents

internal object ResourceContentsSerializer : JsonContentPolymorphicSerializer<ResourceContents>(ResourceContents::class) {
    override fun selectDeserializer(element: JsonElement): DeserializationStrategy<ResourceContents> {
        val obj = element as? JsonObject ?: throw SerializationException("resource contents must be an object")
        return when {
            "text" in obj -> TextResourceContents.serializer()
            "blob" in obj -> BlobResourceContents.serializer()
            else -> throw SerializationException("resource contents must have either text or blob")
        }
    }
}
