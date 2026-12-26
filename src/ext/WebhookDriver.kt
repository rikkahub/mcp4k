package mcp4k.ext

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import mcp4k.types.McpException
import mcp4k.types.McpProtocolException
import mcp4k.types.McpSdkException
import mcp4k.types.SdkErrorCode
import mcp4k.util.EmptyJsonObject
import kotlin.time.Duration
import kotlin.time.Instant

data class WebhookOptions(
    /** 服务器回调的公开 https 地址，应用需把收到的请求交给 [EventsExtension.handleWebhook]。 */
    val url: String,
    /** 自定义密钥来源；每个订阅必须使用不同的密钥。 */
    val secretProvider: (() -> String)? = null,
)

/** 服务器按 (名称, 参数, 地址) 识别 webhook 订阅，因此相同的本地订阅共用一个。 */
internal class WebhookSubscriptions(
    private val options: WebhookOptions,
    private val receiver: WebhookReceiver,
    private val minInterval: Duration,
) {
    private val open = HashMap<String, SharedWebhook>()
    private val stopping = HashMap<String, Deferred<Unit>>()

    fun driver(target: SubscriptionTarget): EventDriver {
        val key = canonicalJson(JsonArray(listOf(JsonPrimitive(target.options.name), target.options.arguments ?: EmptyJsonObject)))
        val shared = open.getOrPut(key) {
            SharedWebhook(target, options, receiver, minInterval, after = stopping[key]) { shared, stop ->
                if (open[key] !== shared) return@SharedWebhook
                open -= key
                // 必须等上一个订阅退订完成，否则迟到的退订会取消新订阅
                if (stop != null) {
                    stopping[key] = stop
                    stop.invokeOnCompletion { target.connection.scope.launch { if (stopping[key] === stop) stopping -= key } }
                }
            }
        }
        return shared.join(target)
    }
}

private class SharedWebhook(
    private val first: SubscriptionTarget,
    options: WebhookOptions,
    receiver: WebhookReceiver,
    minInterval: Duration,
    private val after: Deferred<Unit>?,
    private val onClosed: (SharedWebhook, stopping: Deferred<Unit>?) -> Unit,
) : EventSink {
    private val members = LinkedHashSet<SubscriptionTarget>()
    private var cursor: String? = first.options.cursor
    private var status: DeliveryStatus? = null
    private var started: CompletableDeferred<Unit>? = null
    private val driver = WebhookDriver(SubscriptionTarget(first.options, this, first.connection, first.floor), options, receiver, minInterval)

    fun join(target: SubscriptionTarget): EventDriver {
        val isLate = members.isNotEmpty()
        val joinedAt = cursor
        members += target
        return object : EventDriver {
            override suspend fun start() {
                awaitStarted()
                if (!isLate) return
                // 共用的订阅不会为后来者回放历史
                val own = target.options.cursor
                if (own != null && own != joinedAt) target.sink.gap(cursor)
                target.sink.setCursor(cursor)
                status?.let(target.sink::setDeliveryStatus)
            }

            override suspend fun stop() {
                if (!members.remove(target) || members.isNotEmpty()) return
                val stopping = first.connection.scope.async(start = CoroutineStart.UNDISPATCHED) { driver.stop() }
                onClosed(this@SharedWebhook, stopping)
                stopping.await()
            }
        }
    }

    private suspend fun awaitStarted() {
        val current = started ?: CompletableDeferred<Unit>().also { result ->
            started = result
            // 不属于任何一个成员：先加入者中途取消不应影响其他成员
            first.connection.scope.launch {
                try {
                    after?.await()
                    driver.start()
                    result.complete(Unit)
                } catch (e: Throwable) {
                    result.completeExceptionally(e)
                }
            }
        }
        current.await()
    }

    override val isFull: Boolean get() = members.isNotEmpty() && members.all { it.sink.isFull }

    override fun push(event: EventOccurrence): Boolean {
        var taken = false
        for (member in members) {
            taken = member.sink.push(event) || taken
            member.sink.dropOverflow(event.cursor)
        }
        return taken
    }

    override fun setCursor(cursor: String?) {
        this.cursor = cursor
        members.forEach { it.sink.setCursor(cursor) }
    }

    override fun setDeliveryStatus(status: DeliveryStatus) {
        this.status = status
        members.forEach { it.sink.setDeliveryStatus(status) }
    }

    override fun fail(error: Throwable) {
        onClosed(this, null)
        members.forEach { it.sink.fail(error) }
    }

    override fun gap(cursor: String?) = members.forEach { it.sink.gap(cursor) }
    override fun dropOverflow(cursor: String?) = Unit

    override suspend fun awaitRoom(): Unit = coroutineScope {
        val waits = members.map { async { it.sink.awaitRoom() } }
        if (waits.isEmpty()) return@coroutineScope
        select { waits.forEach { wait -> wait.onAwait {} } }
        waits.forEach { it.cancel() }
    }
}

@Serializable
internal class SubscribeEventsResult(
    val id: String,
    /** null 表示永不过期。 */
    val refreshBefore: String? = null,
    val cursor: String? = null,
    val truncated: Boolean = false,
    val deliveryStatus: DeliveryStatus? = null,
)

