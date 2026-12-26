@file:OptIn(ExperimentalUuidApi::class)

package mcp4k.auth

import io.ktor.client.HttpClient
import io.ktor.http.Parameters
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import mcp4k.util.stringOrNull
import kotlin.concurrent.Volatile
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

private const val ASSERTION_TYPE = "urn:ietf:params:oauth:client-assertion-type:jwt-bearer"
private const val JWT_BEARER_GRANT = "urn:ietf:params:oauth:grant-type:jwt-bearer"

/** 用私钥签发的 JWT 认证客户端（RFC 7523 `private_key_jwt`）。 */
fun privateKeyJwt(
    clientId: String,
    key: SigningKey,
    algorithm: String,
    audience: String? = null,
    lifetime: Duration = 5.minutes,
    claims: Map<String, JsonElement> = emptyMap(),
): ClientAuthentication = ClientAuthentication { _, parameters, tokenEndpoint, metadata ->
    val now = Clock.System.now().epochSeconds
    val payload = claims + mapOf(
        "iss" to JsonPrimitive(clientId),
        "sub" to JsonPrimitive(clientId),
        "aud" to JsonPrimitive(audience ?: metadata?.issuer ?: tokenEndpoint),
        "iat" to JsonPrimitive(now),
        "exp" to JsonPrimitive(now + lifetime.inWholeSeconds),
        "jti" to JsonPrimitive(Uuid.random().toString()),
    )
    val header = JsonObject(mapOf("alg" to JsonPrimitive(algorithm), "typ" to JsonPrimitive("JWT")))
    parameters["client_assertion"] = signJwt(header, JsonObject(payload), signerFor(algorithm, key))
    parameters["client_assertion_type"] = ASSERTION_TYPE
}

/** 无用户参与的授权流程共用部分：凭据固定，令牌只保存在内存中。 */
abstract class MachineAuthProvider internal constructor(
    private val client: OAuthClientInformation,
    override val clientMetadata: OAuthClientMetadata,
) : OAuthClientProvider {
    @Volatile
    private var tokens: OAuthTokens? = null

    @Volatile
    private var discovery: OAuthDiscoveryState? = null

    final override val redirectUrl: String? get() = null
    final override val canSaveClientInformation: Boolean get() = false

    override suspend fun clientInformation(issuer: String): OAuthClientInformation = client
    override suspend fun saveClientInformation(information: OAuthClientInformation, issuer: String): Unit = notUsed()
    override suspend fun tokens(issuer: String?): OAuthTokens? = tokens
    override suspend fun saveTokens(tokens: OAuthTokens, issuer: String) {
        this.tokens = tokens
    }

    override suspend fun saveDiscoveryState(state: OAuthDiscoveryState) {
        discovery = state
    }

    override suspend fun discoveryState(): OAuthDiscoveryState? = discovery
    override suspend fun invalidateCredentials(kind: CredentialKind) {
        when (kind) {
            CredentialKind.Tokens -> tokens = null
            CredentialKind.Discovery -> discovery = null
            else -> Unit
        }
    }

    override suspend fun redirectToAuthorization(authorizationUrl: String): Unit = notUsed()
    override suspend fun saveCodeVerifier(codeVerifier: String): Unit = notUsed()
    override suspend fun codeVerifier(): String = notUsed()

    private fun notUsed(): Nothing = throw IllegalStateException("Not used by non-interactive flows")
}

private fun clientCredentialsGrant(scope: String?): Parameters = Parameters.build {
    append("grant_type", "client_credentials")
    scope?.let { append("scope", it) }
}

/**
 * client_credentials 流程，使用客户端密钥。
 *
 * @param expectedIssuer 授权服务器的 issuer。强烈建议填写：否则由 MCP 服务器决定把密钥发给谁。
 */
class ClientCredentialsProvider(
    clientId: String,
    clientSecret: String,
    scope: String? = null,
    expectedIssuer: String? = null,
    clientName: String = "client-credentials-client",
) : MachineAuthProvider(
    OAuthClientInformation(clientId, clientSecret, issuer = expectedIssuer),
    OAuthClientMetadata(emptyList(), clientName, scope = scope, grantTypes = listOf("client_credentials")),
) {
    override suspend fun prepareTokenRequest(context: TokenRequestContext): Parameters = clientCredentialsGrant(context.scope)
}

