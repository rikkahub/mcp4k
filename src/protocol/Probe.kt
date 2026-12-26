@file:OptIn(ExperimentalAtomicApi::class)

package mcp4k.protocol

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import mcp4k.auth.OAuthClientFlowException
import mcp4k.auth.OAuthException
import mcp4k.auth.UnauthorizedException
import mcp4k.transport.Transport
import mcp4k.transport.TransportKind
import mcp4k.transport.TransportListener
import mcp4k.transport.TransportSendOptions
import mcp4k.types.DiscoverResult
import mcp4k.types.JsonRpcError
import mcp4k.types.JsonRpcMessage
import mcp4k.types.JsonRpcRequest
import mcp4k.types.JsonRpcResponse
import mcp4k.types.JsonRpcResult
import mcp4k.types.McpHttpException
import mcp4k.types.McpProtocol
import mcp4k.types.McpSdkException
import mcp4k.types.ProtocolErrorCode
import mcp4k.types.RequestId
import mcp4k.types.SdkErrorCode
import mcp4k.types.UnsupportedProtocolVersionException
import mcp4k.util.McpJson
import mcp4k.util.arrayOrNull
import mcp4k.util.numberOrNull
import mcp4k.util.objectOrNull
import mcp4k.util.stringOrNull
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration

/**
 * 记录从认证环节（读取 token、`onUnauthorized`、权限提升）抛出的异常。
 *
 * 认证失败不能作为协议代际的判据，必须原样抛给调用方，所以探测需要把它和普通网络错误区分开。
 */
internal class AuthSeam : AbstractCoroutineContextElement(AuthSeam) {
    companion object Key : CoroutineContext.Key<AuthSeam>

    private val escaped = AtomicReference<Throwable?>(null)

    fun <T : Throwable> mark(error: T): T = error.also { escaped.store(it) }

    fun isMarked(error: Throwable): Boolean = escaped.load() === error
}

private sealed interface ProbeReply {
    data class Response(val response: JsonRpcResponse) : ProbeReply
    data class SendFailed(val error: Throwable, val fromAuth: Boolean) : ProbeReply
    data object Closed : ProbeReply
    data object Timeout : ProbeReply
}

/** 握手之前 `server/discover` 的收发窗口。 */
internal class ProbeExchange {
    private val current = AtomicReference<Pair<RequestId, CompletableDeferred<ProbeReply>>?>(null)
    private val closed = AtomicBoolean(false)
    private var counter = 0

    fun onMessage(message: JsonRpcMessage) {
        val (id, reply) = current.load() ?: return
        if (message is JsonRpcResponse && message.id == id) reply.complete(ProbeReply.Response(message))
    }

    fun onClosed() {
        closed.store(true)
        current.load()?.second?.complete(ProbeReply.Closed)
    }

    private suspend fun exchange(transport: Transport, params: JsonObject, timeout: Duration): ProbeReply {
        val id = RequestId("server-discover-probe-${++counter}")
        val reply = CompletableDeferred<ProbeReply>()
        current.store(id to reply)
        if (closed.load()) return ProbeReply.Closed
        val seam = AuthSeam()
        val requestJob = Job()
        try {
            return withTimeoutOrNull(timeout) {
                coroutineScope {
                    val sender = launch(seam) {
                        try {
                            transport.send(JsonRpcRequest(id, "server/discover", params), TransportSendOptions(requestJob = requestJob))
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Throwable) {
                            reply.complete(ProbeReply.SendFailed(e, seam.isMarked(e)))
                        }
                    }
                    reply.await().also { sender.cancel() }
                }
            } ?: ProbeReply.Timeout
        } finally {
            current.store(null)
            if (reply.isCompleted) requestJob.complete() else requestJob.cancel()
        }
    }

