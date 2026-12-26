package mcp4k.transport

import kotlinx.coroutines.CompletableDeferred
import mcp4k.types.JsonRpcMessage
import mcp4k.types.McpSdkException
import mcp4k.types.SdkErrorCode

/** 进程内传输，主要用于测试。 */
class InMemoryTransport private constructor() : Transport {
    private lateinit var peer: InMemoryTransport
    private val started = CompletableDeferred<TransportListener>()
    private val closed = CompletableDeferred<Unit>()

    override suspend fun start(listener: TransportListener) {
        check(started.complete(listener)) { "InMemoryTransport already started" }
    }

    /** 对端尚未启动时会挂起，直到它启动或关闭。 */
    override suspend fun send(message: JsonRpcMessage, options: TransportSendOptions) {
        if (closed.isCompleted || peer.closed.isCompleted) throw McpSdkException(SdkErrorCode.NotConnected, "Not connected")
        peer.started.await().onMessage(message)
    }

    override suspend fun close() {
        if (!closed.complete(Unit)) return
        started.completeExceptionally(McpSdkException(SdkErrorCode.NotConnected, "Not connected"))
        peer.close()
        if (!started.isCancelled) started.await().onClose()
    }

    companion object {
        /** 创建互相连通的一对传输。 */
        fun createLinkedPair(): Pair<InMemoryTransport, InMemoryTransport> {
            val a = InMemoryTransport()
            val b = InMemoryTransport()
            a.peer = b
            b.peer = a
            return a to b
        }
    }
}
