@file:OptIn(ExperimentalCoroutinesApi::class)

package mcp4k

import io.ktor.http.headersOf
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import mcp4k.client.ClientOptions
import mcp4k.ext.DeliveryMode
import mcp4k.ext.EventSubscribeOptions
import mcp4k.ext.EventsErrorKind
import mcp4k.ext.EventsException
import mcp4k.ext.EventsExtension
import mcp4k.ext.WebhookOptions
import mcp4k.ext.WebhookRequest
import mcp4k.ext.generateWebhookSecret
import mcp4k.ext.signWebhook
import mcp4k.types.McpProtocol
import mcp4k.types.McpProtocolException
import mcp4k.types.McpSdkException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

class EventsTest {
    private val epoch = Instant.parse("2026-12-01T00:00:00Z")
    private fun TestScope.now() = epoch + currentTime.milliseconds

    private fun event(id: String, cursor: String?) =
        """{"eventId":"$id","name":"e","timestamp":"2026-12-01T00:00:00Z","data":{},"cursor":${cursor?.let { "\"$it\"" }}}"""

    private suspend fun TestScope.start(delivery: String, webhook: WebhookOptions? = null): Pair<FakeServer, EventsExtension> {
        val server = FakeServer(backgroundScope, """{"extensions":{"${EventsExtension.ID}":{}}}""").apply { supportModern() }
        server.on("events/list") {
            json("""{"resultType":"complete","events":[{"name":"e","delivery":$delivery,"inputSchema":{},"payloadSchema":{}}]}""")
        }
        val events = EventsExtension(webhook, 1.seconds) { now() }
        server.connect(testClient(backgroundScope, ClientOptions(extensions = listOf(events)), modern = true))
        return server to events
    }

    @Test
    fun pollAdvancesCursorOnlyAfterProcessing() = runTest {
        val (server, events) = start("""["poll"]""")
        server.on("events/poll") { request ->
            when (request.params!!["cursor"]) {
                JsonNull -> json("""{"resultType":"complete","events":[],"cursor":"c0","nextPollMs":2000}""")
                else -> json("""{"resultType":"complete","events":[${event("1", "c1")},${event("1", "c1")},${event("2", "c2")}],"cursor":"c2"}""")
            }
        }
        val subscription = events.subscribe(EventSubscribeOptions("e"))
        assertEquals("c0", subscription.cursor)
        val seen = mutableListOf<Pair<String, String?>>()
        backgroundScope.launch { subscription.events.collect { seen += it.eventId to subscription.cursor } }
        advanceTimeBy(1.seconds)
        assertEquals(1, server.count("events/poll"))
        advanceTimeBy(1.seconds + 1.milliseconds)
        assertEquals(listOf<Pair<String, String?>>("1" to "c0", "2" to "c0"), seen)
        assertEquals("c2", subscription.cursor)
        subscription.close()
        val polls = server.count("events/poll")
        advanceTimeBy(60.seconds)
        assertEquals(polls, server.count("events/poll"))
    }

    /** `hasMore` 立即续查；`nextPollMs` 要遵守，但不能低于下限；截断后从新游标继续并报告缺口。 */
    @Test
    fun pollPacing() = runTest {
        val (server, events) = start("""["poll"]""")
        val times = mutableListOf<Long>()
        val cursors = mutableListOf<String>()
        server.on("events/poll") { request ->
            times += currentTime
            cursors += request.params!!["cursor"].toString()
            when (times.size) {
                1 -> json("""{"resultType":"complete","events":[${event("1", "a")}],"cursor":"a","hasMore":true,"nextPollMs":3000}""")
                2 -> json("""{"resultType":"complete","events":[],"cursor":"b","nextPollMs":2000}""")
                3 -> json("""{"resultType":"complete","events":[],"cursor":"c","nextPollMs":0}""")
                4 -> json("""{"resultType":"complete","events":[],"cursor":"fresh","truncated":true,"nextPollMs":0}""")
                // 声称还有更多却毫无进展，不能变成忙循环
                else -> json("""{"resultType":"complete","events":[],"cursor":"fresh","hasMore":true}""")
            }
        }
        val gaps = mutableListOf<String?>()
        val subscription = events.subscribe(EventSubscribeOptions("e", onGap = { gaps += it }))
        advanceTimeBy(6.seconds + 1.milliseconds)
        assertEquals(listOf(0L, 0, 2000, 3000, 4000, 5000, 6000), times)
        assertEquals(listOf("null", "\"a\"", "\"b\"", "\"c\"", "\"fresh\""), cursors.take(5))
        assertEquals(listOf<String?>("fresh"), gaps)
        subscription.close()
    }

