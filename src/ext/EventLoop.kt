package mcp4k.ext

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import mcp4k.auth.OAuthClientFlowException
import mcp4k.auth.OAuthErrorCode
import mcp4k.auth.OAuthException
import mcp4k.auth.UnauthorizedException
import mcp4k.types.JsonRpcError
import mcp4k.types.JsonRpcMessage
import mcp4k.types.McpException
import mcp4k.types.McpHttpException
import mcp4k.types.McpProtocolException
import mcp4k.types.McpSdkException
import mcp4k.types.ProtocolErrorCode
import mcp4k.types.SdkErrorCode
import mcp4k.util.numberOrNull
import kotlin.concurrent.Volatile
import kotlin.math.pow
import kotlin.random.Random
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/** 驱动把事件交给它。实现都运行在扩展的单线程调度器上，因此无需加锁。 */
internal interface EventSink {
    /** 积压过多，应暂停获取。 */
    val isFull: Boolean

    /** 返回 false 表示重复或订阅已结束。 */
    fun push(event: EventOccurrence): Boolean
    fun setCursor(cursor: String?)
    fun setDeliveryStatus(status: DeliveryStatus)
    fun fail(error: Throwable)
    fun gap(cursor: String?)

    /** 丢弃超出上限的最早事件，每次持续溢出只报告一次缺口。 */
    fun dropOverflow(cursor: String?)

    /** 等待积压降到一半以下。 */
    suspend fun awaitRoom()
}

internal class SubscriptionQueue(
    override val deliveryMode: DeliveryMode,
    private val options: EventSubscribeOptions,
    private val connection: EventsConnection,
) : EventSubscription, EventSink {
    private sealed interface Entry {
        class Event(val event: EventOccurrence) : Entry
        class Cursor(val cursor: String?) : Entry
    }

    private class Finish(val error: Throwable?)

    private val entries = ArrayDeque<Entry>()
    private val seen = LinkedHashSet<String>()
    private var queued = 0
    private var finish: Finish? = null
    private var dropping = false

    /** 最近一个事件已交给收集者，但还不知道是否处理完。 */
    private var holding = false
    private val changes = MutableStateFlow(0)

    @Volatile
    override var cursor: String? = options.cursor
        private set

    @Volatile
    override var deliveryStatus: DeliveryStatus? = null
        private set

    var onClose: (suspend () -> Unit)? = null

    override val isFull: Boolean get() = queued >= MAX_QUEUED

    override fun push(event: EventOccurrence): Boolean {
        if (finish != null || !seen.add(event.eventId)) return false
        if (seen.size > DEDUPE_WINDOW) seen.remove(seen.first())
        entries += Entry.Event(event)
        queued++
        changed()
        return true
    }

    override fun setCursor(cursor: String?) {
        if (finish != null) return
        if (entries.isEmpty() && !holding) {
            this.cursor = cursor
            return
        }
        if (entries.lastOrNull() is Entry.Cursor) entries.removeLast()
        entries += Entry.Cursor(cursor)
    }

    override fun setDeliveryStatus(status: DeliveryStatus) {
        deliveryStatus = status
    }

    override fun fail(error: Throwable) = finishWith(Finish(error))

    private fun finishWith(result: Finish) {
        if (finish != null) return
        finish = result
        changed()
    }

    override fun gap(cursor: String?) {
        try {
            options.onGap?.invoke(cursor)
        } catch (e: Exception) {
            connection.report(e)
        }
    }

    override fun dropOverflow(cursor: String?) {
        if (queued <= MAX_QUEUED) return
        while (queued > MAX_QUEUED) {
            entries.removeAt(entries.indexOfFirst { it is Entry.Event })
            queued--
            while (entries.size > 1 && entries[0] is Entry.Cursor && entries[1] is Entry.Cursor) entries.removeFirst()
        }
        if (dropping) return
        dropping = true
        gap(cursor)
        connection.scope.launch {
            awaitRoom()
            dropping = false
        }
    }

    override suspend fun awaitRoom() {
        changes.first { queued <= MAX_QUEUED / 2 || finish != null }
    }

    private fun changed() = changes.update { it + 1 }

    override val events: Flow<EventOccurrence> = flow {
        while (true) emit(withContext(connection.dispatcher) { next() } ?: break)
    }

    private suspend fun next(): EventOccurrence? {
        holding = false
        while (true) {
            when (val entry = entries.removeFirstOrNull()) {
                is Entry.Cursor -> cursor = entry.cursor
                is Entry.Event -> {
                    holding = true
                    queued--
                    changed()
                    return entry.event
                }
                null -> {
                    finish?.let { result ->
                        result.error?.let { throw it }
                        return null
                    }
                    changes.first { entries.isNotEmpty() || finish != null }
                }
            }
        }
    }

    override suspend fun close(): Unit = withContext(connection.dispatcher) {
        entries.clear()
        queued = 0
        // 已失败的订阅在关闭后也应正常结束
        finish = Finish(null)
        changed()
        onClose?.also { onClose = null }?.invoke()
    }

    private companion object {
        const val DEDUPE_WINDOW = 1000
        const val MAX_QUEUED = 1000
    }
}

