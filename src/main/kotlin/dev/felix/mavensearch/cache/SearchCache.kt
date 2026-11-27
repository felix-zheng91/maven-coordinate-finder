package dev.felix.mavensearch.cache

import kotlinx.coroutines.CompletableDeferred
import java.util.concurrent.ConcurrentHashMap

/**
 * TTL + LRU 容量淘汰缓存，并对同一个 key 做 single-flight：
 * 并发的同 key 请求只执行一次 loader，其余等待同一个结果。
 *
 * key 以数据源/用途前缀开头，便于按前缀清理。
 */
class SearchCache(
    private val maxEntries: Int = 256,
    private val ttlMs: Long = 5 * 60_000,
) {
    private data class Entry(val value: Any, val createdAt: Long)

    /**
     * 访问序 LinkedHashMap：淘汰时直接摘掉最久未使用的条目，
     * 不需要排序全表。读写都在 [lock] 内完成，不持有锁跨越 suspend 点。
     */
    private val lock = Any()
    private val map = object : LinkedHashMap<String, Entry>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Entry>?): Boolean =
            eldest != null && size > maxEntries
    }

    /** 正在加载的 key -> 结果。等待者共享 leader 的结果；加载结束立刻摘除。 */
    private val inFlight = ConcurrentHashMap<String, CompletableDeferred<Any>>()

    @Suppress("UNCHECKED_CAST")
    suspend fun <T : Any> getOrLoad(key: String, loader: suspend () -> T): T {
        synchronized(lock) {
            val entry = map[key]
            if (entry != null) {
                if (System.currentTimeMillis() - entry.createdAt < ttlMs) return entry.value as T
                map.remove(key)
            }
        }

        val pending = CompletableDeferred<Any>()
        val existing = inFlight.putIfAbsent(key, pending)
        // 已有同 key 请求在跑：等它的结果，而不是再打一次网络。
        if (existing != null) return existing.await() as T

        try {
            val value = loader()
            // createdAt 取加载完成后的时间：慢请求不会凭空缩短条目实际寿命。
            synchronized(lock) { map[key] = Entry(value, System.currentTimeMillis()) }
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
        synchronized(lock) { map.keys.removeIf { it.startsWith("$sourceId|") } }
    }

    /** 清空全部条目。用于用户手动刷新（刚发布的版本不能被旧缓存挡住）。 */
    fun clear() {
        synchronized(lock) { map.clear() }
    }

    /** 当前条目数，供测试与诊断使用。 */
    val size: Int get() = synchronized(lock) { map.size }
}