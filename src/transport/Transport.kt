package mcp4k.transport

import kotlinx.coroutines.Job
import mcp4k.types.JsonRpcMessage
import mcp4k.types.RequestId

/** 传输层回调。所有方法都可能在任意线程上被调用，实现不得阻塞。 */
interface TransportListener {
    fun onMessage(message: JsonRpcMessage)
    fun onError(error: Throwable)

    /** 连接结束时调用，且只调用一次。 */
    fun onClose()
}

enum class TransportKind { Stdio, Http }

data class TransportSendOptions(
    /** 该消息所关联的入站请求。 */
    val relatedRequestId: RequestId? = null,
    /** 携带时不发送消息，而是用它恢复之前中断的响应流。 */
    val resumptionToken: String? = null,
    val onResumptionToken: ((String) -> Unit)? = null,
    /** 附加 HTTP 头；保留的标准头与认证头会被忽略。 */
    val headers: Map<String, String> = emptyMap(),
    /** 被取消时应关闭该请求对应的流；仅 [Transport.hasPerRequestStream] 的传输需要处理。 */
    val requestJob: Job? = null,
    /** 该请求的流结束且不会再恢复时调用。 */
    val onStreamEnd: (() -> Unit)? = null,
) {
    companion object {
        val Default: TransportSendOptions = TransportSendOptions()
    }
}

/** 客户端与服务器之间收发 JSON-RPC 消息的通道，可自行实现以接入其他信道。 */
interface Transport {
    val kind: TransportKind get() = TransportKind.Http

    /** 每个请求是否独占一条底层流；为 true 时，2026-07-28 连接以关流代替取消通知。 */
    val hasPerRequestStream: Boolean get() = false

    val sessionId: String? get() = null

    suspend fun start(listener: TransportListener)

    /** 消息被对端接收后返回；响应经由 [TransportListener.onMessage] 送达。 */
    suspend fun send(message: JsonRpcMessage, options: TransportSendOptions = TransportSendOptions.Default)

    suspend fun close()

    fun setProtocolVersion(version: String) {}

    /**
     * 创建一个参数相同、仅用于版本探测的一次性传输。
     *
     * 有些 stdio 服务器收到 `initialize` 之前的任何请求都会直接退出，所以不能用正式连接去探测。
     * 返回 null 表示在原连接上探测。
     */
    fun createProbeSibling(): Transport? = null
}