/** 一次订阅所需的全部上下文。 */
internal class SubscriptionTarget(
    val options: EventSubscribeOptions,
    val sink: EventSink,
    val connection: EventsConnection,
    /** 早于该时刻的事件不需要补发。 */
    val floor: Instant?,
) {
    val mirror = ParamMirror(options.name, options.arguments)
}

internal interface EventDriver {
    /** 首次订阅成功后返回，之后在后台继续。 */
    suspend fun start()
    suspend fun stop()
}

/** 各投递方式共用的重试、恢复与游标管理。 */
internal class SubscriptionLoop(private val target: SubscriptionTarget, private val mode: DeliveryMode) {
    private val connection = target.connection
    private val sink = target.sink
    private val ready = CompletableDeferred<Unit>()
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private var job: Job? = null

    var cursor: String? = target.options.cursor
        private set

    /** 还没有成功过；此时明确的拒绝会直接抛给调用方。 */
    var isFirst = true
        private set
    var isEnded = false
        private set

    private var schemaChanged = false
    private var notFound = false

    /** 曾从"现在"重新开始，下次成功时要报告缺口。 */
    private var reset = false

    suspend fun start(onDisconnected: () -> Unit = {}, run: suspend CoroutineScope.() -> Unit) {
        val registration = connection.onClose {
            isEnded = true
            onDisconnected()
            job?.cancel()
            fail(connectionClosed())
        }
        val running = connection.scope.launch {
            try {
                run()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                isEnded = true
                fail(e)
            }
        }
        job = running
        running.invokeOnCompletion {
            registration.remove()
            ready.completeExceptionally(it ?: connectionClosed())
        }
        ready.await()
    }

    suspend fun stop() {
        isEnded = true
        job?.cancel()
        job?.join()
    }

    private fun fail(error: Throwable) {
        ready.completeExceptionally(error)
        sink.fail(error)
    }

    fun subscribed() {
        isFirst = false
        ready.complete(Unit)
    }

    fun succeeded(cursor: String?, truncated: Boolean) {
        val wasReset = reset
        schemaChanged = false
        notFound = false
        reset = false
        if (wasReset || truncated && cursor != null) sink.gap(cursor)
    }

    fun setCursor(value: String?) {
        cursor = value
        sink.setCursor(value)
    }

    /** 投递中断；没有游标可续时，期间的事件就丢失了。 */
    fun lapsed() {
        if (cursor == null) reset = true
    }

    /** 可被 [wakeUp] 提前唤醒。 */
    suspend fun sleep(duration: Duration) {
        wake.tryReceive()
        withTimeoutOrNull(duration.coerceAtMost(MAX_DELAY)) { wake.receive() }
    }

    fun wakeUp() {
        wake.trySend(Unit)
    }

    suspend fun awaitRoom() {
        if (!sink.isFull) return
        if (cursor == null) sink.gap(null)
        sink.awaitRoom()
    }

    /** 订阅参数；`cursor` 即使为 null 也必须发送。 */
    fun params(extra: Map<String, JsonObject> = emptyMap()): JsonObject = buildJsonObject {
        put("name", target.options.name)
        target.options.arguments?.let { put("arguments", it) }
        extra.forEach { (key, value) -> put(key, value) }
        put("cursor", cursor?.let(::JsonPrimitive) ?: JsonNull)
        target.floor?.let { put("maxAgeMs", (connection.now() - it).inWholeMilliseconds.coerceAtLeast(0)) }
    }

    /**
     * 决定失败后如何继续。不可恢复时抛出异常。
     *
     * @return true 表示应立即重试，false 表示等待一段时间后重试。
     */
    suspend fun recover(error: Throwable): Boolean {
        connection.closedErrorOf(error)?.let { throw it }
        if (isFirst) return recoverFirst(error)
        val events = error as? EventsException
        val relist = when {
            endsSubscription(error) || isHeaderMismatch(error) -> throw error
            events == null || events.isVerificationLimit() -> false
            events.kind == EventsErrorKind.NotFound || events.isSchemaChange() -> true
            else -> throw error
        }
        if (!relist) {
            retrying(error)
            return false
        }
        val offered = stillOffered()
        if (offered == false) throw error
        if (events!!.isSchemaChange()) {
            if (schemaChanged && cursor != null) restartFromNow()
            schemaChanged = true
        } else if (offered == true) {
            // 列表里有却连续两次说找不到，不再相信会恢复
            if (notFound) throw error
            notFound = true
            retrying(error)
        }
        return false
    }

