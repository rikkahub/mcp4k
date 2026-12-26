package mcp4k.transport

import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.readAvailable

internal data class SseEvent(val event: String?, val data: String, val id: String?)

/**
 * 增量式 SSE 解析器，按字节切行，因此 UTF-8 字符跨网络分片也不会损坏。
 *
 * 遵循 WHATWG 规则：支持 CR、LF、CRLF 换行，忽略开头的 BOM，没有空行收尾的残缺事件会被丢弃。
 */
internal class SseParser(private val onRetry: (Long) -> Unit, private val onEvent: suspend (SseEvent) -> Unit) {
    private var line = ByteArray(256)
    private var length = 0
    private var skipLf = false
    private var firstLine = true

    private val data = StringBuilder()
    private var hasData = false
    private var event: String? = null
    private var id: String? = null

    suspend fun feed(bytes: ByteArray, count: Int) {
        for (i in 0 until count) {
            val byte = bytes[i]
            if (skipLf) {
                skipLf = false
                if (byte == LF) continue
            }
            when (byte) {
                LF -> endLine()
                CR -> {
                    skipLf = true
                    endLine()
                }
                else -> {
                    if (length == line.size) line = line.copyOf(length * 2)
                    line[length++] = byte
                }
            }
        }
    }

    private suspend fun endLine() {
        var text = line.decodeToString(0, length)
        length = 0
        if (firstLine) {
            firstLine = false
            text = text.removePrefix("\uFEFF")
        }
        if (text.isEmpty()) return dispatch()
        if (text.startsWith(':')) return
        val colon = text.indexOf(':')
        val field = if (colon < 0) text else text.substring(0, colon)
        val value = if (colon < 0) "" else text.substring(colon + 1).removePrefix(" ")
        when (field) {
            "data" -> {
                if (hasData) data.append('\n')
                data.append(value)
                hasData = true
            }
            "event" -> event = value
            "id" -> if ('\u0000' !in value) id = value
            "retry" -> if (value.isNotEmpty() && value.all { it in '0'..'9' }) value.toLongOrNull()?.let(onRetry)
        }
    }

    private suspend fun dispatch() {
        val completed = SseEvent(event?.ifEmpty { null }, data.toString(), id)
        val meaningful = hasData || id != null
        data.clear()
        hasData = false
        event = null
        id = null
        if (meaningful) onEvent(completed)
    }

    private companion object {
        const val LF = '\n'.code.toByte()
        const val CR = '\r'.code.toByte()
    }
}

/** 读到流结束为止；网络中断时抛出底层异常。 */
internal suspend fun ByteReadChannel.readSse(onRetry: (Long) -> Unit, onEvent: suspend (SseEvent) -> Unit) {
    val parser = SseParser(onRetry, onEvent)
    val buffer = ByteArray(8192)
    while (true) {
        val count = readAvailable(buffer)
        if (count < 0) break
        parser.feed(buffer, count)
    }
    closedCause?.let { throw it }
}
