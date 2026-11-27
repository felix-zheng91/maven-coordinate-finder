package dev.felix.mavensearch.cache

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class SearchCacheTest {

    /** B9：同一个 key 的并发请求只应执行一次 loader。 */
    @Test
    fun `concurrent requests for one key share a single load`() = runBlocking {
        val cache = SearchCache()
        val loads = AtomicInteger(0)

        val results = (1..8).map {
            async {
                cache.getOrLoad("src|kw|guava") {
                    loads.incrementAndGet()
                    delay(50)
                    "value"
                }
            }
        }.awaitAll()

        assertEquals(1, loads.get())
        assertEquals(List(8) { "value" }, results)
    }

    /** 加载失败不能被 cache 记住，后续请求应重试。 */
    @Test
    fun `failed loads are not cached`() = runBlocking {
        val cache = SearchCache()
        val attempts = AtomicInteger(0)

        try {
            cache.getOrLoad("src|kw|boom") {
                attempts.incrementAndGet()
                error("boom")
            }
        } catch (expected: IllegalStateException) {
            // 预期内
        }

        val value = cache.getOrLoad("src|kw|boom") {
            attempts.incrementAndGet()
            "ok"
        }

        assertEquals(2, attempts.get())
        assertEquals("ok", value)
    }

    @Test
    fun `invalidateSource drops only that source`() = runBlocking {
        val cache = SearchCache()
        cache.getOrLoad("a|kw|x") { 1 }
        cache.getOrLoad("b|kw|x") { 2 }

        cache.invalidateSource("a")

        val reloads = AtomicInteger(0)
        cache.getOrLoad("a|kw|x") { reloads.incrementAndGet(); 9 }
        cache.getOrLoad("b|kw|x") { reloads.incrementAndGet(); 9 }

        assertEquals(1, reloads.get())
    }

    /** O11：容量上限生效，且淘汰的是最久未使用的那个条目。 */
    @Test
    fun `evicts least recently used entries beyond capacity`() = runBlocking {
        val cache = SearchCache(maxEntries = 3, ttlMs = 60_000)
        cache.getOrLoad("a") { "A" }
        cache.getOrLoad("b") { "B" }
        cache.getOrLoad("c") { "C" }
        // 访问 a：最久未使用的变成 b
        cache.getOrLoad("a") { "A2" }
        // 插入 d 触发淘汰，应淘汰 b 而不是 a
        cache.getOrLoad("d") { "D" }

        val reloaded = mutableListOf<String>()
        cache.getOrLoad("a") { reloaded += "a"; "A" }
        cache.getOrLoad("c") { reloaded += "c"; "C" }
        cache.getOrLoad("d") { reloaded += "d"; "D" }
        assertEquals("a/c/d should still be cached", emptyList<String>(), reloaded)

        cache.getOrLoad("b") { reloaded += "b"; "B" }
        assertEquals(listOf("b"), reloaded)
        assertTrue(cache.size <= 3)
    }
}