    private suspend fun recoverFirst(error: Throwable): Boolean {
        if (error is EventsException && error.isSchemaChange() && cursor != null) {
            try {
                requireOffered()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (refusesSubscription(e)) throw e
                restartFromNow()
                subscribed()
                retrying(e)
                return false
            }
            restartFromNow()
            return true
        }
        if (refusesSubscription(error)) throw error
        lapsed()
        subscribed()
        retrying(error)
        return false
    }

    private fun restartFromNow() {
        cursor = null
        reset = true
    }

    private suspend fun requireOffered() {
        try {
            connection.list()
        } catch (e: Exception) {
            throw connection.closedErrorOf(e) ?: e
        }
        val name = target.options.name
        val descriptor = connection.descriptor(name) ?: throw eventNotFound()
        if (mode !in descriptor.delivery) throw NoCompatibleDeliveryModeException(name, descriptor.delivery, listOf(mode))
    }

    /** null 表示暂时无法得知。 */
    private suspend fun stillOffered(): Boolean? {
        try {
            connection.list()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (endsSubscription(e)) throw e
            return null
        }
        return connection.descriptor(target.options.name)?.delivery?.contains(mode) == true
    }

    // ---- 重试报告：首次立即上报，之后每分钟汇总一次 ----

    private var suppressed = 0
    private var lastSuppressed: Throwable? = null
    private var reporting: Job? = null

    fun retrying(error: Throwable) {
        if (isEnded) return
        if (reporting?.isActive == true) {
            suppressed++
            lastSuppressed = error
            return
        }
        val subject = "${mode.name.lowercase()} subscription to '${target.options.name}'"
        connection.report(McpException("$subject failed and is retried: ${error.message}", error))
        reporting = connection.scope.launch {
            do {
                delay(60.seconds)
                val count = suppressed
                val latest = lastSuppressed
                suppressed = 0
                lastSuppressed = null
                if (count > 0 && !isEnded) {
                    connection.report(McpException("$subject: $count more retried failures since the last report, the latest: ${latest?.message}", latest))
                }
            } while (count > 0 && !isEnded)
        }
        job?.invokeOnCompletion { reporting?.cancel() }
    }

    companion object {
        private val MAX_DELAY = Int.MAX_VALUE.milliseconds
    }
}

internal fun eventNotFound() =
    EventsException(EventsErrorKind.NotFound, "Event type not found", buildJsonObject { put("kind", "event") })

internal fun connectionClosed(cause: Throwable? = null) = McpSdkException(SdkErrorCode.ConnectionClosed, "Connection closed", cause = cause)

internal fun jitteredDelay(attempt: Int): Duration = minOf(30.seconds, 1.seconds * 2.0.pow(attempt.coerceAtMost(10))) * Random.nextDouble()

internal fun isHeaderMismatch(error: Throwable) = error is McpProtocolException && error.code == ProtocolErrorCode.HEADER_MISMATCH

private fun isAuthFailure(error: Throwable) = error is UnauthorizedException || error is OAuthClientFlowException || error is OAuthException ||
    error is McpHttpException && (error.code == SdkErrorCode.HttpAuthentication || error.code == SdkErrorCode.HttpForbidden)

private val transientOAuthErrors = setOf(OAuthErrorCode.SERVER_ERROR, "temporarily_unavailable", "too_many_requests")

/** 重试也不可能成功的错误。 */
internal fun endsSubscription(error: Throwable): Boolean = when {
    isAuthFailure(error) -> error !is OAuthException || error.code !in transientOAuthErrors
    error is McpProtocolException -> error.code == ProtocolErrorCode.METHOD_NOT_FOUND || error.code == ProtocolErrorCode.INVALID_PARAMS
    error is McpHttpException && error.status == 404 -> try {
        (JsonRpcMessage.parse(error.body.orEmpty()) as? JsonRpcError)?.code == ProtocolErrorCode.METHOD_NOT_FOUND
    } catch (_: SerializationException) {
        false
    }
    else -> false
}

/** 首次订阅时应直接告诉调用方、而不是默默重试的错误。 */
internal fun refusesSubscription(error: Throwable): Boolean = when {
    isAuthFailure(error) || endsSubscription(error) || isHeaderMismatch(error) -> true
    error is McpHttpException -> error.status < 500 && error.status != 429
    error is EventsException -> !error.isVerificationLimit()
    else -> error is McpSdkException
}

internal fun retryAfterOf(error: Throwable): Duration? =
    (error as? EventsException)?.takeIf { it.isVerificationLimit() }?.dataField("retryAfterMs").numberOrNull?.takeIf { it >= 0 }?.milliseconds


internal val systemNow: () -> Instant = { Clock.System.now() }
