package mcp4k.conformance

import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.http.HttpHeaders
import mcp4k.auth.CredentialKind
import mcp4k.auth.DpopSession
import mcp4k.auth.OAuthClientInformation
import mcp4k.auth.OAuthClientMetadata
import mcp4k.auth.OAuthClientProvider
import mcp4k.auth.OAuthDiscoveryState
import mcp4k.auth.OAuthTokens

/** 用普通 HTTP 请求代替浏览器：授权服务器会立即重定向，回跳地址记录在 [callback]。 */
class TestOAuthProvider(
    private val browser: HttpClient,
    clientName: String,
    override val clientMetadataUrl: String? = null,
    private var client: OAuthClientInformation? = null,
    private val dpop: DpopSession? = null,
) : OAuthClientProvider {
    override val redirectUrl = "http://localhost:3000/callback"
    override val clientMetadata = OAuthClientMetadata(listOf(redirectUrl), clientName)

    private var tokens: OAuthTokens? = null
    private var verifier: String? = null
    private var discovery: OAuthDiscoveryState? = null
    private var callback: String? = null

    fun takeCallback(): String? = callback.also { callback = null }

    override suspend fun clientInformation(issuer: String) = client
    override suspend fun saveClientInformation(information: OAuthClientInformation, issuer: String) {
        client = information
    }

    override suspend fun tokens(issuer: String?) = tokens
    override suspend fun saveTokens(tokens: OAuthTokens, issuer: String) {
        this.tokens = tokens
    }

    override suspend fun redirectToAuthorization(authorizationUrl: String) {
        callback = browser.get(authorizationUrl).headers[HttpHeaders.Location] ?: error("No redirect from $authorizationUrl")
    }

    override suspend fun saveCodeVerifier(codeVerifier: String) {
        verifier = codeVerifier
    }

    override suspend fun codeVerifier() = verifier ?: error("No code verifier saved")
    override suspend fun saveDiscoveryState(state: OAuthDiscoveryState) {
        discovery = state
    }

    override suspend fun discoveryState() = discovery
    override suspend fun dpop() = dpop

    override suspend fun invalidateCredentials(kind: CredentialKind) {
        when (kind) {
            CredentialKind.Client -> client = null
            CredentialKind.Tokens -> tokens = null
            CredentialKind.Verifier -> verifier = null
            CredentialKind.Discovery -> discovery = null
        }
    }
}