private class WebhookDriver(
    private val target: SubscriptionTarget,
    private val options: WebhookOptions,
    private val receiver: WebhookReceiver,
    private val minInterval: Duration,
) : EventDriver, WebhookSink {
    private val connection = target.connection
    private val sink = target.sink
    private val loop = SubscriptionLoop(target, DeliveryMode.Webhook)
    private val secret = options.secretProvider?.invoke() ?: generateWebhookSecret()

    private var pending: WebhookReceiver.Pending? = null
    private var id: String? = null

    /** 服务器端订阅仍然有效，关闭时需要退订。 */
    private var live = false

    /** 服务器通过 webhook 告知订阅已终止，尚未处理。 */
    private var terminated: McpProtocolException? = null

    /** 正在恢复的错误；同一次终止可能既由响应又由 webhook 送达。 */
    private var recovering: Throwable? = null
    private var attempt = 0
    private var grantEnds: Instant? = null
    private var serverEnded = false
    private var refusing = false

    init {
        requireNotNull(parseWebhookSecret(secret)) {
            "webhook.secretProvider must return a Standard Webhooks secret: whsec_ and base64 of 24 to 64 bytes"
        }
    }

    override suspend fun start() {
        require(!receiver.holds(secret)) { "webhook.secretProvider must return a secret no other open subscription uses" }
        pending = receiver.registerPending(secret, ::bind)
        loop.start(onDisconnected = ::release) { run() }
    }

    override suspend fun stop() {
        loop.stop()
        if (live) {
            try {
                val params = buildJsonObject {
                    put("name", target.options.name)
                    target.options.arguments?.let { put("arguments", it) }
                    put("delivery", buildJsonObject { put("url", options.url) })
                }
                connection.request("events/unsubscribe", params, JsonObject.serializer(), target.mirror)
            } catch (e: McpException) {
                connection.report(e) // 退订失败不影响本地关闭，订阅到期后会自行失效
            }
        }
        release()
    }

    private fun release() {
        live = false
        pending?.let(receiver::withdraw)
        id?.let { receiver.forget(it, this) }
        id = null
    }

    private suspend fun run() {
        try {
            while (true) {
                var error = subscribeUntilFailure()
                while (true) {
                    recovering = error
                    loop.recover(error)
                    var ended = takeTerminated()
                    if (ended == null) {
                        loop.sleep(retryAfterOf(error) ?: jitteredDelay(attempt++))
                        ended = takeTerminated()
                    }
                    error = ended ?: break
                }
            }
        } catch (e: CancellationException) {
            throw e // stop() 负责退订
        } catch (e: Exception) {
            release()
            throw e
        }
    }

    /** 订阅并在到期前续订，直到失败或被服务器终止。 */
    private suspend fun subscribeUntilFailure(): Throwable {
        while (true) {
            val sentAt = connection.now()
            val previous = recovering
            recovering = null
            val delivery = buildJsonObject {
                put("mode", "webhook")
                put("url", options.url)
                put("secret", secret)
            }
            val result = try {
                connection.request("events/subscribe", loop.params(mapOf("delivery" to delivery)), SubscribeEventsResult.serializer(), target.mirror)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (terminated?.isSameAs(previous) == true) takeTerminated()
                return e
            }
            val expiresAt = result.refreshBefore?.let {
                Instant.parseOrNull(it) ?: return McpSdkException(SdkErrorCode.InvalidResult, "Invalid refreshBefore: $it")
            }
            val lapsed = serverEnded || grantEnds.let { it != null && sentAt >= it }
            if (lapsed && !refusing) loop.lapsed()
            serverEnded = false
            grantEnds = expiresAt?.takeIf { it > connection.now() }
            accept(result)
            if (terminated == null) loop.sleep(if (expiresAt == null) Duration.INFINITE else refreshDelay(expiresAt - connection.now()))
            takeTerminated()?.let { return it }
        }
    }

    private fun accept(result: SubscribeEventsResult) {
        attempt = 0
        live = true
        bind(result.id)
        pending?.let(receiver::withdraw)
        result.deliveryStatus?.let(sink::setDeliveryStatus)
        loop.succeeded(result.cursor, result.truncated)
        loop.setCursor(result.cursor)
        loop.subscribed()
    }

    private fun bind(id: String) {
        this.id = id
        receiver.bind(id, secret, this)
    }

    private fun takeTerminated(): McpProtocolException? {
        val error = terminated ?: return null
        terminated = null
        live = false
        serverEnded = true
        return error.takeUnless { it.isSameAs(recovering) }
    }

    private fun refreshDelay(remaining: Duration): Duration {
        val early = remaining * REFRESH_AT
        val delay = maxOf(minInterval, early)
        return if (remaining.isPositive() && delay >= remaining) early else delay
    }

    private fun McpProtocolException.isSameAs(other: Throwable?) = other is McpProtocolException && code == other.code &&
        message == other.message && canonicalJson(data ?: JsonNull) == canonicalJson(other.data ?: JsonNull)

    // ---- 来自 webhook ----

    override fun refuses(): Boolean {
        if (!sink.isFull) return false
        if (loop.cursor == null && !refusing) {
            refusing = true
            sink.gap(null)
            connection.scope.launch {
                sink.awaitRoom()
                refusing = false
            }
        }
        return true
    }

    override fun event(event: EventOccurrence) {
        if (loop.isEnded) return
        sink.push(event)
        loop.setCursor(event.cursor)
    }

    override fun gap(cursor: String?) {
        if (loop.isEnded) return
        if (cursor != null) sink.gap(cursor)
        loop.setCursor(cursor)
    }

    override fun terminated(error: McpProtocolException) {
        if (loop.isEnded) return
        terminated = error
        if (error.isSameAs(recovering)) takeTerminated() else loop.wakeUp()
    }

    private companion object {
        const val REFRESH_AT = 0.75
    }
}
