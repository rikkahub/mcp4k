package mcp4k.ext

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import mcp4k.client.StreamEnd
import mcp4k.client.StreamHandlers
import mcp4k.protocol.RequestOptions
import mcp4k.types.JsonRpcNotification
import mcp4k.types.McpException
import mcp4k.types.McpProtocol
import mcp4k.types.McpProtocolException
import mcp4k.types.McpSdkException
import mcp4k.types.SdkErrorCode
import mcp4k.util.EmptyJsonObject
import mcp4k.util.McpJson
import mcp4k.util.without
import kotlin.math.pow
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

@Serializable
internal data class PollEventsResult(
    val events: List<EventOccurrence>,
    val cursor: String? = null,
    val truncated: Boolean = false,
    val hasMore: Boolean = false,
    val nextPollMs: Long? = null,
)

internal class PollDriver(private val target: SubscriptionTarget, private val minInterval: Duration) : EventDriver {
    private val loop = SubscriptionLoop(target, DeliveryMode.Poll)
    private var nextPoll: Duration? = null
    private var truncating = false

    override suspend fun start() = loop.start { run() }
    override suspend fun stop() = loop.stop()

    private suspend fun run() {
        var failures = 0
        while (true) {
            loop.awaitRoom()
            val sent = loop.cursor
            val result = try {
                target.connection.request("events/poll", loop.params(), PollEventsResult.serializer(), target.mirror)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (!loop.recover(e)) loop.sleep(retryDelay(failures++))
                continue
            }
            failures = 0
            val taken = deliver(result)
            loop.subscribed()
            // 声称还有更多却没有任何进展时，不能紧接着再查
            if (!result.hasMore || !progressed(result, sent, taken)) {
                loop.sleep(if (result.hasMore) minInterval else maxOf(nextPoll ?: minInterval, minInterval))
            }
        }
    }

    private fun deliver(result: PollEventsResult): Boolean {
        nextPoll = result.nextPollMs?.milliseconds
        // 同一次截断可能跨越多页，只报告一次
        loop.succeeded(result.cursor, result.truncated && !truncating)
        truncating = result.truncated && result.hasMore
        val taken = result.events.count(target.sink::push) > 0
        loop.setCursor(result.cursor)
        return taken
    }

    private fun progressed(result: PollEventsResult, sent: String?, taken: Boolean): Boolean = when {
        result.truncated && result.events.isEmpty() -> false
        result.cursor == null -> taken
        else -> result.cursor != sent
    }

    private fun retryDelay(failures: Int): Duration {
        val base = maxOf(minInterval, nextPoll ?: minInterval)
        return maxOf(base, minOf(60.seconds, base * 2.0.pow(failures.coerceAtMost(16))))
    }
}

/** 推送流在首次激活前就失败；可以改用轮询。 */
internal class PushUnavailableException(name: String, cause: Throwable) :
    McpException("events/stream for '$name' failed before it became active; subscribing by poll instead", cause)

internal class PushDriver(private val target: SubscriptionTarget, private val canFallBack: Boolean) : EventDriver {
    @Serializable
    private class Active(val heartbeatMs: Long, val cursor: String? = null, val truncated: Boolean = false)

    @Serializable
    private class Heartbeat(val cursor: String? = null)

    @Serializable
    private class ErrorParams(val error: ErrorObject, @SerialName("_meta") val meta: JsonObject? = null)

    @Serializable
    private class ErrorObject(val code: Int, val message: String, val data: JsonElement? = null)

    private sealed interface Frame {
        class Notification(val value: JsonRpcNotification) : Frame
        class End(val value: StreamEnd) : Frame
    }

    /** 一条流的结束原因。 */
    private class Ending(val error: Throwable? = null, val paused: Boolean = false)

    private val connection = target.connection
    private val sink = target.sink
    private val loop = SubscriptionLoop(target, DeliveryMode.Push)
    private var attempt = 0
    private var mismatched = false

    /** 服务器承诺的心跳间隔；流尚未激活时为 null。 */
    private var heartbeat: Duration? = null
    private var activeSince: Instant? = null

    override suspend fun start() = loop.start { run() }
    override suspend fun stop() = loop.stop()

    private suspend fun run() {
        while (true) {
            val ending = open()
            val granted = heartbeat
            if (granted != null && connection.now() - activeSince!! >= minOf(granted, STABLE)) attempt = 0
            if (ending.paused) {
                sink.awaitRoom()
                continue
            }
            if (granted != null) loop.lapsed()
            val failure = ending.error ?: if (granted == null) {
                McpSdkException(SdkErrorCode.InvalidResult, "events/stream ended before it became active")
            } else {
                null
            }
            if (failure != null) recover(failure)
            loop.sleep(jitteredDelay(attempt++))
        }
    }

