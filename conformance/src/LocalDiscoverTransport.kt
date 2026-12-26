package mcp4k.conformance

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import mcp4k.transport.Transport
import mcp4k.transport.TransportListener
import mcp4k.transport.TransportSendOptions
import mcp4k.types.JsonRpcMessage
import mcp4k.types.JsonRpcRequest
import mcp4k.types.JsonRpcResult

/** 部分场景的模拟服务器没有实现 `server/discover`，由本地代答以进入 2026-07-28 协议。 */
class LocalDiscoverTransport(private val delegate: Transport) : Transport by delegate {
    private lateinit var listener: TransportListener

    override suspend fun start(listener: TransportListener) {
        this.listener = listener
        delegate.start(listener)
    }

    override suspend fun send(message: JsonRpcMessage, options: TransportSendOptions) {
        if (message is JsonRpcRequest && message.method == "server/discover") {
            listener.onMessage(JsonRpcResult(message.id, discoverResult))
        } else {
            delegate.send(message, options)
        }
    }

    private companion object {
        val discoverResult = Json.parseToJsonElement(
            """
            {
              "resultType": "complete",
              "supportedVersions": ["2026-07-28"],
              "capabilities": {"tools": {"listChanged": true}, "resources": {}, "prompts": {}},
              "ttlMs": 0,
              "cacheScope": "private"
            }
            """,
        ).jsonObject
    }
}
