package mcp4k.auth

import dev.whyoleg.cryptography.random.CryptographyRandom
import io.ktor.client.HttpClient
import io.ktor.http.ContentType
import io.ktor.http.HeadersBuilder
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.Parameters
import io.ktor.http.ParametersBuilder
import io.ktor.http.URLBuilder
import io.ktor.http.Url
import io.ktor.http.content.TextContent
import io.ktor.http.formUrlEncode
import io.ktor.client.request.setBody
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import mcp4k.transport.HttpReply
import mcp4k.transport.allowsCredentials
import mcp4k.transport.fetch
import mcp4k.util.McpJson
import mcp4k.util.isLoopback
import mcp4k.util.numberOrNull
import mcp4k.util.objectOrNull
import mcp4k.util.origin
import mcp4k.util.parseAbsoluteUrl
import mcp4k.util.pathOrRoot
import mcp4k.util.requireAbsoluteUrl
import mcp4k.util.stringOrNull
import mcp4k.util.without
import kotlin.io.encoding.Base64

enum class AuthResult {
    Authorized,

    /** 已引导用户去授权，等待回调。 */
    Redirect,
}

data class AuthorizeOptions(
    val serverUrl: String,
    /** 回调中得到的授权码。 */
    val authorizationCode: String? = null,
    /** 回调中的 `iss` 参数（RFC 9207）。 */
    val iss: String? = null,
    val scope: String? = null,
    val resourceMetadataUrl: String? = null,
    /** 跳过刷新令牌，直接重新授权（用于提升权限）。 */
    val forceReauthorization: Boolean = false,
    /** 重新获取元数据，以便发现服务器更换了授权服务器。 */
    val refreshDiscovery: Boolean = false,
)

/** 执行一次授权流程：发现、注册、刷新或跳转授权、换取令牌。 */
suspend fun authorize(provider: OAuthClientProvider, httpClient: HttpClient, options: AuthorizeOptions): AuthResult = try {
    authorizeOnce(provider, httpClient, options)
} catch (e: OAuthException) {
    // 凭据失效时清除后重试一次
    when (e.code) {
        OAuthErrorCode.INVALID_CLIENT, OAuthErrorCode.UNAUTHORIZED_CLIENT -> {
            provider.invalidateCredentials(CredentialKind.Client)
            provider.invalidateCredentials(CredentialKind.Tokens)
        }
        OAuthErrorCode.INVALID_GRANT, OAuthErrorCode.INVALID_DPOP_PROOF -> provider.invalidateCredentials(CredentialKind.Tokens)
        else -> throw e
    }
    authorizeOnce(provider, httpClient, options)
}

private suspend fun authorizeOnce(provider: OAuthClientProvider, http: HttpClient, options: AuthorizeOptions): AuthResult {
    val cached = provider.discoveryState()
    val code = options.authorizationCode
    val discovery = resolveDiscovery(provider, http, options, cached)
    val metadata = discovery.authorizationServerMetadata
    val issuer = metadata?.issuer ?: discovery.authorizationServerUrl

    if (code != null) {
        // 授权码只能交给当初发起授权的那个服务器
        val recorded = cached?.let { it.authorizationServerMetadata?.issuer ?: it.authorizationServerUrl }
            ?: throw OAuthClientFlowException(
                "discoveryState() returned nothing on the callback leg; persist it together with the code verifier",
            )
        if (!issuersMatch(recorded, issuer)) throw AuthorizationServerMismatchException(recorded, issuer)
    }
    if (discovery != cached) provider.saveDiscoveryState(discovery)

    val resource = selectResource(provider, options.serverUrl, discovery.resourceMetadata)
    val scope = determineScope(options.scope, discovery.resourceMetadata, metadata, provider.clientMetadata)
    val client = resolveClient(provider, http, discovery, issuer, scope, registering = code == null)

    if (code != null || provider.redirectUrl == null) {
        val tokens = fetchToken(provider, http, discovery, client, resource, scope, code, options.iss)
        provider.saveTokens(tokens.copy(issuer = issuer), issuer)
        return AuthResult.Authorized
    }

    val stored = provider.tokens(issuer)?.takeIf { it.issuer == null || issuersMatch(it.issuer, issuer) }
    if (stored?.refreshToken != null && !options.forceReauthorization) {
        refresh(provider, http, discovery, client, stored, resource)?.let {
            provider.saveTokens(it.copy(issuer = issuer), issuer)
            return AuthResult.Authorized
        }
    }

    val request = startAuthorization(
        discovery.authorizationServerUrl, metadata, client.clientId, provider.redirectUrl!!,
        scope, provider.state(), resource, provider.skipOfflineAccessConsentPrompt,
    )
    provider.saveCodeVerifier(request.codeVerifier)
    provider.redirectToAuthorization(request.url)
    return AuthResult.Redirect
}

