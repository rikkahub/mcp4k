package mcp4k.ext

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.putJsonArray
import mcp4k.client.CacheMode
import mcp4k.client.Client
import mcp4k.client.ClientExtension
import mcp4k.client.ClientExtensionContext
import mcp4k.protocol.RequestOptions
import mcp4k.types.BlobResourceContents
import mcp4k.types.CallToolResult
import mcp4k.types.LoggingLevel
import mcp4k.types.McpException
import mcp4k.types.McpProtocolException
import mcp4k.types.McpSdkException
import mcp4k.types.ProtocolEra
import mcp4k.types.ProtocolErrorCode
import mcp4k.types.SdkErrorCode
import mcp4k.types.TextResourceContents
import mcp4k.types.Tool
import mcp4k.util.arrayOrNull
import mcp4k.util.decodeUtf8OrNull
import mcp4k.util.objectOrNull
import mcp4k.util.stringOrNull
import kotlin.concurrent.Volatile

private const val UI_SCHEME = "ui://"

/** 工具所关联的界面地址（`ui://`）；没有界面时为 null。 */
val Tool.uiResourceUri: String?
    get() = (meta?.get("ui").objectOrNull?.get("resourceUri") ?: meta?.get("ui/resourceUri")) // 后者是已废弃的旧写法
        .stringOrNull?.takeIf { it.startsWith(UI_SCHEME) }

/** 是否可以提供给模型；为 false 的工具只供界面调用，不应出现在模型的工具列表里。 */
val Tool.isVisibleToModel: Boolean get() = isVisibleTo("model")

/** 是否允许界面调用。 */
val Tool.isVisibleToApp: Boolean get() = isVisibleTo("app")

private fun Tool.isVisibleTo(audience: String): Boolean {
    val visibility = meta?.get("ui").objectOrNull?.get("visibility").arrayOrNull ?: return true
    return visibility.any { it.stringOrNull == audience }
}

/** 界面申请的设备权限；是否授予由应用决定。 */
enum class AppPermission(internal val key: String) {
    Camera("camera"),
    Microphone("microphone"),
    Geolocation("geolocation"),
    ClipboardWrite("clipboardWrite"),
}

/** 界面声明需要访问的外部来源。不是合法来源的条目在解析时已去掉。 */
data class AppCsp(
    /** 网络请求。 */
    val connectDomains: List<String> = emptyList(),
    /** 脚本、样式、图片、字体与音视频。 */
    val resourceDomains: List<String> = emptyList(),
    /** 嵌套的 iframe。 */
    val frameDomains: List<String> = emptyList(),
    val baseUriDomains: List<String> = emptyList(),
) {
    internal fun toJson(): JsonObject = buildJsonObject {
        fun domains(key: String, values: List<String>) {
            if (values.isNotEmpty()) putJsonArray(key) { values.forEach { add(JsonPrimitive(it)) } }
        }
        domains("connectDomains", connectDomains)
        domains("resourceDomains", resourceDomains)
        domains("frameDomains", frameDomains)
        domains("baseUriDomains", baseUriDomains)
    }
}

/** 一个界面的 HTML 及其渲染要求。 */
data class AppResource(
    val uri: String,
    val html: String,
    /** null 表示没有声明，此时不允许访问任何外部来源。 */
    val csp: AppCsp? = null,
    val permissions: Set<AppPermission> = emptySet(),
    /** 希望使用的独立域名，格式由各应用自行约定。 */
    val domain: String? = null,
    /** 是否希望应用提供边框和背景；null 表示由应用决定。 */
    val prefersBorder: Boolean? = null,
    /** 原始的 `_meta.ui`，包含尚未定型的字段。 */
    val meta: JsonObject? = null,
) {
    /** 渲染时必须生效的 `Content-Security-Policy`。 */
    val contentSecurityPolicy: String
        get() {
            if (csp == null) return DEFAULT_CSP
            fun sources(vararg base: String, domains: List<String>) = (base.toList() + domains.filter(::isCspSource)).joinToString(" ")
            fun orNone(domains: List<String>, fallback: String = "'none'") = sources(domains = domains).ifEmpty { fallback }
            // data: 与 blob: 只指向界面自己生成的内容，例如所选图片的预览
            return listOf(
                "default-src 'none'",
                "script-src " + sources("'self'", "'unsafe-inline'", domains = csp.resourceDomains),
                "style-src " + sources("'self'", "'unsafe-inline'", domains = csp.resourceDomains),
                "img-src " + sources("'self'", "data:", "blob:", domains = csp.resourceDomains),
                "font-src " + sources("'self'", "data:", domains = csp.resourceDomains),
                "media-src " + sources("'self'", "data:", "blob:", domains = csp.resourceDomains),
                "connect-src " + orNone(csp.connectDomains),
                "frame-src " + orNone(csp.frameDomains),
                "object-src 'none'",
                "base-uri " + orNone(csp.baseUriDomains, "'self'"),
            ).joinToString("; ")
        }

    private companion object {
        /** 规范为没有声明 CSP 的界面规定的默认值。 */
        const val DEFAULT_CSP = "default-src 'none'; script-src 'self' 'unsafe-inline'; style-src 'self' 'unsafe-inline'; " +
            "img-src 'self' data:; media-src 'self' data:; connect-src 'none'; object-src 'none'; base-uri 'self'"
    }
}

