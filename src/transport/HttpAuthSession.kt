package mcp4k.transport

import io.ktor.client.HttpClient
import io.ktor.http.Headers
import io.ktor.http.HeadersBuilder
import io.ktor.http.HttpHeaders
import io.ktor.http.Url
import mcp4k.auth.AuthProvider
import mcp4k.auth.AuthResult
import mcp4k.auth.AuthorizationCallback
import mcp4k.auth.AuthorizeOptions
import mcp4k.auth.InsufficientScopeException
import mcp4k.auth.OAuthClientProvider
import mcp4k.auth.OAuthErrorCode
import mcp4k.auth.UnauthorizedContext
import mcp4k.auth.UnauthorizedException
import mcp4k.auth.authorize
import mcp4k.auth.finishAuthorization
import mcp4k.auth.isDpopNonceChallenge
import mcp4k.auth.parseChallenge
import mcp4k.auth.scopes
import mcp4k.auth.unionScopes
import mcp4k.client.TokenTracker
import mcp4k.types.McpHttpException
import mcp4k.types.SdkErrorCode
import kotlinx.coroutines.CancellationException
import kotlin.concurrent.Volatile

/** 一条消息发送过程中的认证重试状态。 */
internal class AuthAttempt {
    var reauthenticated = false
    var stepUps = 0
    var nonceRetried = false
}

/** 两种 HTTP 传输共用的认证逻辑：附加令牌、处理 401 与权限不足的 403、完成授权回调。 */
internal class HttpAuthSession(
    private val serverUrl: String,
    private val http: HttpClient,
    private val provider: AuthProvider?,
    private val reauthorizeOnInsufficientScope: Boolean,
    private val maxStepUps: Int,
) {
    private val oauth = provider as? OAuthClientProvider
    val tokenTracker = TokenTracker { provider?.token() }

    @Volatile
    private var scope: String? = null

    @Volatile
    private var resourceMetadataUrl: String? = null

    suspend fun authenticate(headers: HeadersBuilder, method: String, target: Url) {
        val token = tokenTracker.read() ?: return
        val session = oauth?.dpop()
        if (session != null && oauth.tokens()?.tokenType.equals("dpop", ignoreCase = true)) {
            headers[HttpHeaders.Authorization] = "DPoP $token"
            headers["DPoP"] = session.buildProof(method, target.toString(), token)
        } else {
            headers[HttpHeaders.Authorization] = "Bearer $token"
        }
    }

    suspend fun observe(headers: Headers, target: Url) {
        if (headers["DPoP-Nonce"] != null) oauth?.dpop()?.observeNonce(headers, target.toString())
    }

    /**
     * 处理认证类失败。
     *
     * @return true 表示应重试请求；false 表示该响应与认证无关。无法恢复时抛出异常。
     */
    suspend fun recover(reply: HttpReply, attempt: AuthAttempt): Boolean {
        if (provider == null) return false
        if (!attempt.nonceRetried && isDpopNonceChallenge(reply.status, reply.headers)) {
            attempt.nonceRetried = true
            return true
        }
        return when (reply.status) {
            401 -> {
                recoverUnauthorized(provider, reply, attempt)
                true
            }
            403 -> stepUp(reply, attempt)
            else -> false
        }
    }

    private suspend fun recoverUnauthorized(provider: AuthProvider, reply: HttpReply, attempt: AuthAttempt) {
        val challenge = parseChallenge(reply.headers)
        challenge.resourceMetadataUrl?.let { resourceMetadataUrl = it }
        scope = unionScopes(scope, challenge.scope)
        if (attempt.reauthenticated) {
            throw McpHttpException(
                SdkErrorCode.HttpAuthentication, "Server returned 401 after re-authentication", 401, reply.statusText, reply.body,
            )
        }
        attempt.reauthenticated = true
        if (!provider.onUnauthorized(UnauthorizedContext(reply, serverUrl, http))) throw UnauthorizedException()
    }

    private suspend fun stepUp(reply: HttpReply, attempt: AuthAttempt): Boolean {
        val challenge = parseChallenge(reply.headers)
        if (challenge.error != OAuthErrorCode.INSUFFICIENT_SCOPE) return false
        if (oauth == null || !reauthorizeOnInsufficientScope) {
            throw InsufficientScopeException(challenge.scope, challenge.resourceMetadataUrl, challenge.errorDescription)
        }
        if (attempt.stepUps >= maxStepUps) {
            throw McpHttpException(
                SdkErrorCode.HttpForbidden,
                "Server returned 403 insufficient_scope after step-up re-authorization (retry limit $maxStepUps reached)",
                403, reply.statusText, reply.body,
            )
        }
        attempt.stepUps++
        challenge.resourceMetadataUrl?.let { resourceMetadataUrl = it }
        val current = oauth.tokens()?.scope
        val union = unionScopes(scope, current, challenge.scope)
        scope = union
        // 刷新令牌不能扩大权限，确实需要新权限时必须重新授权
        val needsMore = !current.scopes().containsAll(union.scopes())
        val result = authorize(oauth, http, AuthorizeOptions(serverUrl, scope = union, resourceMetadataUrl = resourceMetadataUrl, forceReauthorization = needsMore))
        if (result != AuthResult.Authorized) throw UnauthorizedException()
        return true
    }

    suspend fun finish(callback: AuthorizationCallback) {
        val provider = oauth ?: throw UnauthorizedException("finishAuth requires an OAuthClientProvider")
        finishAuthorization(provider, http, callback, AuthorizeOptions(serverUrl, scope = scope, resourceMetadataUrl = resourceMetadataUrl))
    }
}

/** 标记认证环节抛出的异常，供版本探测识别。 */
internal suspend inline fun <T> authStep(crossinline block: suspend () -> T): T = try {
    block()
} catch (e: CancellationException) {
    throw e
} catch (e: Throwable) {
    throw kotlin.coroutines.coroutineContext[mcp4k.protocol.AuthSeam]?.mark(e) ?: e
}