    private suspend fun recover(error: Throwable) {
        if (isHeaderMismatch(error) && !mismatched && connection.mirrorsHeaders) {
            // 参数头声明可能已变，刷新一次再试
            mismatched = true
            try {
                connection.list()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // 重试时会再次失败并按正常路径上报
            }
            return
        }
        val unavailable = error !is EventsException && !endsSubscription(error) && connection.closedErrorOf(error) == null
        if (canFallBack && loop.isFirst && unavailable) throw PushUnavailableException(target.options.name, error)
        loop.recover(error)
    }

    private suspend fun open(): Ending {
        heartbeat = null
        activeSince = null
        val frames = Channel<Frame>(Channel.UNLIMITED)
        val handlers = StreamHandlers(
            onNotification = {
                frames.trySend(Frame.Notification(it))
                true
            },
            onEnd = { frames.trySend(Frame.End(it)) },
        )
        val handle = try {
            connection.client.openStream("events/stream", loop.params(), handlers, connection.paramHeaders(target.mirror))
        } catch (e: McpException) {
            return Ending(e)
        }
        try {
            val early = withTimeoutOrNull(RequestOptions.DEFAULT_TIMEOUT) {
                while (heartbeat == null) onFrame(frames.receive())?.let { return@withTimeoutOrNull it }
                null
            }
            if (early != null) return early
            if (heartbeat == null) return Ending(McpSdkException(SdkErrorCode.RequestTimeout, "events/stream did not become active in time"))
            while (true) {
                // 连续错过三次心跳即认为连接已死
                val frame = withTimeoutOrNull(heartbeat!! * 3) { frames.receive() } ?: return Ending()
                onFrame(frame)?.let { return it }
            }
        } finally {
            handle.close()
        }
    }

    /** 返回非 null 表示这条流到此为止。 */
    private fun onFrame(frame: Frame): Ending? {
        val notification = when (frame) {
            is Frame.End -> return Ending((frame.value as? StreamEnd.Remote)?.error?.let(::eventsErrorOf))
            is Frame.Notification -> frame.value
        }
        when (notification.method) {
            "notifications/events/active" -> {
                val params = parse(notification, Active.serializer())?.takeIf { it.heartbeatMs >= 1 }
                    ?: return Ending(McpSdkException(SdkErrorCode.InvalidResult, "Invalid notifications/events/active params"))
                heartbeat = params.heartbeatMs.milliseconds
                if (activeSince == null) activeSince = connection.now()
                mismatched = false
                loop.succeeded(params.cursor, params.truncated)
                loop.setCursor(params.cursor)
                loop.subscribed()
            }
            "notifications/events/event" -> {
                val event = parse(notification, EventOccurrence.serializer()) ?: return null
                val before = loop.cursor
                sink.push(event.withoutStreamId())
                loop.setCursor(event.cursor)
                if (event.cursor == null) {
                    sink.dropOverflow(null)
                } else if (sink.isFull && event.cursor != before) {
                    // 有游标可续，断开流等收集者跟上，不会丢事件
                    return Ending(paused = true)
                }
            }
            "notifications/events/heartbeat" -> parse(notification, Heartbeat.serializer())?.let { loop.setCursor(it.cursor) }
            "notifications/events/error" -> parse(notification, ErrorParams.serializer())?.let { loop.retrying(it.error.toException()) }
            "notifications/events/terminated" -> parse(notification, ErrorParams.serializer())?.let { return Ending(it.error.toException()) }
        }
        return null
    }

    private fun ErrorObject.toException() = eventsErrorOf(McpProtocolException.from(code, message, data))

    private fun EventOccurrence.withoutStreamId() =
        if (meta == null) this else copy(meta = meta.without(McpProtocol.META_SUBSCRIPTION_ID).ifEmpty { null }?.let(::JsonObject))

    private fun <T> parse(notification: JsonRpcNotification, serializer: DeserializationStrategy<T>): T? = try {
        McpJson.decodeFromJsonElement(serializer, notification.params ?: EmptyJsonObject)
    } catch (e: SerializationException) {
        connection.report(McpException("Invalid ${notification.method} params: ${e.message}", e))
        null
    }

    private companion object {
        val STABLE = 5.seconds
    }
}
