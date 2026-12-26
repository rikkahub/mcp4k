package mcp4k.ext

import dev.whyoleg.cryptography.random.CryptographyRandom
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import mcp4k.auth.SigningKey
import mcp4k.auth.signerFor
import mcp4k.types.McpProtocolException
import mcp4k.util.McpJson
import mcp4k.util.decodeUtf8OrNull
import mcp4k.util.objectOrNull
import mcp4k.util.stringOrNull
import kotlin.io.encoding.Base64
import kotlin.math.abs
import kotlin.time.Clock
import kotlin.time.Instant

/** 从应用的 HTTP 服务器转交过来的 webhook 请求。 */
class WebhookRequest(
    val method: String,
    val headers: Headers,
    /** 原始请求体，不能经过解析或重新编码。 */
    val body: ByteArray,
)

/** 应用应原样返回给服务器的响应。 */
class WebhookResponse(val status: Int, val headers: Map<String, String> = emptyMap(), val body: String? = null)

/** 校验 webhook 签名所需的密钥来源。 */
interface WebhookSecrets {
    /** 该订阅的有效密钥（轮换期间可有多个）；null 表示不认识该订阅。 */
    suspend fun forSubscription(id: String): List<String>?

    /** 已发出订阅请求但还不知道订阅 id 的密钥。 */
    suspend fun pending(): List<String>
}

sealed interface VerifiedWebhook {
    data class Event(val subscriptionId: String, val webhookId: String, val event: EventOccurrence) : VerifiedWebhook
    data class Gap(val subscriptionId: String, val webhookId: String, val cursor: String?) : VerifiedWebhook
    data class Terminated(val subscriptionId: String, val webhookId: String, val error: McpProtocolException) : VerifiedWebhook

    /** 服务器在确认回调地址的归属，返回 [response] 即可。 */
    class Verification(val subscriptionId: String, val secret: String, val response: WebhookResponse) : VerifiedWebhook

    /** 签名无效或请求不合规，返回 [response] 即可。 */
    class Rejected(val response: WebhookResponse) : VerifiedWebhook
}

private const val SECRET_PREFIX = "whsec_"
private const val MAX_BODY_BYTES = 262_144
private const val TIMESTAMP_TOLERANCE_SECONDS = 300L

/** 生成 Standard Webhooks 格式的密钥。 */
fun generateWebhookSecret(): String = SECRET_PREFIX + Base64.encode(CryptographyRandom.nextBytes(32))

/** 不是合法密钥（whsec_ 加 24 至 64 字节的 Base64）时返回 null。 */
internal fun parseWebhookSecret(secret: String): ByteArray? {
    if (!secret.startsWith(SECRET_PREFIX)) return null
    return try {
        Base64.decode(secret.removePrefix(SECRET_PREFIX)).takeIf { it.size in 24..64 }
    } catch (_: IllegalArgumentException) {
        null
    }
}

internal suspend fun signWebhook(secret: String, webhookId: String, timestamp: Long, body: ByteArray): String {
    val key = requireNotNull(parseWebhookSecret(secret)) { "Not a Standard Webhooks secret (whsec_ and base64 of 24 to 64 bytes)" }
    val content = "$webhookId.$timestamp.".encodeToByteArray() + body
    return "v1," + Base64.encode(signerFor("HS256", SigningKey.Secret(key)).generateSignature(content))
}

/** 耗时与内容无关，避免泄露签名。 */
private fun constantTimeEquals(a: String, b: String): Boolean {
    if (a.length != b.length) return false
    var difference = 0
    for (i in a.indices) difference = difference or (a[i].code xor b[i].code)
    return difference == 0
}

/** 校验 webhook 请求的时间戳与签名并解析内容。使用 [EventsExtension.handleWebhook] 时无需调用。 */
suspend fun verifyWebhookRequest(request: WebhookRequest, secrets: WebhookSecrets, now: Instant = Clock.System.now()): VerifiedWebhook {
    fun rejected(status: Int, headers: Map<String, String> = emptyMap()) = VerifiedWebhook.Rejected(WebhookResponse(status, headers))

    if (!request.method.equals("POST", ignoreCase = true)) return rejected(405, mapOf(HttpHeaders.Allow to "POST"))
    val webhookId = request.headers["webhook-id"] ?: return rejected(400)
    val signature = request.headers["webhook-signature"] ?: return rejected(400)
    val subscriptionId = request.headers["X-MCP-Subscription-Id"] ?: return rejected(400)
    val timestamp = request.headers["webhook-timestamp"]?.takeIf { text -> text.all { it in '0'..'9' } }?.toLongOrNull() ?: return rejected(400)
    if (abs(now.epochSeconds - timestamp) > TIMESTAMP_TOLERANCE_SECONDS) return rejected(400)
    if (request.body.size > MAX_BODY_BYTES) return rejected(413)
    val body = try {
        request.body.decodeUtf8OrNull()?.let(McpJson::parseToJsonElement).objectOrNull
    } catch (_: SerializationException) {
        null
    } ?: return rejected(400)

    val received = signature.split(' ')
    suspend fun signer(candidates: List<String>): String? = candidates.find { secret ->
        val expected = signWebhook(secret, webhookId, timestamp, request.body)
        received.any { constantTimeEquals(it, expected) }
    }

    val type = body["type"]
    if (type.stringOrNull == "verification") {
        val challenge = body["challenge"].stringOrNull ?: return rejected(400)
        val secret = signer(secrets.forSubscription(subscriptionId).orEmpty()) ?: signer(secrets.pending()) ?: return rejected(401)
        val answer = buildJsonObject { put("challenge", challenge) }.toString()
        return VerifiedWebhook.Verification(
            subscriptionId, secret, WebhookResponse(200, mapOf(HttpHeaders.ContentType to "application/json"), answer),
        )
    }
    val own = secrets.forSubscription(subscriptionId) ?: return rejected(503)
    if (signer(own) == null) return rejected(401)
    return try {
        when {
            type == null ->
                VerifiedWebhook.Event(subscriptionId, webhookId, McpJson.decodeFromJsonElement(EventOccurrence.serializer(), body))
            type.stringOrNull == "gap" -> VerifiedWebhook.Gap(subscriptionId, webhookId, body["cursor"].stringOrNull)
            type.stringOrNull == "terminated" -> {
                val error = terminationOf(body) ?: return rejected(400)
                VerifiedWebhook.Terminated(subscriptionId, webhookId, error)
            }
            else -> rejected(400)
        }
    } catch (_: SerializationException) {
        rejected(400)
    }
}

