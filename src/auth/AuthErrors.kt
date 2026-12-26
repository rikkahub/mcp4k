package mcp4k.auth

import mcp4k.types.McpException

object OAuthErrorCode {
    const val INVALID_CLIENT: String = "invalid_client"
    const val UNAUTHORIZED_CLIENT: String = "unauthorized_client"
    const val INVALID_GRANT: String = "invalid_grant"
    const val INVALID_CLIENT_METADATA: String = "invalid_client_metadata"
    const val INVALID_DPOP_PROOF: String = "invalid_dpop_proof"
    const val USE_DPOP_NONCE: String = "use_dpop_nonce"
    const val INSUFFICIENT_SCOPE: String = "insufficient_scope"
    const val SERVER_ERROR: String = "server_error"
}

/** 授权服务器返回的 OAuth 错误（RFC 6749 §5.2）。 */
class OAuthException(val code: String, message: String, val errorUri: String? = null) : McpException(message)

/** 服务器要求授权。交互式流程中表示已引导用户去授权，完成后调用传输的 `finishAuth` 再重新连接。 */
class UnauthorizedException(message: String = "Unauthorized", cause: Throwable? = null) : McpException(message, cause)

/** 客户端在授权流程中主动拒绝继续。 */
open class OAuthClientFlowException(message: String, cause: Throwable? = null) : McpException(message, cause)

/** issuer 与预期不符，可能是混淆攻击（RFC 8414 §3.3、RFC 9207）。 */
class IssuerMismatchException(where: String, val expected: String?, val received: String?) :
    OAuthClientFlowException("Issuer mismatch in $where: expected $expected, received $received")

class RegistrationRejectedException(val status: Int, val body: String) :
    OAuthClientFlowException("Dynamic Client Registration rejected (HTTP $status): $body")

class InsecureTokenEndpointException(val tokenEndpoint: String) : OAuthClientFlowException(
    "Refusing to send credentials to non-https token endpoint '$tokenEndpoint' (only loopback hosts are exempt)",
)

/** 凭据属于另一个授权服务器，拒绝出示。 */
class AuthorizationServerMismatchException(val recordedIssuer: String, val currentIssuer: String) : OAuthClientFlowException(
    "Authorization server mismatch: credentials are bound to '$recordedIssuer' but this call resolved '$currentIssuer'",
)

/** 当前令牌权限不足，且没有自动重新授权。 */
class InsufficientScopeException(
    val requiredScope: String?,
    val resourceMetadataUrl: String?,
    val errorDescription: String?,
) : OAuthClientFlowException("Insufficient scope" + requiredScope?.let { ": required \"$it\"" }.orEmpty())