    suspend fun negotiate(transport: Transport, plan: ProbePlan): ProbeResult {
        var requested = plan.modernVersions.first()
        var correctiveUsed = false
        var retries = plan.maxRetries
        while (true) {
            val reply = exchange(transport, plan.envelope(requested), plan.timeout)
            if (reply is ProbeReply.Timeout && retries > 0) {
                retries--
                continue
            }
            when (val verdict = classify(reply, plan, transport.kind, requested)) {
                is Verdict.Modern -> return ProbeResult.Modern(verdict.version, verdict.discover, verdict.raw)
                is Verdict.Corrective -> {
                    if (correctiveUsed) throw verdict.error
                    correctiveUsed = true
                    requested = verdict.version
                }
                is Verdict.Failed -> throw verdict.error
                Verdict.Legacy -> {
                    rejectLegacyIfImpossible(plan, closed = reply is ProbeReply.Closed)
                    return ProbeResult.Legacy
                }
            }
        }
    }

    private fun rejectLegacyIfImpossible(plan: ProbePlan, closed: Boolean) {
        val cause = if (closed) "the connection closed during the server/discover probe" else null
        val reason = when {
            plan.pinned != null ->
                "${cause ?: "the server did not offer pinned protocol version ${plan.pinned} via server/discover"} (no fallback in pin mode)"
            !plan.fallbackAvailable ->
                "${cause ?: "the server gave no modern evidence"} and this client supports no " +
                    "pre-${McpProtocol.FIRST_MODERN_VERSION} protocol version to fall back to"
            closed && !plan.disposable -> cause!!
            else -> return
        }
        throw negotiationFailed("Version negotiation failed: $reason")
    }

    private sealed interface Verdict {
        data class Modern(val version: String, val discover: DiscoverResult, val raw: JsonObject) : Verdict
        data class Corrective(val version: String, val error: UnsupportedProtocolVersionException) : Verdict
        data class Failed(val error: Throwable) : Verdict
        data object Legacy : Verdict
    }

    private fun classify(reply: ProbeReply, plan: ProbePlan, kind: TransportKind, requested: String): Verdict = when (reply) {
        is ProbeReply.Response -> when (val response = reply.response) {
            is JsonRpcResult -> classifyResult(response.result, plan, requested)
            is JsonRpcError -> classifyRpcError(response.code, response.message, response.data, plan, requested)
        }
        is ProbeReply.SendFailed -> classifySendFailure(reply, plan, requested)
        ProbeReply.Closed ->
            if (kind == TransportKind.Stdio) Verdict.Legacy
            else Verdict.Failed(negotiationFailed("Version negotiation probe failed: connection closed during the probe"))
        // stdio 上沉默的服务器就是旧服务器；HTTP 上沉默则是故障，不能误报为旧服务器
        ProbeReply.Timeout ->
            if (kind == TransportKind.Stdio) Verdict.Legacy
            else Verdict.Failed(
                RequestTimeoutException("Version negotiation probe timed out after ${plan.timeout}", plan.timeout.inWholeMilliseconds),
            )
    }

    private fun classifyResult(result: JsonObject, plan: ProbePlan, requested: String): Verdict {
        val discover = try {
            McpJson.decodeFromJsonElement(DiscoverResult.serializer(), result)
        } catch (_: IllegalArgumentException) {
            return Verdict.Legacy
        }
        val mutual = plan.modernVersions.firstOrNull { it in discover.supportedVersions }
        return when {
            mutual != null -> Verdict.Modern(mutual, discover, result)
            plan.fallbackAvailable -> Verdict.Legacy
            else -> Verdict.Failed(UnsupportedProtocolVersionException(discover.supportedVersions, requested))
        }
    }

    private fun classifyRpcError(code: Int, message: String, data: JsonElement?, plan: ProbePlan, requested: String): Verdict {
        if (code != ProtocolErrorCode.UNSUPPORTED_PROTOCOL_VERSION) return Verdict.Legacy
        val body = data.objectOrNull
        val supported = body?.get("supported").arrayOrNull?.map { it.stringOrNull ?: return Verdict.Legacy }
        if (supported.isNullOrEmpty()) return Verdict.Legacy
        val error = UnsupportedProtocolVersionException(supported, body?.get("requested").stringOrNull ?: requested, message)
        val modern = supported.filter(McpProtocol::isModern)
        val mutual = plan.modernVersions.firstOrNull { it in modern }
        return when {
            mutual != null -> Verdict.Corrective(mutual, error)
            modern.isNotEmpty() || !plan.fallbackAvailable -> Verdict.Failed(error)
            else -> Verdict.Legacy
        }
    }