private fun terminationOf(body: JsonObject): McpProtocolException? {
    val error = body["error"].objectOrNull ?: return null
    val code = (error["code"] as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull ?: return null
    val message = error["message"].stringOrNull ?: return null
    return eventsErrorOf(McpProtocolException.from(code, message, error["data"])) as McpProtocolException
}

internal interface WebhookSink {
    /** 积压过多，应让服务器稍后重发。 */
    fun refuses(): Boolean
    fun event(event: EventOccurrence)
    fun gap(cursor: String?)
    fun terminated(error: McpProtocolException)
}

/** 把 webhook 请求分派给对应订阅。所有方法都在扩展的单线程调度器上调用。 */
internal class WebhookReceiver(private val now: () -> Instant) {
    class Pending(val secret: String, val onBind: (id: String) -> Unit)
    private class Bound(val secret: String, val sink: WebhookSink?)

    private val pending = LinkedHashSet<Pending>()
    private val bound = HashMap<String, Bound>()
    private val seen = LinkedHashSet<String>()

    private val secrets = object : WebhookSecrets {
        override suspend fun forSubscription(id: String) = bound[id]?.let { listOf(it.secret) }
        override suspend fun pending() = pending.map { it.secret }
    }

    fun holds(secret: String): Boolean {
        val key = parseWebhookSecret(secret)
        return (pending.map { it.secret } + bound.values.map { it.secret }).any { parseWebhookSecret(it).contentEquals(key) }
    }

    /** 服务器可能在订阅响应返回之前就来验证回调地址。 */
    fun registerPending(secret: String, onBind: (String) -> Unit): Pending = Pending(secret, onBind).also { pending += it }

    fun withdraw(entry: Pending) {
        pending -= entry
    }

    fun bind(id: String, secret: String, sink: WebhookSink) {
        bound[id] = Bound(secret, sink)
    }

    fun forget(id: String, sink: WebhookSink) {
        if (bound[id]?.sink === sink) bound -= id
    }

    suspend fun handle(request: WebhookRequest): WebhookResponse {
        val verified = verifyWebhookRequest(request, secrets, now())
        val (subscriptionId, webhookId) = when (verified) {
            is VerifiedWebhook.Rejected -> return verified.response
            is VerifiedWebhook.Verification -> return verification(verified)
            is VerifiedWebhook.Event -> verified.subscriptionId to verified.webhookId
            is VerifiedWebhook.Gap -> verified.subscriptionId to verified.webhookId
            is VerifiedWebhook.Terminated -> verified.subscriptionId to verified.webhookId
        }
        val sink = bound[subscriptionId]?.sink ?: return WebhookResponse(503)
        if (webhookId in seen) return WebhookResponse(200)
        if (verified is VerifiedWebhook.Event && sink.refuses()) return WebhookResponse(503)
        seen += webhookId
        if (seen.size > DEDUPE_WINDOW) seen.remove(seen.first())
        when (verified) {
            is VerifiedWebhook.Event -> sink.event(verified.event)
            is VerifiedWebhook.Gap -> sink.gap(verified.cursor)
            is VerifiedWebhook.Terminated -> sink.terminated(verified.error)
        }
        return WebhookResponse(200)
    }

    private fun verification(request: VerifiedWebhook.Verification): WebhookResponse {
        val id = request.subscriptionId
        if (bound[id]?.secret == request.secret) return request.response
        val entry = pending.find { it.secret == request.secret } ?: return WebhookResponse(401)
        pending -= entry
        bound[id] = Bound(request.secret, bound[id]?.sink)
        entry.onBind(id)
        return request.response
    }

    private companion object {
        const val DEDUPE_WINDOW = 1000
    }
}