    @Test
    fun slowCollectorPausesPolling() = runTest {
        val (server, events) = start("""["poll"]""")
        server.on("events/poll") {
            val page = server.count("events/poll")
            val items = (0 until 600).joinToString(",") { event("$page-$it", "$page") }
            json("""{"resultType":"complete","events":[$items],"cursor":"$page","hasMore":true}""")
        }
        val subscription = events.subscribe(EventSubscribeOptions("e"))
        advanceTimeBy(60.seconds)
        assertEquals(2, server.count("events/poll"))
        assertEquals(1200, subscription.events.take(1200).toList().distinctBy { it.eventId }.size)
        runCurrent()
        assertTrue(server.count("events/poll") > 2)
        subscription.close()
    }

    @Test
    fun firstRefusalReachesCallerButLaterFailuresRetry() = runTest {
        val (server, events) = start("""["poll"]""")
        var failure: McpProtocolException? = EventsException(EventsErrorKind.Forbidden, "no")
        server.on("events/poll") {
            failure?.let { throw it }
            json("""{"resultType":"complete","events":[${event("1", null)}]}""")
        }
        assertEquals(EventsErrorKind.Forbidden, assertFailsWith<EventsException> { events.subscribe(EventSubscribeOptions("e")) }.kind)
        assertEquals(EventsErrorKind.NotFound, assertFailsWith<EventsException> { events.subscribe(EventSubscribeOptions("zzz")) }.kind)

        failure = null
        val subscription = events.subscribe(EventSubscribeOptions("e"))
        subscription.events.first()
        failure = McpProtocolException(-32603, "temporary")
        advanceTimeBy(10.seconds)
        failure = null
        val before = server.count("events/poll")
        advanceTimeBy(60.seconds)
        assertTrue(server.count("events/poll") > before)
        failure = EventsException(EventsErrorKind.Forbidden, "revoked")
        assertFailsWith<EventsException> { subscription.events.collect {} }
    }

    @Test
    fun pushReconnectsWithCursor() = runTest {
        val (server, events) = start("""["push"]""")
        server.on("events/stream") { request ->
            val meta = """"_meta":{"${McpProtocol.META_SUBSCRIPTION_ID}":${request.id.json}}"""
            val first = server.count("events/stream") == 1
            server.notify("notifications/events/active", """{"heartbeatMs":1000,"cursor":"${if (first) "a" else "b"}",$meta}""")
            val id = if (first) "1" else "2"
            server.notify("notifications/events/event", event(id, "b$id").dropLast(1) + ",$meta}")
            null // 之后不再发心跳
        }
        val subscription = events.subscribe(EventSubscribeOptions("e"))
        val received = async { subscription.events.take(2).toList() }
        assertEquals(listOf("1", "2"), received.await().map { it.eventId })
        assertTrue(received.await().all { it.meta == null })
        assertEquals("b1", server.requests.filter { it.method == "events/stream" }[1].params!!["cursor"]!!.jsonPrimitive.content)
        subscription.close()
    }

    @Test
    fun pushFallsBackToPoll() = runTest {
        val (server, events) = start("""["push","poll"]""")
        server.on("events/stream") { json("""{"resultType":"complete"}""") }
        server.on("events/poll") { json("""{"resultType":"complete","events":[]}""") }
        assertEquals(DeliveryMode.Poll, events.subscribe(EventSubscribeOptions("e")).deliveryMode)
    }