/** client_credentials 流程，使用私钥签名的 JWT。[expectedIssuer] 的说明见 [ClientCredentialsProvider]。 */
class PrivateKeyJwtProvider(
    clientId: String,
    override val clientAuthentication: ClientAuthentication,
    scope: String? = null,
    expectedIssuer: String? = null,
    clientName: String = "private-key-jwt-client",
) : MachineAuthProvider(
    OAuthClientInformation(clientId, issuer = expectedIssuer),
    OAuthClientMetadata(
        emptyList(), clientName, scope = scope, grantTypes = listOf("client_credentials"), tokenEndpointAuthMethod = "private_key_jwt",
    ),
) {
    constructor(
        clientId: String,
        privateKey: SigningKey,
        algorithm: String,
        scope: String? = null,
        expectedIssuer: String? = null,
    ) : this(clientId, privateKeyJwt(clientId, privateKey, algorithm), scope, expectedIssuer)

    /** 使用外部系统预先签发好的断言。 */
    constructor(clientId: String, assertion: String, scope: String? = null, expectedIssuer: String? = null) : this(
        clientId,
        ClientAuthentication { _, parameters, _, _ ->
            parameters["client_assertion"] = assertion
            parameters["client_assertion_type"] = ASSERTION_TYPE
        },
        scope,
        expectedIssuer,
    )

    override suspend fun prepareTokenRequest(context: TokenRequestContext): Parameters = clientCredentialsGrant(context.scope)
}

/**
 * 企业托管授权（Cross-App Access，SEP-990）：用企业身份提供方签发的 ID-JAG 换取访问令牌。
 *
 * @param assertion 取得 ID-JAG，通常调用 [requestJwtAuthorizationGrant]。
 */
class CrossAppAccessProvider(
    clientId: String,
    clientSecret: String,
    expectedIssuer: String? = null,
    clientName: String = "cross-app-access-client",
    private val assertion: suspend (CrossAppAccessContext) -> String,
) : MachineAuthProvider(
    OAuthClientInformation(clientId, clientSecret, issuer = expectedIssuer),
    OAuthClientMetadata(
        emptyList(), clientName, grantTypes = listOf(JWT_BEARER_GRANT), tokenEndpointAuthMethod = "client_secret_basic",
    ),
) {
    override suspend fun prepareTokenRequest(context: TokenRequestContext): Parameters {
        val resource = context.resourceUrl ?: throw OAuthClientFlowException(
            "Cross-App Access requires the server to publish Protected Resource Metadata (RFC 9728)",
        )
        val grant = assertion(CrossAppAccessContext(context.authorizationServerUrl, resource, context.scope, context.httpClient))
        return Parameters.build {
            append("grant_type", JWT_BEARER_GRANT)
            append("assertion", grant)
            context.scope?.let { append("scope", it) }
        }
    }
}

class CrossAppAccessContext internal constructor(
    val authorizationServerUrl: String,
    val resourceUrl: String,
    val scope: String?,
    val httpClient: HttpClient,
)

class JwtAuthorizationGrant internal constructor(val assertion: String, val expiresIn: Long?, val scope: String?)

/** 在身份提供方用 ID token 换取 ID-JAG（RFC 8693 token exchange）。[tokenEndpoint] 可由 [discoverAuthorizationServerMetadata] 得到。 */
suspend fun requestJwtAuthorizationGrant(
    tokenEndpoint: String,
    audience: String,
    resource: String,
    idToken: String,
    clientId: String,
    httpClient: HttpClient,
    clientSecret: String? = null,
    scope: String? = null,
): JwtAuthorizationGrant {
    val form = Parameters.build {
        append("grant_type", "urn:ietf:params:oauth:grant-type:token-exchange")
        append("requested_token_type", "urn:ietf:params:oauth:token-type:id-jag")
        append("audience", audience)
        append("resource", resource)
        append("subject_token", idToken)
        append("subject_token_type", "urn:ietf:params:oauth:token-type:id_token")
        append("client_id", clientId)
        clientSecret?.let { append("client_secret", it) }
        scope?.let { append("scope", it) }
    }
    val reply = httpClient.postForm(requireSecureTokenEndpoint(tokenEndpoint), form)
    if (!reply.isSuccess) throw reply.toOAuthException()
    val body = parseObject(reply.body)
    val grant = body?.get("access_token").stringOrNull
    if (grant == null || body?.get("issued_token_type").stringOrNull != "urn:ietf:params:oauth:token-type:id-jag") {
        throw OAuthClientFlowException("Invalid token exchange response: expected an id-jag token")
    }
    return JwtAuthorizationGrant(grant, (body?.get("expires_in") as? JsonPrimitive)?.content?.toLongOrNull(), body?.get("scope").stringOrNull)
}

/** 直接用 ID-JAG 换取访问令牌；通常由 [CrossAppAccessProvider] 自动完成。 */
suspend fun exchangeJwtAuthorizationGrant(
    tokenEndpoint: String,
    assertion: String,
    clientId: String,
    clientSecret: String,
    httpClient: HttpClient,
): OAuthTokens {
    val metadata = AuthorizationServerMetadata(
        issuer = tokenEndpoint, authorizationEndpoint = tokenEndpoint, tokenEndpoint = tokenEndpoint, responseTypesSupported = emptyList(),
    )
    val form = Parameters.build {
        append("grant_type", JWT_BEARER_GRANT)
        append("assertion", assertion)
    }
    return requestToken(tokenEndpoint, metadata, form, OAuthClientInformation(clientId, clientSecret), null, httpClient)
}
