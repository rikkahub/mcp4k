package mcp4k.client

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonObject
import mcp4k.transport.SseClientTransport
import mcp4k.transport.StreamableHttpClientTransport
import mcp4k.transport.Transport
import mcp4k.types.Tool
import mcp4k.util.AtomicMap
import mcp4k.util.McpJson
import mcp4k.util.arrayOrNull
import kotlin.concurrent.Volatile
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Instant

enum class CacheMode {
    /** 命中未过期的缓存时直接返回。 */
    Use,

    /** 跳过读取，但用新结果更新缓存。 */
    Refresh,

    /** 既不读也不写。 */
    Bypass,
}

enum class CacheScope {
    /** 可跨用户共享。 */
    Public,

    /** 只能在同一授权主体内复用。 */
    Private,
}

data class CacheKey(val method: String, val params: String, val partition: String)

data class CacheEntry(
    /** 结果的 JSON 文本。 */
    val value: String,
    /** 每次写入都不同的版本戳，由存储分配。 */
    val stamp: Long,
    val expiresAt: Instant,
    val scope: CacheScope,
)

/** 响应缓存的存储后端，可替换为持久化或跨连接共享的实现。 */
interface ResponseCacheStore {
    suspend fun get(key: CacheKey): CacheEntry?

    /** 写入并返回新的版本戳。 */
    suspend fun set(key: CacheKey, value: String, expiresAt: Instant, scope: CacheScope): Long
    suspend fun delete(key: CacheKey)
    suspend fun clear()
}

class InMemoryResponseCacheStore(
    /** 资源内容的条目上限，超出时淘汰最早写入的；各类列表不计入。0 表示不限。 */
    private val maxEntries: Int = 512,
) : ResponseCacheStore {
    private val mutex = Mutex()
    private val lists = LinkedHashMap<CacheKey, CacheEntry>()
    private val others = LinkedHashMap<CacheKey, CacheEntry>()
    private var stamp = 0L

    private fun mapFor(key: CacheKey) = if (key.method.endsWith("/list")) lists else others

    override suspend fun get(key: CacheKey): CacheEntry? = mutex.withLock { mapFor(key)[key] }

    override suspend fun set(key: CacheKey, value: String, expiresAt: Instant, scope: CacheScope): Long = mutex.withLock {
        val map = mapFor(key)
        if (map === others && key !in map && maxEntries > 0 && map.size >= maxEntries) map.remove(map.keys.first())
        map[key] = CacheEntry(value, ++stamp, expiresAt, scope)
        stamp
    }

    override suspend fun delete(key: CacheKey): Unit = mutex.withLock { mapFor(key).remove(key) }

    override suspend fun clear(): Unit = mutex.withLock {
        lists.clear()
        others.clear()
    }
}

/** 一段使用同一访问令牌的时期；换令牌即换新实例，按引用比较。 */
internal class AuthEpoch(val first: Boolean)

/** 跟踪令牌是否变化，避免把 A 用户的私有缓存返回给 B 用户。 */
internal class TokenTracker(private val getToken: suspend () -> String?) {
    private class Observed(val token: String?)

    private val mutex = Mutex()
    private var last: Observed? = null

    @Volatile
    var epoch = AuthEpoch(first = true)
        private set

    suspend fun read(): String? {
        val token = getToken()
        mutex.withLock {
            val previous = last
            if (previous != null && previous.token != token) epoch = AuthEpoch(first = false)
            last = Observed(token)
        }
        return token
    }
}

internal fun Transport.tokenTracker(): TokenTracker? = when (this) {
    is StreamableHttpClientTransport -> tokenTracker
    is SseClientTransport -> tokenTracker
    else -> null
}

internal class Freshness(val expiresAt: Instant, val scope: CacheScope)