private suspend fun resolveDiscovery(
    provider: OAuthClientProvider,
    http: HttpClient,
    options: AuthorizeOptions,
    cached: OAuthDiscoveryState?,
): OAuthDiscoveryState {
    val metadataUrl = options.resourceMetadataUrl ?: cached?.resourceMetadataUrl
    if (cached == null || options.refreshDiscovery && options.authorizationCode == null) {
        val fresh = discoverOAuthServer(options.serverUrl, http, metadataUrl, provider.skipIssuerMetadataValidation)
        // 元数据只是暂时取不到时沿用缓存，不当作更换了授权服务器
        if (fresh.resourceMetadata != null || cached?.resourceMetadata == null) return fresh
    }
    return cached.copy(
        authorizationServerMetadata = cached.authorizationServerMetadata ?: discoverAuthorizationServerMetadata(
            cached.authorizationServerUrl, http, provider.skipIssuerMetadataValidation,
        ),
        resourceMetadata = cached.resourceMetadata ?: tryResourceMetadata(options.serverUrl, http, metadataUrl),
        resourceMetadataUrl = metadataUrl,
    )
}

private suspend fun resolveClient(
    provider: OAuthClientProvider,
    http: HttpClient,
    discovery: OAuthDiscoveryState,
    issuer: String,
    scope: String?,
    registering: Boolean,
): OAuthClientInformation {
    val stored = provider.clientInformation(issuer)
    if (stored != null) {
        if (stored.issuer == null) {
            return stored.copy(issuer = issuer).also { if (provider.canSaveClientInformation) provider.saveClientInformation(it, issuer) }
        }
        if (issuersMatch(stored.issuer, issuer)) return stored
        // 预注册的凭据不能换服务器；动态注册的则到新服务器重新注册
        if (!provider.canSaveClientInformation) throw AuthorizationServerMismatchException(stored.issuer, issuer)
    }
    if (!registering) {
        throw OAuthClientFlowException("Existing OAuth client information is required when exchanging an authorization code")
    }
    val metadata = discovery.authorizationServerMetadata
    val documentUrl = provider.clientMetadataUrl
    if (documentUrl != null) {
        val parsed = parseAbsoluteUrl(documentUrl)
        if (parsed == null || parsed.protocol.name != "https" || parsed.pathOrRoot == "/") {
            throw OAuthException(
                OAuthErrorCode.INVALID_CLIENT_METADATA,
                "clientMetadataUrl must be a valid HTTPS URL with a non-root path, got: $documentUrl",
            )
        }
    }
    val information = if (documentUrl != null && metadata?.clientIdMetadataDocumentSupported == true) {
        OAuthClientInformation(clientId = documentUrl)
    } else {
        if (!provider.canSaveClientInformation) {
            throw OAuthClientFlowException("No client information is available and the provider does not support dynamic registration")
        }
        registerClient(discovery.authorizationServerUrl, metadata, registrationMetadata(provider), scope, http)
    }
    return information.copy(issuer = issuer).also { provider.saveClientInformation(it, issuer) }
}

