package mcp4k.client

import kotlinx.serialization.json.JsonObject
import mcp4k.protocol.IncomingMiddleware
import mcp4k.protocol.OutgoingMiddleware
import mcp4k.protocol.RequestHandler

/** 协议扩展，经由 [ClientOptions.extensions] 安装。 */
interface ClientExtension {
    /** 形如 `vendor/name`，同时是 `capabilities.extensions` 中的键。 */
    val id: String

    fun setup(context: ClientExtensionContext)
}

class ClientExtensionContext internal constructor(
    val client: Client,
    private val id: String,
    private val installed: Set<String>,
) {
    /** 在 `capabilities.extensions` 中声明本扩展。 */
    fun capability(settings: JsonObject): Unit = client.declareExtension(id, settings)

    /** 要求 [extensionId] 已在本扩展之前安装。 */
    fun require(extensionId: String): Unit = require(extensionId in installed) {
        "Extension '$id' requires '$extensionId' to be installed before it"
    }

    fun use(method: String, middleware: OutgoingMiddleware) {
        client.use(method, middleware)
    }

    fun useIncoming(method: String, middleware: IncomingMiddleware) {
        client.useIncoming(method, middleware)
    }

    fun setRequestHandler(method: String, handler: RequestHandler) {
        require(!client.hasRequestHandler(method)) { "A handler for '$method' is already registered" }
        client.setRequestHandler(method, handler)
    }

    /** 允许 [method] 返回本扩展定义的 `resultType`。 */
    fun acceptResultType(method: String, resultType: String): Unit = client.acceptResultType(method, resultType)
}