internal class ClientResponseCache(
    private val store: ResponseCacheStore,
    private val userSupplied: Boolean,
    private val partition: String,
    private val reportError: (Throwable) -> Unit,
    private val clock: Clock,
) {
    private class ToolIndex<V>(val stamp: Long, val value: String, val byName: Map<String, V>)
    private class Fetched(val stamp: Long, val epoch: AuthEpoch)

    /** 每次失效递增；写入前比对，丢弃在失效之前发出的请求的结果。 */
    private val generations = AtomicMap<Pair<String, String>, Long>()
    private val fetchedIn = AtomicMap<Pair<String, String>, Fetched>()

    /** 挂了中间件的方法只缓存在本地：改写过的结果不能进入共享存储。 */
    private val localStores = AtomicMap<String, ResponseCacheStore>()

    @Volatile
    private var serverIdentity = ""

    @Volatile
    private var toolIndex: ToolIndex<Tool>? = null

    @Volatile
    private var validatorIndex: ToolIndex<Any>? = null

    fun now(): Instant = clock.now()

    fun keepLocal(method: String) {
        localStores.update { if (method in it) it else it + (method to InMemoryResponseCacheStore()) }
    }

    fun isLocal(method: String): Boolean = method in localStores

    fun setServerIdentity(identity: String) {
        serverIdentity = identity
    }

    private fun storeFor(method: String) = localStores[method] ?: store

    private fun partitionFor(scope: CacheScope): String =
        "$serverIdentity\u0000${if (scope == CacheScope.Public) "" else partition}"

    /** 存储由用户提供，任何异常都不应让主流程失败。 */
    private suspend fun <T> guarded(fallback: T, block: suspend () -> T): T = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        reportError(e)
        fallback
    }

    private suspend fun probe(method: String, params: String): CacheEntry? = guarded(null) {
        val target = storeFor(method)
        val own = partitionFor(CacheScope.Private)
        val shared = partitionFor(CacheScope.Public)
        target.get(CacheKey(method, params, own))
            ?: if (own == shared) null
            else target.get(CacheKey(method, params, shared))?.takeIf { it.scope == CacheScope.Public }
    }

    fun captureGeneration(method: String, params: String = ""): Long = generations[method to params] ?: 0

    suspend fun evict(method: String, params: String = "") {
        generations.update { it + ((method to params) to ((it[method to params] ?: 0) + 1)) }
        for (target in setOfNotNull(localStores[method], store)) {
            for (scope in CacheScope.entries) {
                guarded(Unit) { target.delete(CacheKey(method, params, partitionFor(scope))) }
            }
        }
    }

    suspend fun write(method: String, params: String, value: JsonObject, generation: Long, freshness: Freshness, epoch: AuthEpoch?) {
        if (captureGeneration(method, params) != generation) return
        guarded(Unit) {
            val target = storeFor(method)
            val own = partitionFor(freshness.scope)
            val stamp = target.set(CacheKey(method, params, own), value.toString(), freshness.expiresAt, freshness.scope)
            if (epoch != null) fetchedIn[method to params] = Fetched(stamp, epoch)
            // 服务器可能改变了 scope，旧分区里的副本不能留下
            val other = partitionFor(CacheScope.entries.first { it != freshness.scope })
            if (other != own) target.delete(CacheKey(method, params, other))
        }
    }

    suspend fun read(method: String, params: String, tracker: TokenTracker?): JsonObject? {
        val entry = probe(method, params) ?: return null
        if (entry.expiresAt <= now()) return null
        val tokenBound = entry.scope != CacheScope.Public || method in localStores
        if (tokenBound && partition.isEmpty() && tracker != null) {
            // 未显式分区时，只在令牌未变化的前提下复用私有缓存
            tracker.read()
            val fetched = fetchedIn[method to params]
            val sameToken = if (fetched?.stamp == entry.stamp) fetched.epoch === tracker.epoch else tracker.epoch.first
            if (!sameToken) return null
        }
        return try {
            McpJson.parseToJsonElement(entry.value) as? JsonObject
                ?: throw IllegalArgumentException("cached document is not an object")
        } catch (e: IllegalArgumentException) {
            reportError(e)
            evict(method, params)
            null
        }
    }

    suspend fun reset() {
        if (!userSupplied) guarded(Unit) { store.clear() }
        localStores.snapshot.values.forEach { guarded(Unit) { it.clear() } }
        // 递增而非清空，让上一条连接尚未返回的写入失效
        generations.update { it.mapValues { (_, generation) -> generation + 1 } }
        fetchedIn.drain()
        toolIndex = null
        validatorIndex = null
        serverIdentity = ""
    }

    /** 即使列表已过期，也用最近一次的工具定义做头镜像与输出校验。 */
    suspend fun toolDefinition(name: String): Tool? =
        index(toolIndex, { it }) { toolIndex = it }?.byName?.get(name)

    @Suppress("UNCHECKED_CAST")
    suspend fun <V : Any> toolArtifact(name: String, compile: (Tool) -> V?): V? =
        index(validatorIndex, { compile(it) }) { validatorIndex = it }?.byName?.get(name) as V?

    private suspend fun <V : Any> index(current: ToolIndex<V>?, map: (Tool) -> V?, save: (ToolIndex<V>?) -> Unit): ToolIndex<V>? {
        val entry = probe("tools/list", "") ?: return null.also { save(null) }
        if (current != null && current.stamp == entry.stamp && current.value == entry.value) return current
        val byName = buildMap {
            val tools = try {
                (McpJson.parseToJsonElement(entry.value) as? JsonObject)?.get("tools").arrayOrNull.orEmpty()
                    .map { McpJson.decodeFromJsonElement(Tool.serializer(), it) }
            } catch (e: IllegalArgumentException) {
                reportError(e)
                emptyList()
            }
            for (tool in tools) map(tool)?.let { put(tool.name, it) }
        }
        return ToolIndex(entry.stamp, entry.value, byName).also(save)
    }

    companion object {
        val MAX_TTL: Duration = 1.days
    }
}
