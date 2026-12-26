package mcp4k.types

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

@Serializable
enum class Role {
    @SerialName("user") User,
    @SerialName("assistant") Assistant,
}

@Serializable
enum class LoggingLevel {
    @SerialName("debug") Debug,
    @SerialName("info") Info,
    @SerialName("notice") Notice,
    @SerialName("warning") Warning,
    @SerialName("error") Error,
    @SerialName("critical") Critical,
    @SerialName("alert") Alert,
    @SerialName("emergency") Emergency,
}

@Serializable
data class Icon(
    val src: String,
    val mimeType: String? = null,
    val sizes: List<String>? = null,
    /** `light` 或 `dark`。 */
    val theme: String? = null,
)

@Serializable
data class Implementation(
    val name: String,
    val version: String,
    val title: String? = null,
    val description: String? = null,
    val websiteUrl: String? = null,
    val icons: List<Icon>? = null,
)

@Serializable
data class Annotations(
    val audience: List<Role>? = null,
    val priority: Double? = null,
    val lastModified: String? = null,
)

// ---- 能力 ----

@Serializable
data class ClientCapabilities(
    val experimental: Map<String, JsonObject>? = null,
    val sampling: SamplingCapability? = null,
    val elicitation: ElicitationCapability? = null,
    val roots: RootsCapability? = null,
    val extensions: Map<String, JsonObject>? = null,
)

@Serializable
data class SamplingCapability(val context: JsonObject? = null, val tools: JsonObject? = null)

@Serializable
data class RootsCapability(val listChanged: Boolean? = null)

/** 两者都不设时，按早期协议约定等价于只支持表单模式。 */
@Serializable
data class ElicitationCapability(val form: Form? = null, val url: JsonObject? = null) {
    @Serializable
    data class Form(
        /** 为 true 时，SDK 用 schema 里的 default 补全用户未填写的字段。 */
        val applyDefaults: Boolean? = null,
    )

    val supportsForm: Boolean get() = form != null || url == null
    val supportsUrl: Boolean get() = url != null
}

@Serializable
data class ServerCapabilities(
    val experimental: Map<String, JsonObject>? = null,
    val logging: JsonObject? = null,
    val completions: JsonObject? = null,
    val prompts: Prompts? = null,
    val resources: Resources? = null,
    val tools: Tools? = null,
    val extensions: Map<String, JsonObject>? = null,
) {
    @Serializable
    data class Prompts(val listChanged: Boolean? = null)

    @Serializable
    data class Resources(val subscribe: Boolean? = null, val listChanged: Boolean? = null)

    @Serializable
    data class Tools(val listChanged: Boolean? = null)
}

// ---- 握手与发现 ----

@Serializable
data class InitializeResult(
    val protocolVersion: String,
    val capabilities: ServerCapabilities,
    val serverInfo: Implementation,
    val instructions: String? = null,
    @SerialName("_meta") val meta: JsonObject? = null,
)

@Serializable
data class DiscoverResult(
    val supportedVersions: List<String>,
    val capabilities: ServerCapabilities,
    val instructions: String? = null,
    @SerialName("_meta") val meta: JsonObject? = null,
)

// ---- 工具 ----

@Serializable
data class ToolAnnotations(
    val title: String? = null,
    val readOnlyHint: Boolean? = null,
    val destructiveHint: Boolean? = null,
    val idempotentHint: Boolean? = null,
    val openWorldHint: Boolean? = null,
)

@Serializable
data class Tool(
    val name: String,
    /** 原样保留的 JSON Schema，未知关键字不会丢失。 */
    val inputSchema: JsonObject,
    val title: String? = null,
    val description: String? = null,
    val outputSchema: JsonObject? = null,
    val annotations: ToolAnnotations? = null,
    val icons: List<Icon>? = null,
    @SerialName("_meta") val meta: JsonObject? = null,
) {
    /** 用于界面展示的名称：title → annotations.title → name。 */
    val displayName: String
        get() = title?.ifEmpty { null } ?: annotations?.title?.ifEmpty { null } ?: name
}

@Serializable
data class ListToolsResult(
    val tools: List<Tool>,
    val nextCursor: String? = null,
    @SerialName("_meta") val meta: JsonObject? = null,
)

