package mcp4k.auth

import dev.whyoleg.cryptography.CryptographyAlgorithmId
import dev.whyoleg.cryptography.CryptographyProvider
import dev.whyoleg.cryptography.algorithms.Digest
import dev.whyoleg.cryptography.algorithms.EC
import dev.whyoleg.cryptography.algorithms.ECDSA
import dev.whyoleg.cryptography.algorithms.EdDSA
import dev.whyoleg.cryptography.algorithms.HMAC
import dev.whyoleg.cryptography.algorithms.RSA
import dev.whyoleg.cryptography.algorithms.SHA256
import dev.whyoleg.cryptography.algorithms.SHA384
import dev.whyoleg.cryptography.algorithms.SHA512
import dev.whyoleg.cryptography.operations.SignatureGenerator
import dev.whyoleg.cryptography.BinarySize.Companion.bits
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.io.encoding.Base64

private val base64Url = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT)

internal fun ByteArray.toBase64Url(): String = base64Url.encode(this)

private val provider get() = CryptographyProvider.Default

internal suspend fun sha256(bytes: ByteArray): ByteArray = provider.get(SHA256).hasher().hash(bytes)

/** 私钥来源。 */
sealed interface SigningKey {
    /** PKCS#8 格式的 PEM。 */
    class Pem(val pem: String) : SigningKey

    class Jwk(val jwk: JsonObject) : SigningKey

    /** HS256/384/512 使用的共享密钥。 */
    class Secret(val bytes: ByteArray) : SigningKey
}

private fun digestOf(algorithm: String): CryptographyAlgorithmId<Digest> = when (algorithm.takeLast(3)) {
    "256" -> SHA256
    "384" -> SHA384
    "512" -> SHA512
    else -> unsupported(algorithm)
}

private fun curveOf(algorithm: String): EC.Curve = when (algorithm) {
    "ES256" -> EC.Curve.P256
    "ES384" -> EC.Curve.P384
    "ES512" -> EC.Curve.P521
    else -> unsupported(algorithm)
}

private fun unsupported(algorithm: String): Nothing = throw IllegalArgumentException("Unsupported signing algorithm: $algorithm")

internal suspend fun signerFor(algorithm: String, key: SigningKey): SignatureGenerator = when (algorithm.take(2)) {
    "ES" -> {
        val decoder = provider.get(ECDSA).privateKeyDecoder(curveOf(algorithm))
        val privateKey = when (key) {
            is SigningKey.Pem -> decoder.decodeFromByteArray(EC.PrivateKey.Format.PEM, key.pem.encodeToByteArray())
            is SigningKey.Jwk -> decoder.decodeFromByteArray(EC.PrivateKey.Format.JWK, key.jwk.toString().encodeToByteArray())
            is SigningKey.Secret -> unsupported("$algorithm with a shared secret")
        }
        privateKey.signatureGenerator(digestOf(algorithm), ECDSA.SignatureFormat.RAW)
    }
    "RS" -> rsaKey(provider.get(RSA.PKCS1), algorithm, key).signatureGenerator()
    "PS" -> rsaKey(provider.get(RSA.PSS), algorithm, key).signatureGenerator()
    "Ed" -> {
        val decoder = provider.get(EdDSA).privateKeyDecoder(EdDSA.Curve.Ed25519)
        when (key) {
            is SigningKey.Pem -> decoder.decodeFromByteArray(EdDSA.PrivateKey.Format.PEM, key.pem.encodeToByteArray())
            is SigningKey.Jwk -> decoder.decodeFromByteArray(EdDSA.PrivateKey.Format.JWK, key.jwk.toString().encodeToByteArray())
            is SigningKey.Secret -> unsupported("$algorithm with a shared secret")
        }.signatureGenerator()
    }
    "HS" -> {
        val secret = key as? SigningKey.Secret ?: unsupported("$algorithm without a shared secret")
        provider.get(HMAC).keyDecoder(digestOf(algorithm)).decodeFromByteArray(HMAC.Key.Format.RAW, secret.bytes).signatureGenerator()
    }
    else -> unsupported(algorithm)
}

private suspend fun <K : RSA.PrivateKey<*>> rsaKey(rsa: RSA<*, K, *>, algorithm: String, key: SigningKey): K {
    val decoder = rsa.privateKeyDecoder(digestOf(algorithm))
    return when (key) {
        is SigningKey.Pem -> decoder.decodeFromByteArray(RSA.PrivateKey.Format.PEM, key.pem.encodeToByteArray())
        is SigningKey.Jwk -> decoder.decodeFromByteArray(RSA.PrivateKey.Format.JWK, key.jwk.toString().encodeToByteArray())
        is SigningKey.Secret -> unsupported("$algorithm with a shared secret")
    }
}