private suspend fun fetchToken(
    provider: OAuthClientProvider,
    http: HttpClient,
    discovery: OAuthDiscoveryState,
    client: OAuthClientInformation,
    resource: String?,
    scope: String?,
    code: String?,
    iss: String?,
): OAuthTokens {
    val metadata = discovery.authorizationServerMetadata
    if (code != null) validateResponseIssuer(iss, metadata)
    val issuer = metadata?.issuer ?: discovery.authorizationServerUrl
    val parameters = provider.prepareTokenRequest(TokenRequestContext(scope ?: provider.clientMetadata.scope, issuer, resource, http))
        ?: run {
            if (code == null) throw OAuthClientFlowException("Either prepareTokenRequest() or an authorization code is required")
            val redirectUrl = provider.redirectUrl
                ?: throw OAuthClientFlowException("redirectUrl is required for the authorization code flow")
            val verifier = provider.codeVerifier()
            Parameters.build {
                append("grant_type", "authorization_code")
                append("code", code)
                append("code_verifier", verifier)
                append("redirect_uri", redirectUrl)
            }
        }
    return requestToken(discovery.authorizationServerUrl, metadata, parameters, client, resource, http, provider.clientAuthentication, provider.dpop())
}

/** 返回 null 表示刷新不成但可以改走重新授权。 */
private suspend fun refresh(
    provider: OAuthClientProvider,
    http: HttpClient,
    discovery: OAuthDiscoveryState,
    client: OAuthClientInformation,
    tokens: OAuthTokens,
    resource: String?,
): OAuthTokens? {
    val refreshToken = tokens.refreshToken ?: return null
    val scope = provider.scopeForRefresh(tokens)
    val parameters = Parameters.build {
        append("grant_type", "refresh_token")
        append("refresh_token", refreshToken)
        scope?.let { append("scope", it) }
    }
    val fresh = try {
        requestToken(
            discovery.authorizationServerUrl, discovery.authorizationServerMetadata, parameters, client, resource, http,
            provider.clientAuthentication, provider.dpop(),
        )
    } catch (e: OAuthException) {
        if (e.code == OAuthErrorCode.SERVER_ERROR) return null
        throw e
    }
    return fresh.copy(refreshToken = fresh.refreshToken ?: refreshToken, scope = fresh.scope ?: scope)
}

/** 向令牌端点发送请求。[clientAuthentication] 为 null 时按服务器支持的方式选择客户端认证。 */
suspend fun requestToken(
    authorizationServerUrl: String,
    metadata: AuthorizationServerMetadata?,
    parameters: Parameters,
    client: OAuthClientInformation?,
    resource: String?,
    httpClient: HttpClient,
    clientAuthentication: ClientAuthentication? = null,
    dpop: DpopSession? = null,
): OAuthTokens {
    val endpoint = requireSecureTokenEndpoint(metadata?.tokenEndpoint ?: endpointAt(authorizationServerUrl, "/token"))

    suspend fun send(): HttpReply {
        val headers = HeadersBuilder()
        val form = ParametersBuilder().apply {
            appendAll(parameters)
            resource?.let { set("resource", it) }
        }
        if (clientAuthentication != null) {
            clientAuthentication.apply(headers, form, endpoint.toString(), metadata)
        } else if (client != null) {
            val method = selectClientAuthMethod(client, metadata?.tokenEndpointAuthMethodsSupported.orEmpty())
            applyClientAuth(method, client.clientId, client.clientSecret, headers, form)
        }
        dpop?.let { headers["DPoP"] = it.buildProof("POST", endpoint.toString()) }
        return httpClient.postForm(endpoint, form.build(), headers)
    }

    var reply = send()
    if (dpop != null && reply.status == 400 && oauthErrorOf(reply.body)?.code == OAuthErrorCode.USE_DPOP_NONCE) {
        dpop.observeNonce(reply.headers, endpoint.toString())
        reply = send()
    }
    dpop?.observeNonce(reply.headers, endpoint.toString())
    if (!reply.isSuccess) throw reply.toOAuthException()
    return parseTokens(reply)
}

