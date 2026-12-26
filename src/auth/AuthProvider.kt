package mcp4k.auth

import io.ktor.client.HttpClient
import io.ktor.http.HeadersBuilder
import io.ktor.http.Parameters
import io.ktor.http.ParametersBuilder
import mcp4k.transport.HttpReply

class UnauthorizedContext internal constructor(
    /** 触发本次授权的 401 响应。 */
    val response: HttpReply,
    val serverUrl: String,
    val httpClient: HttpClient,
)

/** 为传输提供访问令牌。静态令牌只需实现 [token]。 */
fun interface AuthProvider {
    /** 每次请求前调用；返回 null 表示不带令牌。 */
    suspend fun token(): String?

    /** 收到 401 时调用。取得新令牌后返回 true，请求会重试一次。 */
    suspend fun onUnauthorized(context: UnauthorizedContext): Boolean = false
}

/** 自定义令牌端点的客户端认证；可修改请求头与表单参数。 */
fun interface ClientAuthentication {
    suspend fun apply(
        headers: HeadersBuilder,
        parameters: ParametersBuilder,
        tokenEndpoint: String,
        metadata: AuthorizationServerMetadata?,
    )
}

enum class CredentialKind { Client, Tokens, Verifier, Discovery }

/**
 * OAuth 授权流程所需的存储与交互。
 *
 * 各 `save` 方法写入的内容要能被对应的读取方法原样取回；跨越浏览器跳转时必须持久化。
 */
interface OAuthClientProvider : AuthProvider {
    /** 授权完成后的回跳地址；null 表示非交互式流程（如 client_credentials）。 */
    val redirectUrl: String?

    val clientMetadata: OAuthClientMetadata

    /** 客户端 ID 元数据文档的 https 地址；服务器支持时用它代替动态注册。 */
    val clientMetadataUrl: String? get() = null

    /** 为 true 时，请求 `offline_access` 不强制弹出同意页。 */
    val skipOfflineAccessConsentPrompt: Boolean get() = false

    /** 跳过授权服务器元数据的 issuer 校验。会削弱安全性，仅用于已知不合规的服务器。 */
    val skipIssuerMetadataValidation: Boolean get() = false

    /** 是否支持动态注册；预注册的客户端返回 false。 */
    val canSaveClientInformation: Boolean get() = true

    val clientAuthentication: ClientAuthentication? get() = null

    /** 授权请求的 `state`；回调时由应用自行比对。 */
    suspend fun state(): String? = null

    suspend fun clientInformation(issuer: String): OAuthClientInformation?
    suspend fun saveClientInformation(information: OAuthClientInformation, issuer: String)

    /** [issuer] 为 null 表示只是读取当前令牌用于发送请求。 */
    suspend fun tokens(issuer: String? = null): OAuthTokens?
    suspend fun saveTokens(tokens: OAuthTokens, issuer: String)

    /** 引导用户在浏览器中打开 [authorizationUrl]。 */
    suspend fun redirectToAuthorization(authorizationUrl: String)

    suspend fun saveCodeVerifier(codeVerifier: String)
    suspend fun codeVerifier(): String

    suspend fun saveDiscoveryState(state: OAuthDiscoveryState)
    suspend fun discoveryState(): OAuthDiscoveryState?

    /** 返回会话后，令牌请求与 MCP 请求都会附带 DPoP 证明（RFC 9449）。 */
    suspend fun dpop(): DpopSession? = null

    /** 自定义资源标识的校验；默认要求服务器声明的资源与连接地址匹配。 */
    val resourceValidator: ResourceValidator? get() = null

    suspend fun scopeForRefresh(tokens: OAuthTokens): String? = null

    /** 服务器认定某类凭据无效时调用，应删除对应的存储。 */
    suspend fun invalidateCredentials(kind: CredentialKind) {}

    /** 非授权码流程在此给出令牌请求的参数；返回 null 则使用授权码。 */
    suspend fun prepareTokenRequest(context: TokenRequestContext): Parameters? = null

    override suspend fun token(): String? = tokens()?.accessToken

    override suspend fun onUnauthorized(context: UnauthorizedContext): Boolean {
        val challenge = parseChallenge(context.response.headers)
        val result = authorize(
            this,
            context.httpClient,
            AuthorizeOptions(
                context.serverUrl,
                scope = challenge.scope,
                resourceMetadataUrl = challenge.resourceMetadataUrl,
                refreshDiscovery = true,
            ),
        )
        if (result != AuthResult.Authorized) throw UnauthorizedException()
        return true
    }
}

fun interface ResourceValidator {
    /** 返回要请求的资源标识；null 表示不携带 `resource` 参数。不接受时抛出异常。 */
    suspend fun validate(serverUrl: String, advertisedResource: String?): String?
}

class TokenRequestContext internal constructor(
    val scope: String?,
    val authorizationServerUrl: String,
    val resourceUrl: String?,
    val httpClient: HttpClient,
)
