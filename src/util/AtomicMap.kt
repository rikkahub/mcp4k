@file:OptIn(ExperimentalAtomicApi::class)

package mcp4k.util

import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/** 基于 CAS 的不可变 Map 容器：条目数很少，写时复制足够，且可在所有平台的非挂起回调中使用。 */
internal class AtomicMap<K, V> {
    private val ref = AtomicReference<Map<K, V>>(emptyMap())

    val snapshot: Map<K, V> get() = ref.load()

    operator fun get(key: K): V? = ref.load()[key]

    operator fun contains(key: K): Boolean = key in ref.load()

    operator fun set(key: K, value: V) {
        update { it + (key to value) }
    }

    fun remove(key: K): V? = update { it - key }[key]

    /** 仅当当前值仍是 [value] 时移除，返回是否移除成功。 */
    fun remove(key: K, value: V): Boolean {
        while (true) {
            val current = ref.load()
            if (current[key] !== value) return false
            if (ref.compareAndSet(current, current - key)) return true
        }
    }

    /** 取出并清空全部条目。 */
    fun drain(): Map<K, V> = ref.exchange(emptyMap())

    /** 返回更新前的快照。 */
    fun update(transform: (Map<K, V>) -> Map<K, V>): Map<K, V> {
        while (true) {
            val current = ref.load()
            if (ref.compareAndSet(current, transform(current))) return current
        }
    }
}
