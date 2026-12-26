package mcp4k.auth

import io.ktor.client.HttpClient
import io.ktor.client.plugins.api.ClientPlugin
import io.ktor.client.plugins.api.Send
import io.ktor.client.plugins.api.createClientPlugin
import io.ktor.http.HttpHeaders
import mcp4k.transport.AuthAttempt
import mcp4k.transport.HttpAuthSession
import mcp4k.transport.toReply

class McpOAuthConfig {
    var provider: AuthProvider? = null

    /** 受保护资源的地址，用于发现授权服务器。 */
    var serverUrl: String? = null

    /** 用于授权流程自身请求的客户端，不能装有本插件。 */
    var authClient: HttpClient? = null

    var maxStepUpRetries: Int = 1
}

/**
 * 给普通 HTTP 请求附加令牌（Bearer 或 DPoP），并处理 401 与权限不足。
 *
 * 传输本身已支持 `authProvider`；本插件用于以同一套凭据访问 MCP 端点之外的地址。
 * 需要用户授权时抛出 [UnauthorizedException]。所有请求都会携带令牌，因此这个客户端只应访问信任的站点。
 */
val McpOAuth: ClientPlugin<McpOAuthConfig> = createClientPlugin("McpOAuth", ::McpOAuthConfig) {
    val provider = requireNotNull(pluginConfig.provider) { "McpOAuth: provider is required" }
    val serverUrl = requireNotNull(pluginConfig.serverUrl) { "McpOAuth: serverUrl is required" }
    val authClient = requireNotNull(pluginConfig.authClient) { "McpOAuth: authClient is required" }
    val session = HttpAuthSession(serverUrl, authClient, provider, reauthorizeOnInsufficientScope = true, pluginConfig.maxStepUpRetries)

    on(Send) { request ->
        val attempt = AuthAttempt()
        while (true) {
            request.headers.remove(HttpHeaders.Authorization)
            request.headers.remove("DPoP")
            val target = request.url.build()
            session.authenticate(request.headers, request.method.value, target)
            val call = proceed(request)
            session.observe(call.response.headers, target)
            val status = call.response.status.value
            if (status != 401 && status != 403 || !session.recover(call.response.toReply(target), attempt)) return@on call
        }
        @Suppress("UNREACHABLE_CODE")
        error("unreachable")
    }
}
