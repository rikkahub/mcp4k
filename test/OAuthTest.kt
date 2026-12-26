package mcp4k

import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import mcp4k.auth.AuthorizationCallback
import mcp4k.auth.DpopSession
import mcp4k.auth.SigningKey
import mcp4k.auth.authorizationServerDiscoveryUrls
import mcp4k.auth.generateSigningKey
import mcp4k.auth.isResourceAllowed
import mcp4k.auth.jwkThumbprint
import mcp4k.auth.parseChallenge
import mcp4k.auth.requireSecureTokenEndpoint
import mcp4k.auth.signJwt
import mcp4k.auth.signerFor
import kotlin.io.encoding.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class OAuthTest {
    private fun decode(part: String): JsonObject =
        json(Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT).decode(part).decodeToString())

    @Test
    fun parsesChallenge() {
        val challenge = parseChallenge(
            headersOf("WWW-Authenticate", """Bearer realm="a, b", error="insufficient_scope", scope="x y", resource_metadata="https://h/.well-known/r""""),
        )
        assertEquals("insufficient_scope", challenge.error)
        assertEquals("x y", challenge.scope)
        assertEquals("https://h/.well-known/r", challenge.resourceMetadataUrl)
        assertNull(parseChallenge(headersOf("WWW-Authenticate", "Basic realm=\"x\"")).scope)
    }

    @Test
    fun parsesCallback() {
        val callback = AuthorizationCallback.parse("http://localhost:3000/cb?code=a%2Fb&state=s&iss=https%3A%2F%2Fas")
        assertEquals(listOf("a/b", "s", "https://as"), listOf(callback.code, callback.state, callback.iss))
        assertEquals("access_denied", AuthorizationCallback.parse("app://cb?error=access_denied").error)
    }

    @Test
    fun checksResourceBoundary() {
        assertTrue(isResourceAllowed("https://h/mcp/x", "https://h/mcp"))
        assertFalse(isResourceAllowed("https://h/mcp2", "https://h/mcp"))
        assertFalse(isResourceAllowed("https://evil/mcp", "https://h/mcp"))
    }

    @Test
    fun ordersDiscoveryUrls() {
        assertEquals(
            listOf(
                "https://as/.well-known/oauth-authorization-server/t",
                "https://as/.well-known/openid-configuration/t",
                "https://as/t/.well-known/openid-configuration",
            ),
            authorizationServerDiscoveryUrls("https://as/t"),
        )
    }

    @Test
    fun refusesInsecureTokenEndpoint() {
        requireSecureTokenEndpoint("http://localhost:1/token")
        assertFailsWith<Exception> { requireSecureTokenEndpoint("http://as.example/token") }
    }

    @Test
    fun buildsDpopProof() = runTest {
        val session = DpopSession.create()
        val parts = session.buildProof("post", "https://h/mcp?q=1#f", "token").split('.')
        val header = decode(parts[0])
        val claims = decode(parts[1])
        assertEquals("dpop+jwt", header["typ"]!!.jsonPrimitive.content)
        assertFalse("d" in header["jwk"]!!.jsonObject)
        assertEquals("POST", claims["htm"]!!.jsonPrimitive.content)
        assertEquals("https://h/mcp", claims["htu"]!!.jsonPrimitive.content)
        assertTrue("ath" in claims)
        assertNotEquals(parts[1], session.buildProof("post", "https://h/mcp", "token").split('.')[1])
    }

    /** RFC 7638 §3.1 的示例。 */
    @Test
    fun computesJwkThumbprint() = runTest {
        val n = "0vx7agoebGcQSuuPiLJXZptN9nndrQmbXEps2aiAFbWhM78LhWx4cbbfAAtVT86zwu1RK7aPFFxuhDR1L6tSoc_BJECPebWKRXjBZCiFV4n3oknjhMs" +
            "tn64tZ_2W-5JsGY4Hc5n9yBXArwl93lqt7_RN5w6Cf0h4QyQ5v-65YGjQR0_FDW2QvzqY368QQMicAtaSqzs8KJZgnYb9c7d0zgdAZHzu6qMQvRL5hajrn1n9" +
            "1CbOpbISD08qNLyrdkt-bFTWhAI4vMQFh6WeZu0fM4lFd2NcRwr3XPksINHaQ-G_xBniIqbw0Ls1jF44-csFCur-kEgU8awapJzKnqDKgw"
        assertEquals("NzbLsXh8uDCcd-6MNwXF4W_7noWXFZAfHkxZsRGC9Xs", jwkThumbprint(json("""{"kty":"RSA","n":"$n","e":"AQAB","alg":"RS256"}""")))
    }

    @Test
    fun signsWithSharedSecret() = runTest {
        val jwt = signJwt(json("""{"alg":"HS256"}"""), json("""{"a":1}"""), signerFor("HS256", SigningKey.Secret(ByteArray(32))))
        assertEquals(3, jwt.split('.').size)
    }

    @Test
    fun generatesKeysForEveryAlgorithm() = runTest {
        for (algorithm in listOf("ES256", "ES384", "EdDSA")) {
            assertTrue("kty" in generateSigningKey(algorithm).publicJwk, algorithm)
        }
        assertFailsWith<IllegalArgumentException> { generateSigningKey("none") }
    }

    /** RFC 7517 附录 A.2 的私钥。 */
    @Test
    fun importsPrivateJwk() = runTest {
        val jwk = json(
            """{"kty":"EC","crv":"P-256","x":"MKBCTNIcKUSDii11ySs3526iDZ8AiTo7Tu6KPAqv7D4",
            "y":"4Etl6SRW2YiLUrN5vfvVHuhp7x8PxltmWWlbbM4IFyM","d":"870MB6gfuTJ4HtUnUvYMyJpr5eUZNP4Bk43bVdj3eAE"}""",
        )
        assertEquals(64, signerFor("ES256", SigningKey.Jwk(jwk)).generateSignature(ByteArray(4)).size)
    }
}