internal suspend fun HttpClient.postForm(url: Url, form: Parameters, extraHeaders: HeadersBuilder = HeadersBuilder()): HttpReply =
    fetch(url, HttpMethod.Post) {
        headers.appendAll(extraHeaders.build())
        headers[HttpHeaders.Accept] = "application/json"
        setBody(TextContent(form.formUrlEncode(), ContentType.Application.FormUrlEncoded))
    }

private fun parseTokens(reply: HttpReply): OAuthTokens {
    val body = parseObject(reply.body) ?: throw OAuthClientFlowException("Token endpoint did not return a JSON object")
    // issuer 只能由 SDK 自己填写；expires_in 有的服务器给字符串或小数
    val expires = (body["expires_in"].numberOrNull ?: body["expires_in"].stringOrNull?.toDoubleOrNull())?.toLong()
    val cleaned = JsonObject(body.without("issuer", "expires_in") + listOfNotNull(expires?.let { "expires_in" to JsonPrimitive(it) }))
    return try {
        McpJson.decodeFromJsonElement(OAuthTokens.serializer(), cleaned)
    } catch (e: IllegalArgumentException) {
        throw oauthErrorOf(reply.body) ?: OAuthClientFlowException("Invalid token response: missing access_token or token_type", e)
    }
}

internal fun parseObject(body: String): JsonObject? = try {
    McpJson.parseToJsonElement(body).objectOrNull
} catch (_: IllegalArgumentException) {
    null
}

internal fun oauthErrorOf(body: String): OAuthException? {
    val json = parseObject(body) ?: return null
    val code = json["error"].stringOrNull ?: return null
    return OAuthException(code, json["error_description"].stringOrNull ?: code, json["error_uri"].stringOrNull)
}

internal fun HttpReply.toOAuthException(): OAuthException =
    oauthErrorOf(body) ?: OAuthException(OAuthErrorCode.SERVER_ERROR, "HTTP $status: invalid OAuth error response: ${body.take(500)}")

internal fun requireSecureTokenEndpoint(url: String): Url {
    val parsed = requireAbsoluteUrl(url, "token endpoint")
    if (!parsed.allowsCredentials()) throw InsecureTokenEndpointException(url)
    return parsed
}

private fun endpointAt(authorizationServerUrl: String, path: String): String =
    requireAbsoluteUrl(authorizationServerUrl, "authorizationServerUrl").origin + path

internal enum class ClientAuthMethod(val wire: String) {
    Basic("client_secret_basic"),
    Post("client_secret_post"),
    None("none"),
}

internal fun selectClientAuthMethod(client: OAuthClientInformation, supported: List<String>): ClientAuthMethod {
    val declared = ClientAuthMethod.entries.firstOrNull { it.wire == client.tokenEndpointAuthMethod }
    if (declared != null && (supported.isEmpty() || declared.wire in supported)) return declared
    val hasSecret = client.clientSecret != null
    return when {
        supported.isEmpty() -> if (hasSecret) ClientAuthMethod.Basic else ClientAuthMethod.None
        hasSecret && ClientAuthMethod.Basic.wire in supported -> ClientAuthMethod.Basic
        hasSecret && ClientAuthMethod.Post.wire in supported -> ClientAuthMethod.Post
        ClientAuthMethod.None.wire in supported -> ClientAuthMethod.None
        else -> if (hasSecret) ClientAuthMethod.Post else ClientAuthMethod.None
    }
}

internal fun applyClientAuth(
    method: ClientAuthMethod,
    clientId: String,
    clientSecret: String?,
    headers: HeadersBuilder,
    form: ParametersBuilder,
) {
    if (method == ClientAuthMethod.Basic) {
        if (clientSecret.isNullOrEmpty()) throw OAuthClientFlowException("client_secret_basic authentication requires a client secret")
        headers[HttpHeaders.Authorization] = "Basic " + Base64.encode("$clientId:$clientSecret".encodeToByteArray())
        return
    }
    form["client_id"] = clientId
    if (method == ClientAuthMethod.Post && !clientSecret.isNullOrEmpty()) form["client_secret"] = clientSecret
}

