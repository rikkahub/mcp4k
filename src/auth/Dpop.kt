@file:OptIn(ExperimentalUuidApi::class)

package mcp4k.auth

import dev.whyoleg.cryptography.random.CryptographyRandom
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import io.ktor.http.Url
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import mcp4k.util.AtomicMap
import mcp4k.util.origin
import mcp4k.util.pathOrRoot
import kotlin.time.Clock
import kotlin.uuid.ExperimentalUuidApi

/**
 * DPoP 会话（RFC 9449）：令牌与私钥绑定，被窃取后无法单独使用。
 *
 * 密钥只存在于内存；进程重启后需要重新授权。
 */
class DpopSession private constructor(
    val algorithm: String,
    private val key: GeneratedKey,
    /** 公钥指纹，即令牌中 `cnf.jkt` 的值。 */
    val thumbprint: String,
) {
    private val nonces = AtomicMap<String, String>()

    val publicJwk: JsonObject get() = key.publicJwk

    /** 为一次请求生成证明。访问受保护资源时必须传入 [accessToken]。 */
    suspend fun buildProof(method: String, url: String, accessToken: String? = null): String {
        val target = Url(url)
        val claims = buildJsonObject {
            put("jti", CryptographyRandom.nextBytes(16).toBase64Url())
            put("htm", method.uppercase())
            put("htu", target.origin + target.pathOrRoot)
            put("iat", Clock.System.now().epochSeconds)
            accessToken?.let { put("ath", sha256(it.encodeToByteArray()).toBase64Url()) }
            nonces[target.origin]?.let { put("nonce", it) }
        }
        val header = buildJsonObject {
            put("alg", algorithm)
            put("typ", "dpop+jwt")
            put("jwk", publicJwk)
        }
        return signJwt(header, claims, key.signer)
    }

    internal fun observeNonce(headers: Headers, url: String) {
        headers["DPoP-Nonce"]?.let { nonces[Url(url).origin] = it }
    }

    companion object {
        /** @param algorithm ES256/384/512、RS256/384/512、PS256/384/512 或 EdDSA。 */
        suspend fun create(algorithm: String = "ES256"): DpopSession {
            val key = generateSigningKey(algorithm)
            return DpopSession(algorithm, key, jwkThumbprint(key.publicJwk))
        }
    }
}

internal fun isDpopNonceChallenge(status: Int, headers: Headers): Boolean {
    if (status != 401 || headers["DPoP-Nonce"] == null) return false
    val challenge = headers.getAll(HttpHeaders.WWWAuthenticate)?.joinToString(",").orEmpty()
    return Regex("(?:^|,)\\s*dpop(?:\\s|$|,)", RegexOption.IGNORE_CASE).containsMatchIn(challenge) &&
        challenge.contains("use_dpop_nonce", ignoreCase = true)
}