/**
 * MCP Apps 扩展（SEP-1865）：服务器为工具提供可交互的 HTML 界面。
 *
 * 装入 `ClientOptions.extensions` 后，服务器才会返回界面。显示 HTML 由应用负责，
 * 与界面之间的通信见 [AppBridge]。
 */
class AppsExtension : ClientExtension {
    override val id: String get() = ID

    @Volatile
    private var attached: Client? = null
    private val client: Client
        get() = attached ?: throw McpSdkException(SdkErrorCode.NotConnected, "AppsExtension is not installed on a client")

    override fun setup(context: ClientExtensionContext) {
        check(attached == null) { "AppsExtension is already installed on a client" }
        attached = context.client
        context.capability(buildJsonObject { putJsonArray("mimeTypes") { add(JsonPrimitive(MIME_TYPE)) } })
    }

    /** 读取界面；[uri] 通常来自 [Tool.uiResourceUri]。 */
    suspend fun read(
        uri: String,
        options: RequestOptions = RequestOptions.Default,
        cacheMode: CacheMode = CacheMode.Use,
    ): AppResource {
        require(uri.startsWith(UI_SCHEME)) { "$uri is not a $UI_SCHEME resource" }
        val contents = client.readResource(uri, options, cacheMode).contents
        val content = contents.find { it.uri == uri } ?: throw invalidResult("resources/read returned no contents for $uri")
        if (!isAppMimeType(content.mimeType)) throw invalidResult("$uri has type ${content.mimeType}; expected $MIME_TYPE")
        val html = when (content) {
            is TextResourceContents -> content.text
            is BlobResourceContents ->
                decodeBlob(uri, content.blob).decodeUtf8OrNull() ?: throw invalidResult("$uri is not valid UTF-8")
        }
        val meta = content.meta?.get("ui").objectOrNull ?: listedMeta(uri, options)
        return AppResource(
            uri = uri,
            html = html,
            csp = meta?.get("csp").objectOrNull?.let(::parseCsp),
            permissions = meta?.get("permissions").objectOrNull.orEmpty().let { declared ->
                AppPermission.entries.filterTo(mutableSetOf()) { declared[it.key] is JsonObject }
            },
            domain = meta?.get("domain").stringOrNull,
            prefersBorder = (meta?.get("prefersBorder") as? JsonPrimitive)?.booleanOrNull,
            meta = meta,
        )
    }

    /**
     * 代界面调用工具。只允许调用同一服务器上对界面开放的工具，否则抛出 [McpProtocolException]。
     *
     * 工具列表没有缓存或已过期时会先重新获取。
     */
    suspend fun callTool(
        name: String,
        arguments: JsonObject? = null,
        options: RequestOptions = RequestOptions.Default,
    ): CallToolResult {
        // 传入检查过的定义，Client 就不会自行刷新列表并重试，从而绕过检查
        val tool = appTool(name, options, CacheMode.Use)
        return try {
            client.callTool(name, arguments, options, tool)
        } catch (e: McpProtocolException) {
            if (!isHeaderMismatch(e) || client.protocolEra != ProtocolEra.Modern) throw e
            client.callTool(name, arguments, options, appTool(name, options, CacheMode.Refresh))
        }
    }

    private suspend fun appTool(name: String, options: RequestOptions, cacheMode: CacheMode): Tool {
        val tools = client.listTools(options = RequestOptions(timeout = options.timeout), cacheMode = cacheMode).tools
        return tools.find { it.name == name && it.isVisibleToApp }
            ?: throw McpProtocolException(ProtocolErrorCode.INVALID_PARAMS, "Tool '$name' is not available to apps")
    }

    /** 有些服务器只在 `resources/list` 里声明渲染要求。 */
    private suspend fun listedMeta(uri: String, options: RequestOptions): JsonObject? = try {
        client.listResources(options = options).resources.find { it.uri == uri }?.meta?.get("ui").objectOrNull
    } catch (e: McpException) {
        client.log(LoggingLevel.Debug, "Cannot look up the metadata of $uri: ${e.message}")
        null
    }

    private fun parseCsp(value: JsonObject): AppCsp {
        fun domains(key: String) = value[key].arrayOrNull.orEmpty().mapNotNull { it.stringOrNull }.filter(::isCspSource)
        return AppCsp(domains("connectDomains"), domains("resourceDomains"), domains("frameDomains"), domains("baseUriDomains"))
    }

    private fun invalidResult(message: String) = McpSdkException(SdkErrorCode.InvalidResult, message)

    companion object {
        const val ID: String = "io.modelcontextprotocol/ui"
        const val MIME_TYPE: String = "text/html;profile=mcp-app"

        private fun isAppMimeType(value: String?) =
            value?.filterNot { it.isWhitespace() || it == '"' }.equals(MIME_TYPE, ignoreCase = true)
    }
}

/** 不含空白、引号与分隔符，否则服务器可以借此改写整条策略。 */
private val cspSource = Regex("[A-Za-z][A-Za-z0-9+.\\-]*://[^\\s;,'\"]+")

private fun isCspSource(value: String) = cspSource.matches(value)