    private fun classifySendFailure(reply: ProbeReply.SendFailed, plan: ProbePlan, requested: String): Verdict {
        val error = reply.error
        return when {
            reply.fromAuth || error is UnauthorizedException || error is OAuthException || error is OAuthClientFlowException ->
                Verdict.Failed(error)
            error is McpHttpException -> classifyHttpError(error, plan, requested)
            error is SerializationException || (error as? McpSdkException)?.code == SdkErrorCode.HttpUnexpectedContent ->
                Verdict.Failed(
                    negotiationFailed("Version negotiation probe failed: the server answered with an unusable reply (${error.message})", error),
                )
            else -> Verdict.Failed(negotiationFailed("Version negotiation probe failed: ${error.message}", error))
        }
    }

    private fun classifyHttpError(error: McpHttpException, plan: ProbePlan, requested: String): Verdict {
        val status = error.status
        if (status == 401 || status == 403) {
            val (code, reason) = if (status == 401) {
                SdkErrorCode.HttpAuthentication to "the server requires authorization (HTTP 401)"
            } else {
                SdkErrorCode.HttpForbidden to "the server denied access (HTTP 403)"
            }
            return Verdict.Failed(
                McpHttpException(code, "Version negotiation failed: $reason", status, error.statusText, error.body, error),
            )
        }
        if (status >= 500) {
            return Verdict.Failed(
                McpHttpException(
                    SdkErrorCode.EraNegotiationFailed,
                    "Version negotiation failed: the server answered the probe with HTTP $status",
                    status, error.statusText, error.body, error,
                ),
            )
        }
        val rpc = try {
            error.body?.let { McpJson.parseToJsonElement(it) }.objectOrNull?.get("error").objectOrNull
        } catch (_: SerializationException) {
            null
        }
        val code = rpc?.get("code").numberOrNull?.toInt() ?: return Verdict.Legacy
        return classifyRpcError(code, rpc?.get("message").stringOrNull ?: "", rpc?.get("data"), plan, requested)
    }
}

internal fun negotiationFailed(message: String, cause: Throwable? = null) =
    McpSdkException(SdkErrorCode.EraNegotiationFailed, message, cause = cause)

internal class ProbePlan(
    val modernVersions: List<String>,
    /** 非 null 表示 pin 模式。 */
    val pinned: String?,
    val fallbackAvailable: Boolean,
    val timeout: Duration,
    val maxRetries: Int,
    /** 在一次性的旁路连接上探测，连接被关闭不影响正式连接。 */
    val disposable: Boolean,
    private val metaFor: (version: String) -> JsonObject,
) {
    fun envelope(version: String): JsonObject = buildJsonObject { put("_meta", metaFor(version)) }
}

internal sealed interface ProbeResult {
    data class Modern(val version: String, val discover: DiscoverResult, val raw: JsonObject) : ProbeResult
    data object Legacy : ProbeResult
}

/** 在旁路传输上完成探测并销毁它。 */
internal suspend fun negotiateViaSibling(sibling: Transport, plan: ProbePlan): ProbeResult {
    val probe = ProbeExchange()
    try {
        sibling.start(object : TransportListener {
            override fun onMessage(message: JsonRpcMessage) = probe.onMessage(message)
            override fun onError(error: Throwable) = Unit
            override fun onClose() = probe.onClosed()
        })
        return probe.negotiate(sibling, plan)
    } finally {
        kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
            try {
                sibling.close()
            } catch (_: Exception) {
                // 旁路连接用完即弃，关闭失败不影响正式连接
            }
        }
    }
}