class AuthorizationRequest internal constructor(val url: String, val codeVerifier: String)

/** 构造授权地址与配套的 PKCE verifier。 */
suspend fun startAuthorization(
    authorizationServerUrl: String,
    metadata: AuthorizationServerMetadata?,
    clientId: String,
    redirectUrl: String,
    scope: String? = null,
    state: String? = null,
    resource: String? = null,
    skipOfflineAccessConsentPrompt: Boolean = false,
): AuthorizationRequest {
    if (metadata != null) {
        if ("code" !in metadata.responseTypesSupported) {
            throw OAuthClientFlowException("Incompatible auth server: does not support response type code")
        }
        if (metadata.codeChallengeMethodsSupported?.contains("S256") == false) {
            throw OAuthClientFlowException("Incompatible auth server: does not support code challenge method S256")
        }
    }
    val verifier = CryptographyRandom.nextBytes(32).toBase64Url()
    val url = URLBuilder(metadata?.authorizationEndpoint ?: endpointAt(authorizationServerUrl, "/authorize"))
    url.parameters.apply {
        set("response_type", "code")
        set("client_id", clientId)
        set("code_challenge", sha256(verifier.encodeToByteArray()).toBase64Url())
        set("code_challenge_method", "S256")
        set("redirect_uri", redirectUrl)
        state?.let { set("state", it) }
        scope?.let { set("scope", it) }
        if (!skipOfflineAccessConsentPrompt && scope.scopes().contains("offline_access")) set("prompt", "consent")
        resource?.let { set("resource", it) }
    }
    return AuthorizationRequest(url.buildString(), verifier)
}

/** 动态注册客户端（RFC 7591）。 */
suspend fun registerClient(
    authorizationServerUrl: String,
    metadata: AuthorizationServerMetadata?,
    clientMetadata: OAuthClientMetadata,
    scope: String?,
    httpClient: HttpClient,
): OAuthClientInformation {
    val endpoint = if (metadata == null) endpointAt(authorizationServerUrl, "/register") else {
        metadata.registrationEndpoint
            ?: throw OAuthClientFlowException("Incompatible auth server: does not support dynamic client registration")
    }
    val submitted = if (scope == null) clientMetadata else clientMetadata.copy(scope = scope)
    val reply = httpClient.fetch(Url(endpoint), HttpMethod.Post) {
        headers[HttpHeaders.Accept] = "application/json"
        setBody(TextContent(McpJson.encodeToString(OAuthClientMetadata.serializer(), submitted), ContentType.Application.Json))
    }
    if (!reply.isSuccess) throw RegistrationRejectedException(reply.status, reply.body)
    return try {
        McpJson.decodeFromJsonElement(OAuthClientInformation.serializer(), parseObject(reply.body).orEmpty().let(::JsonObject).without("issuer"))
    } catch (e: IllegalArgumentException) {
        throw OAuthClientFlowException("Invalid client registration response: ${e.message}", e)
    }
}

private fun registrationMetadata(provider: OAuthClientProvider): OAuthClientMetadata {
    val metadata = provider.clientMetadata
    return metadata.copy(
        grantTypes = metadata.grantTypes ?: if (provider.redirectUrl == null) null else listOf("authorization_code", "refresh_token"),
        applicationType = metadata.applicationType ?: applicationTypeOf(metadata.redirectUris),
    )
}

/** 自定义 scheme 与本机回环地址都属于原生应用。 */
internal fun applicationTypeOf(redirectUris: List<String>): String {
    val native = redirectUris.any { uri ->
        val scheme = uri.substringBefore(':', "").lowercase()
        scheme.isNotEmpty() && (scheme !in setOf("http", "https") || parseAbsoluteUrl(uri)?.isLoopback == true)
    }
    return if (native) "native" else "web"
}