    @Test
    fun disconnectEndsSubscription() = runTest {
        val (server, events) = start("""["poll"]""")
        server.on("events/poll") { json("""{"resultType":"complete","events":[]}""") }
        val subscription = events.subscribe(EventSubscribeOptions("e"))
        server.disconnect()
        assertFailsWith<McpSdkException> { subscription.events.collect {} }
        subscription.close()
    }

    @Test
    fun webhookVerifiesRefreshesAndUnsubscribes() = runTest {
        val secret = generateWebhookSecret()
        val (server, events) = start("""["webhook","poll"]""", WebhookOptions("https://app.example/hook") { secret })
        suspend fun deliver(id: String, body: String, signWith: String = secret, at: Long = now().epochSeconds): Int {
            val bytes = body.encodeToByteArray()
            val headers = headersOf(
                "webhook-id" to listOf(id), "webhook-timestamp" to listOf("$at"), "X-MCP-Subscription-Id" to listOf("s1"),
                "webhook-signature" to listOf("v1,bogus " + signWebhook(signWith, id, at, bytes)),
            )
            return events.handleWebhook(WebhookRequest("POST", headers, bytes)).status
        }
        server.on("events/subscribe") {
            // 服务器在应答之前就验证回调地址
            if (server.count("events/subscribe") == 1) assertEquals(200, deliver("v", """{"type":"verification","challenge":"c"}"""))
            json("""{"resultType":"complete","id":"s1","refreshBefore":"${now() + 100.seconds}","cursor":"c0"}""")
        }
        server.on("events/unsubscribe") { json("""{"resultType":"complete"}""") }

        val gaps = mutableListOf<String?>()
        val subscription = events.subscribe(EventSubscribeOptions("e", onGap = { gaps += it }))
        val twin = events.subscribe(EventSubscribeOptions("e"))
        assertEquals(DeliveryMode.Webhook, subscription.deliveryMode)
        assertEquals(1, server.count("events/subscribe"))
        assertEquals(secret, server.last("events/subscribe").params!!["delivery"]!!.jsonObject["secret"]!!.jsonPrimitive.content)

        assertEquals(200, deliver("m1", event("1", "c1")))
        assertEquals(200, deliver("m1", event("1", "c1")))
        assertEquals(401, deliver("m2", event("2", "c2"), signWith = generateWebhookSecret()))
        assertEquals(400, deliver("m2", event("2", "c2"), at = now().epochSeconds - 301))
        assertEquals(200, deliver("g", """{"type":"gap","cursor":"c9"}"""))
        assertEquals(listOf<String?>("c9"), gaps)
        assertEquals("1", subscription.events.first().eventId)
        assertEquals("1", twin.events.first().eventId)

        advanceTimeBy(74.seconds)
        assertEquals(1, server.count("events/subscribe"))
        advanceTimeBy(2.seconds)
        assertEquals(2, server.count("events/subscribe"))

        twin.close()
        assertEquals(0, server.count("events/unsubscribe"))
        subscription.close()
        runCurrent()
        assertEquals(1, server.count("events/unsubscribe"))
        assertEquals(503, deliver("m3", event("3", "c3")))
    }

    /** Standard Webhooks 规范给出的示例向量。 */
    @Test
    fun webhookSignatureMatchesReference() = runTest {
        val signature = signWebhook(
            "whsec_MfKQ9r8GKYqrTwjUPD8ILPZIo2LaLaSw", "msg_p5jXN8AQM9LWM0D4loKWxJek", 1614265330,
            """{"test": 2432232314}""".encodeToByteArray(),
        )
        assertEquals("v1,g0hM9SsE+OTPJTGt/tmIKtSyZlE3uFJELVlNIOLJ1OE=", signature)
    }
}
