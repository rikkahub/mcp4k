package mcp4k.auth

import io.ktor.client.HttpClient
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.Url
import kotlinx.serialization.DeserializationStrategy
import mcp4k.transport.HttpReply
import mcp4k.transport.fetch
import mcp4k.types.McpException
import mcp4k.types.McpProtocol
import mcp4k.util.McpJson
import mcp4k.util.origin
import mcp4k.util.parseAbsoluteUrl
import mcp4k.util.pathOrRoot
import mcp4k.util.requireAbsoluteUrl

/** `WWW-Authenticate` 头中与 MCP 相关的参数。 */
data class AuthChallenge(
    val resourceMetadataUrl: String? = null,
    val scope: String? = null,
    val error: String? = null,
    val errorDescription: String? = null,
)

fun parseChallenge(headers: Headers): AuthChallenge {
    val header = headers[HttpHeaders.WWWAuthenticate] ?: return AuthChallenge()
    val scheme = header.substringBefore(' ').lowercase()
    if (scheme != "bearer" && scheme != "dpop") return AuthChallenge()
    fun field(name: String): String? =
        Regex("(?:^|[\\s,])$name=(?:\"([^\"]+)\"|([^\\s,]+))").find(header)?.let { match ->
            match.groupValues[1].ifEmpty { match.groupValues[2] }.ifEmpty { null }
        }
    return AuthChallenge(
        resourceMetadataUrl = field("resource_metadata")?.takeIf { parseAbsoluteUrl(it) != null },
        scope = field("scope"),
        error = field("error"),
        errorDescription = field("error_description"),
    )
}

/** 服务器没有提供可用的元数据；与网络故障区分开，前者可以回退。 */
internal class MetadataUnavailableException(message: String, cause: Throwable? = null) : McpException(message, cause)

private fun <T> decodeMetadata(reply: HttpReply, serializer: DeserializationStrategy<T>): T = try {
    McpJson.decodeFromString(serializer, reply.body)
} catch (e: IllegalArgumentException) {
    throw MetadataUnavailableException("Malformed OAuth metadata at ${reply.url}: ${e.message}", e)
}

private suspend fun HttpClient.getMetadata(url: String): HttpReply = fetch(Url(url), HttpMethod.Get) {
    headers[HttpHeaders.Accept] = "application/json"
    headers["MCP-Protocol-Version"] = McpProtocol.LATEST_LEGACY_VERSION
}

/** 获取受保护资源元数据；先尝试带路径的 well-known 地址，再回退到根。 */
suspend fun discoverProtectedResourceMetadata(
    serverUrl: String,
    httpClient: HttpClient,
    resourceMetadataUrl: String? = null,
): ProtectedResourceMetadata {
    val reply = if (resourceMetadataUrl != null) {
        httpClient.getMetadata(resourceMetadataUrl)
    } else {
        val server = requireAbsoluteUrl(serverUrl, "serverUrl")
        val wellKnown = "${server.origin}/.well-known/oauth-protected-resource"
        val path = server.pathOrRoot
        val query = server.encodedQuery.let { if (it.isEmpty()) "" else "?$it" }
        val first = httpClient.getMetadata(wellKnown + path.removeSuffix("/") + query)
        val fallback = path != "/" && !first.isSuccess && (first.status < 500 || first.status == 502)
        if (fallback) httpClient.getMetadata(wellKnown) else first
    }
    if (reply.status == 404) {
        throw MetadataUnavailableException("Resource server does not implement OAuth 2.0 Protected Resource Metadata")
    }
    if (!reply.isSuccess) {
        throw MetadataUnavailableException("HTTP ${reply.status} while loading OAuth protected resource metadata")
    }
    val metadata = decodeMetadata(reply, ProtectedResourceMetadata.serializer())
    val urls = metadata.authorizationServers.orEmpty() + metadata.resource
    urls.firstOrNull { parseAbsoluteUrl(it) == null }?.let {
        throw MetadataUnavailableException("Invalid URL in protected resource metadata: $it")
    }
    return metadata
}

internal fun authorizationServerDiscoveryUrls(authorizationServerUrl: String): List<String> {
    val url = requireAbsoluteUrl(authorizationServerUrl, "authorizationServerUrl")
    val origin = url.origin
    val path = url.pathOrRoot.removeSuffix("/")
    if (path.isEmpty()) {
        return listOf("$origin/.well-known/oauth-authorization-server", "$origin/.well-known/openid-configuration")
    }
    return listOf(
        "$origin/.well-known/oauth-authorization-server$path",
        "$origin/.well-known/openid-configuration$path",
        "$origin$path/.well-known/openid-configuration",
    )
}

/** 依次尝试 RFC 8414 与 OpenID Connect 的发现地址；都不存在时返回 null。 */
suspend fun discoverAuthorizationServerMetadata(
    authorizationServerUrl: String,
    httpClient: HttpClient,
    skipIssuerValidation: Boolean = false,
): AuthorizationServerMetadata? {
    for (url in authorizationServerDiscoveryUrls(authorizationServerUrl)) {
        val reply = httpClient.getMetadata(url)
        if (!reply.isSuccess) {
            if (reply.status < 500 || reply.status == 502) continue
            throw OAuthClientFlowException("HTTP ${reply.status} while loading authorization server metadata from $url")
        }
        val metadata = try {
            decodeMetadata(reply, AuthorizationServerMetadata.serializer())
        } catch (e: MetadataUnavailableException) {
            throw OAuthClientFlowException(e.message.orEmpty(), e)
        }
        listOfNotNull(metadata.authorizationEndpoint, metadata.tokenEndpoint, metadata.registrationEndpoint).forEach {
            if (parseAbsoluteUrl(it) == null) throw OAuthClientFlowException("Invalid endpoint URL in authorization server metadata: $it")
        }
        val matches = metadata.issuer == authorizationServerUrl ||
            authorizationServerUrl.endsWith("/") && metadata.issuer == authorizationServerUrl.dropLast(1)
        if (!skipIssuerValidation && !matches) {
            throw IssuerMismatchException("authorization server metadata (RFC 8414 §3.3)", authorizationServerUrl, metadata.issuer)
        }
        return metadata
    }
    return null
}

/** 由 MCP 服务器地址找到授权服务器；服务器没有资源元数据时，按旧规范把其自身的源当作授权服务器。 */
suspend fun discoverOAuthServer(
    serverUrl: String,
    httpClient: HttpClient,
    resourceMetadataUrl: String? = null,
    skipIssuerValidation: Boolean = false,
): OAuthDiscoveryState {
    val resource = tryResourceMetadata(serverUrl, httpClient, resourceMetadataUrl)
    val server = resource?.authorizationServers?.firstOrNull() ?: "${requireAbsoluteUrl(serverUrl, "serverUrl").origin}/"
    return OAuthDiscoveryState(
        authorizationServerUrl = server,
        authorizationServerMetadata = discoverAuthorizationServerMetadata(server, httpClient, skipIssuerValidation),
        resourceMetadata = resource,
        resourceMetadataUrl = resourceMetadataUrl,
    )
}

internal suspend fun tryResourceMetadata(
    serverUrl: String,
    httpClient: HttpClient,
    resourceMetadataUrl: String?,
): ProtectedResourceMetadata? = try {
    discoverProtectedResourceMetadata(serverUrl, httpClient, resourceMetadataUrl)
} catch (_: MetadataUnavailableException) {
    null
}
