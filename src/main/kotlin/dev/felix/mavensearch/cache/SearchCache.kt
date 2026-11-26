package dev.felix.mavensearch.cache

import kotlinx.coroutines.CompletableDeferred
import java.util.concurrent.ConcurrentHashMap

/**
 * TTL + 容量淘汰缓存，并对同一个 key 做 single-flight：
 * 并发的同 key 请求只执行一次 loader，其余等待同一个结果。
 *
 * key 以数据源/用途前缀开头，便于按前缀清理。
 */
class SearchCache(
    private val maxEntries: Int = 256,
    private val ttlMs: Long = 5 * 60_000,
) {
    private data class Entry(val value: Any, val createdAt: Long)

    private val map = ConcurrentHashMap<String, Entry>()

    /** 正在加载的 key -> 结果。等待者共享 leader 的结果；加载结束立刻摘除。 */
    private val inFlight = ConcurrentHashMap<String, CompletableDeferred<Any>>()

    @Suppress("UNCHECKED_CAST")
    suspend fun <T : Any> getOrLoad(key: String, loader: suspend () -> T): T {
        val now = System.currentTimeMillis()
        map[key]?.let { entry ->
            if (now - entry.createdAt < ttlMs) return entry.value as T
            map.remove(key, entry)
        }

        val pending = CompletableDeferred<Any>()
        val existing = inFlight.putIfAbsent(key, pending)
        // 已有同 key 请求在跑：等它的结果，而不是再打一次网络。
        if (existing != null) return existing.await() as T

        try {
            val value = loader()
            // createdAt 取加载完成后的时间：慢请求不会凭空缩短条目实际寿命。
            map[key] = Entry(value, System.currentTimeMillis())
            evictIfNeeded()
            pending.complete(value)
            return value
        } catch (e: Throwable) {
            pending.completeExceptionally(e)
            throw e
        } finally {
            inFlight.remove(key, pending)
        }
    }

    fun invalidateSource(sourceId: String) {
        map.keys.removeIf { it.startsWith("$sourceId|") }
    }

    private fun evictIfNeeded(now: Long = System.currentTimeMillis()) {
        if (map.size < maxEntries) return
        map.entries.removeIf { now - it.value.createdAt >= ttlMs }
        if (map.size >= maxEntries) {
            map.entries.sortedBy { it.value.createdAt }
                .take(map.size - maxEntries / 2)
                .forEach { map.remove(it.key, it.value) }
        }
    }
}
