package mcp4k.auth

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive

/** 受保护资源元数据（RFC 9728）。 */
@Serializable
data class ProtectedResourceMetadata(
    val resource: String,
    @SerialName("authorization_servers") val authorizationServers: List<String>? = null,
    @SerialName("scopes_supported") val scopesSupported: List<String>? = null,
    @SerialName("resource_name") val resourceName: String? = null,
    @SerialName("resource_documentation") val resourceDocumentation: String? = null,
    @SerialName("dpop_signing_alg_values_supported") val dpopSigningAlgValuesSupported: List<String>? = null,
    @SerialName("dpop_bound_access_tokens_required") val dpopBoundAccessTokensRequired: Boolean? = null,
)

/** 授权服务器元数据（RFC 8414 或 OpenID Connect Discovery）。 */
@Serializable
data class AuthorizationServerMetadata(
    val issuer: String,
    @SerialName("authorization_endpoint") val authorizationEndpoint: String,
    @SerialName("token_endpoint") val tokenEndpoint: String,
    @SerialName("registration_endpoint") val registrationEndpoint: String? = null,
    @SerialName("scopes_supported") val scopesSupported: List<String>? = null,
    @SerialName("response_types_supported") val responseTypesSupported: List<String>,
    @SerialName("grant_types_supported") val grantTypesSupported: List<String>? = null,
    @SerialName("token_endpoint_auth_methods_supported") val tokenEndpointAuthMethodsSupported: List<String>? = null,
    @SerialName("code_challenge_methods_supported") val codeChallengeMethodsSupported: List<String>? = null,
    @SerialName("client_id_metadata_document_supported") val clientIdMetadataDocumentSupported: Boolean? = null,
    @SerialName("dpop_signing_alg_values_supported") val dpopSigningAlgValuesSupported: List<String>? = null,
    /** 原始值；个别服务器会给出非布尔值，此时按不支持处理。 */
    @SerialName("authorization_response_iss_parameter_supported") val issParameter: JsonElement? = null,
) {
    val issParameterSupported: Boolean
        get() = (issParameter as? JsonPrimitive)?.let { !it.isString && it.content == "true" } == true
}

/** 可直接持久化。[issuer] 由 SDK 填写，用于防止把令牌发给别的授权服务器，必须一并保存。 */
@Serializable
data class OAuthTokens(
    @SerialName("access_token") val accessToken: String,
    @SerialName("token_type") val tokenType: String,
    @SerialName("expires_in") val expiresIn: Long? = null,
    val scope: String? = null,
    @SerialName("refresh_token") val refreshToken: String? = null,
    @SerialName("id_token") val idToken: String? = null,
    val issuer: String? = null,
) {
    override fun toString(): String = "OAuthTokens(tokenType=$tokenType, expiresIn=$expiresIn, scope=$scope, issuer=$issuer)"
}

/** 可直接持久化。[issuer] 的含义同 [OAuthTokens.issuer]。 */
@Serializable
data class OAuthClientInformation(
    @SerialName("client_id") val clientId: String,
    @SerialName("client_secret") val clientSecret: String? = null,
    @SerialName("client_id_issued_at") val clientIdIssuedAt: Long? = null,
    @SerialName("client_secret_expires_at") val clientSecretExpiresAt: Long? = null,
    @SerialName("token_endpoint_auth_method") val tokenEndpointAuthMethod: String? = null,
    val issuer: String? = null,
) {
    override fun toString(): String =
        "OAuthClientInformation(clientId=$clientId, tokenEndpointAuthMethod=$tokenEndpointAuthMethod, issuer=$issuer)"
}

/** 动态注册时提交的客户端信息（RFC 7591）。 */
@Serializable
data class OAuthClientMetadata(
    @SerialName("redirect_uris") val redirectUris: List<String>,
    @SerialName("client_name") val clientName: String? = null,
    @SerialName("client_uri") val clientUri: String? = null,
    @SerialName("logo_uri") val logoUri: String? = null,
    val scope: String? = null,
    val contacts: List<String>? = null,
    @SerialName("tos_uri") val tosUri: String? = null,
    @SerialName("policy_uri") val policyUri: String? = null,
    @SerialName("token_endpoint_auth_method") val tokenEndpointAuthMethod: String? = null,
    @SerialName("grant_types") val grantTypes: List<String>? = null,
    @SerialName("response_types") val responseTypes: List<String>? = null,
    @SerialName("application_type") val applicationType: String? = null,
    @SerialName("jwks_uri") val jwksUri: String? = null,
    val jwks: JsonElement? = null,
    @SerialName("software_id") val softwareId: String? = null,
    @SerialName("software_version") val softwareVersion: String? = null,
    @SerialName("software_statement") val softwareStatement: String? = null,
)

/** 授权流程的发现结果，跨越浏览器跳转时需要与 code verifier 一起保存。 */
@Serializable
data class OAuthDiscoveryState(
    val authorizationServerUrl: String,
    val authorizationServerMetadata: AuthorizationServerMetadata? = null,
    val resourceMetadata: ProtectedResourceMetadata? = null,
    val resourceMetadataUrl: String? = null,
)