@Serializable
data class CallToolResult(
    val content: List<ContentBlock>,
    /** 2026-07-28 起允许任意 JSON 值，不限于对象。 */
    val structuredContent: JsonElement? = null,
    val isError: Boolean? = null,
    @SerialName("_meta") val meta: JsonObject? = null,
)

// ---- 资源 ----

@Serializable
data class Resource(
    val uri: String,
    val name: String,
    val title: String? = null,
    val description: String? = null,
    val mimeType: String? = null,
    val size: Double? = null,
    val annotations: Annotations? = null,
    val icons: List<Icon>? = null,
    @SerialName("_meta") val meta: JsonObject? = null,
)

@Serializable
data class ResourceTemplate(
    val uriTemplate: String,
    val name: String,
    val title: String? = null,
    val description: String? = null,
    val mimeType: String? = null,
    val annotations: Annotations? = null,
    val icons: List<Icon>? = null,
    @SerialName("_meta") val meta: JsonObject? = null,
)

@Serializable
data class ListResourcesResult(
    val resources: List<Resource>,
    val nextCursor: String? = null,
    @SerialName("_meta") val meta: JsonObject? = null,
)

@Serializable
data class ListResourceTemplatesResult(
    val resourceTemplates: List<ResourceTemplate>,
    val nextCursor: String? = null,
    @SerialName("_meta") val meta: JsonObject? = null,
)

@Serializable
data class ReadResourceResult(
    val contents: List<ResourceContents>,
    @SerialName("_meta") val meta: JsonObject? = null,
)

// ---- 提示词 ----

@Serializable
data class PromptArgument(
    val name: String,
    val title: String? = null,
    val description: String? = null,
    val required: Boolean? = null,
)

@Serializable
data class Prompt(
    val name: String,
    val title: String? = null,
    val description: String? = null,
    val arguments: List<PromptArgument>? = null,
    val icons: List<Icon>? = null,
    @SerialName("_meta") val meta: JsonObject? = null,
)

@Serializable
data class PromptMessage(val role: Role, val content: ContentBlock)

@Serializable
data class ListPromptsResult(
    val prompts: List<Prompt>,
    val nextCursor: String? = null,
    @SerialName("_meta") val meta: JsonObject? = null,
)

@Serializable
data class GetPromptResult(
    val messages: List<PromptMessage>,
    val description: String? = null,
    @SerialName("_meta") val meta: JsonObject? = null,
)

// ---- 补全 ----

@Serializable
sealed interface CompletionReference {
    @Serializable
    @SerialName("ref/prompt")
    data class Prompt(val name: String, val title: String? = null) : CompletionReference

    @Serializable
    @SerialName("ref/resource")
    data class Resource(val uri: String) : CompletionReference
}

@Serializable
data class CompleteResult(
    val completion: Completion,
    @SerialName("_meta") val meta: JsonObject? = null,
) {
    @Serializable
    data class Completion(val values: List<String>, val total: Int? = null, val hasMore: Boolean? = null)
}

// ---- 通知 ----

@Serializable
data class Progress(val progress: Double, val total: Double? = null, val message: String? = null)

@Serializable
data class LoggingMessage(
    val level: LoggingLevel,
    val data: JsonElement,
    val logger: String? = null,
    @SerialName("_meta") val meta: JsonObject? = null,
)

@Serializable
data class ResourceUpdated(val uri: String, @SerialName("_meta") val meta: JsonObject? = null)

@Serializable
data class ElicitationComplete(val elicitationId: String, @SerialName("_meta") val meta: JsonObject? = null)

/** `subscriptions/listen` 的订阅范围（2026-07-28 起）。 */
@Serializable
data class SubscriptionFilter(
    val toolsListChanged: Boolean? = null,
    val promptsListChanged: Boolean? = null,
    val resourcesListChanged: Boolean? = null,
    val resourceSubscriptions: List<String>? = null,
)

// ---- Roots ----

@Serializable
data class Root(
    /** 必须以 `file://` 开头。 */
    val uri: String,
    val name: String? = null,
    @SerialName("_meta") val meta: JsonObject? = null,
)

@Serializable
data class ListRootsResult(val roots: List<Root>, @SerialName("_meta") val meta: JsonObject? = null)