private suspend fun selectResource(
    provider: OAuthClientProvider,
    serverUrl: String,
    metadata: ProtectedResourceMetadata?,
): String? {
    val server = serverUrl.substringBefore('#')
    provider.resourceValidator?.let { return it.validate(server, metadata?.resource) }
    if (metadata == null) return null
    if (!isResourceAllowed(server, metadata.resource)) {
        throw OAuthClientFlowException("Protected resource ${metadata.resource} does not match expected $server (or origin)")
    }
    return metadata.resource
}

internal fun isResourceAllowed(requested: String, configured: String): Boolean {
    val from = parseAbsoluteUrl(requested) ?: return false
    val allowed = parseAbsoluteUrl(configured) ?: return false
    fun Url.directory() = pathOrRoot.removeSuffix("/") + "/"
    return from.origin == allowed.origin && from.directory().startsWith(allowed.directory())
}

internal fun determineScope(
    requested: String?,
    resource: ProtectedResourceMetadata?,
    server: AuthorizationServerMetadata?,
    client: OAuthClientMetadata,
): String? {
    val scope = requested?.ifEmpty { null } ?: resource?.scopesSupported?.joinToString(" ")?.ifEmpty { null } ?: client.scope
    val wantsOffline = scope != null && server?.scopesSupported?.contains("offline_access") == true &&
        "offline_access" !in scope.scopes() && client.grantTypes?.contains("refresh_token") == true
    return if (wantsOffline) "$scope offline_access" else scope
}

internal fun String?.scopes(): Set<String> = this?.split(' ', '\t', '\n', '\r')?.filterTo(LinkedHashSet()) { it.isNotEmpty() }.orEmpty()

internal fun unionScopes(vararg scopes: String?): String? =
    scopes.flatMapTo(LinkedHashSet()) { it.scopes() }.joinToString(" ").ifEmpty { null }

internal fun issuersMatch(a: String, b: String): Boolean = a == b || a.removeSuffix("/") == b || b.removeSuffix("/") == a

/** 校验授权响应中的 `iss`（RFC 9207）；没有元数据时无从校验。 */
internal fun validateResponseIssuer(iss: String?, metadata: AuthorizationServerMetadata?) {
    if (metadata == null) return
    val missing = iss == null && metadata.issParameterSupported
    if (missing || iss != null && iss != metadata.issuer) {
        throw IssuerMismatchException("authorization response (RFC 9207)", metadata.issuer, iss)
    }
}

/** 授权回调携带的参数。 */
class AuthorizationCallback(val code: String?, val iss: String?, val error: String?, val errorDescription: String?, val state: String?) {
    companion object {
        /** 解析完整的回调地址。`state` 需由调用方自行比对。 */
        fun parse(callbackUrl: String): AuthorizationCallback {
            val query = callbackUrl.substringAfter('?', "").substringBefore('#')
            val parameters = io.ktor.http.parseQueryString(query)
            return AuthorizationCallback(
                parameters["code"], parameters["iss"], parameters["error"], parameters["error_description"], parameters["state"],
            )
        }
    }
}

/** 用授权回调完成流程；回调携带错误时，先验证来源再抛出。 */
internal suspend fun finishAuthorization(
    provider: OAuthClientProvider,
    httpClient: HttpClient,
    callback: AuthorizationCallback,
    options: AuthorizeOptions,
) {
    if (callback.code == null) {
        val metadata = provider.discoveryState()?.authorizationServerMetadata
            ?: throw UnauthorizedException("Authorization callback failed and the issuer could not be verified")
        validateResponseIssuer(callback.iss, metadata)
        callback.error?.let { throw OAuthException(it, callback.errorDescription ?: it) }
        throw UnauthorizedException("Authorization callback contained neither code nor error")
    }
    val result = authorize(provider, httpClient, options.copy(authorizationCode = callback.code, iss = callback.iss))
    if (result != AuthResult.Authorized) throw UnauthorizedException("Failed to authorize")
}