/** 生成紧凑序列化的 JWT。 */
internal suspend fun signJwt(header: JsonObject, claims: JsonObject, signer: SignatureGenerator): String {
    val input = header.toString().encodeToByteArray().toBase64Url() + "." + claims.toString().encodeToByteArray().toBase64Url()
    return input + "." + signer.generateSignature(input.encodeToByteArray()).toBase64Url()
}

internal class GeneratedKey(val signer: SignatureGenerator, val publicJwk: JsonObject)

internal suspend fun generateSigningKey(algorithm: String): GeneratedKey = when (algorithm.take(2)) {
    "ES" -> {
        val pair = provider.get(ECDSA).keyPairGenerator(curveOf(algorithm)).generateKey()
        // 0x04 || X || Y
        val point = pair.publicKey.encodeToByteArray(EC.PublicKey.Format.RAW)
        val size = (point.size - 1) / 2
        GeneratedKey(
            pair.privateKey.signatureGenerator(digestOf(algorithm), ECDSA.SignatureFormat.RAW),
            buildJsonObject {
                put("kty", "EC")
                put("crv", curveOf(algorithm).name)
                put("x", point.copyOfRange(1, 1 + size).toBase64Url())
                put("y", point.copyOfRange(1 + size, point.size).toBase64Url())
            },
        )
    }
    "RS" -> provider.get(RSA.PKCS1).keyPairGenerator(2048.bits, digestOf(algorithm)).generateKey()
        .let { GeneratedKey(it.privateKey.signatureGenerator(), rsaJwk(it.publicKey)) }
    "PS" -> provider.get(RSA.PSS).keyPairGenerator(2048.bits, digestOf(algorithm)).generateKey()
        .let { GeneratedKey(it.privateKey.signatureGenerator(), rsaJwk(it.publicKey)) }
    "Ed" -> {
        val pair = provider.get(EdDSA).keyPairGenerator(EdDSA.Curve.Ed25519).generateKey()
        GeneratedKey(
            pair.privateKey.signatureGenerator(),
            buildJsonObject {
                put("kty", "OKP")
                put("crv", "Ed25519")
                put("x", pair.publicKey.encodeToByteArray(EdDSA.PublicKey.Format.RAW).toBase64Url())
            },
        )
    }
    else -> unsupported(algorithm)
}

private suspend fun rsaJwk(key: RSA.PublicKey): JsonObject {
    // RSAPublicKey ::= SEQUENCE { modulus INTEGER, publicExponent INTEGER }
    val reader = DerReader(key.encodeToByteArray(RSA.PublicKey.Format.DER.PKCS1))
    reader.enter(0x30)
    return buildJsonObject {
        put("kty", "RSA")
        put("n", reader.unsignedInteger().toBase64Url())
        put("e", reader.unsignedInteger().toBase64Url())
    }
}

private class DerReader(private val bytes: ByteArray) {
    private var position = 0

    fun enter(tag: Int): Int {
        check(bytes[position++].toInt() and 0xFF == tag) { "Unexpected DER tag" }
        val first = bytes[position++].toInt() and 0xFF
        if (first < 0x80) return first
        var length = 0
        repeat(first and 0x7F) { length = (length shl 8) or (bytes[position++].toInt() and 0xFF) }
        return length
    }

    fun unsignedInteger(): ByteArray {
        val length = enter(0x02)
        val value = bytes.copyOfRange(position, position + length)
        position += length
        return if (value.size > 1 && value[0] == 0.toByte()) value.copyOfRange(1, value.size) else value
    }
}

/** JWK 指纹（RFC 7638）：只取必需成员，按字典序排列。 */
internal suspend fun jwkThumbprint(jwk: JsonObject): String {
    val required = when ((jwk["kty"] as? kotlinx.serialization.json.JsonPrimitive)?.content) {
        "EC" -> listOf("crv", "kty", "x", "y")
        "RSA" -> listOf("e", "kty", "n")
        else -> listOf("crv", "kty", "x")
    }
    return sha256(JsonObject(required.associateWith(jwk::getValue)).toString().encodeToByteArray()).toBase64Url()
}
