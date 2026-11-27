package dev.felix.mavensearch.verify

import dev.felix.mavensearch.TestJar
import dev.felix.mavensearch.model.ArtifactCoordinates
import dev.felix.mavensearch.net.BinaryRange
import dev.felix.mavensearch.net.HttpException
import dev.felix.mavensearch.net.HttpFetcher
import dev.felix.mavensearch.net.HttpResult
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class JarClassVerifierTest {

    private val coordinates = ArtifactCoordinates("com.example", "demo")

    @Test
    fun `confirms a class using the tail window`() = runBlocking {
        val jar = TestJar.create(mapOf("com/example/Foo.class" to "x"))
        val http = JarFakeHttp(jar)

        assertTrue(JarClassVerifier(http).contains(coordinates, "1.0", "com.example.Foo"))
        assertTrue(http.suffixRequests > 0)
    }

    @Test
    fun `rejects a class that is not in the jar`() = runBlocking {
        val jar = TestJar.create(mapOf("com/example/Foo.class" to "x"))

        assertFalse(
            JarClassVerifier(JarFakeHttp(jar))
                .contains(coordinates, "1.0", "com.example.Missing"),
        )
    }

    @Test
    fun `fetches the central directory separately when it exceeds the tail window`() = runBlocking {
        val jar = TestJar.manyEntries(1500)
        val http = JarFakeHttp(jar)

        assertTrue(
            JarClassVerifier(http)
                .contains(coordinates, "1.0", "com.example.Entry1000"),
        )
        assertTrue(http.rangeRequests > 0)
    }

    @Test
    fun `treats a missing jar as unverified`() = runBlocking {
        val http = JarFakeHttp(ByteArray(0), status = 404)

        assertFalse(
            JarClassVerifier(http).contains(coordinates, "1.0", "com.example.Foo"),
        )
    }

    /** B1：瞬时网络故障不能被固化成 false，更不能进缓存。 */
    @Test
    fun `propagates transient failures instead of reporting absence`() = runBlocking {
        val jar = TestJar.create(mapOf("com/example/Foo.class" to "x"))
        val verifier = JarClassVerifier(
            JarFakeHttp(jar, failFirstSuffix = true),
            // 单仓库：拿不到也换不到别处，必须上抛而不是判否
            repositories = { listOf(dev.felix.mavensearch.source.central.CentralUrls.REPO1) },
        )

        assertThrows(HttpException::class.java) {
            runBlocking { verifier.contains(coordinates, "1.0", "com.example.Foo") }
        }
        // 失败没有被缓存：恢复后同一坐标应当拿到确定答案
        assertTrue(
            verifier.contains(coordinates, "1.0", "com.example.Foo"),
        )
    }

    /** B3：服务器忽略 Range 返回 200 整个文件时，必须按载荷内偏移切片。 */
    @Test
    fun `handles a server that ignores the Range header`() = runBlocking {
        val jar = TestJar.create(mapOf("com/example/Foo.class" to "x"))
        val http = JarFakeHttp(jar, ignoreRange = true)

        assertTrue(JarClassVerifier(http).contains(coordinates, "1.0", "com.example.Foo"))
        assertTrue(http.suffixRequests > 0)
    }

    /** B3 延伸：中央目录超出尾窗 + 服务器忽略 Range（只返回整个文件）。 */
    @Test
    fun `handles full-body responses when the central directory is large`() = runBlocking {
        val jar = TestJar.manyEntries(1500)
        val http = JarFakeHttp(jar, ignoreRange = true)

        assertTrue(
            JarClassVerifier(http).contains(coordinates, "1.0", "com.example.Entry1000"),
        )
    }

    /** 仓库兜底：repo1 抖动时换等价仓库，仍然给出确定答案。 */
    @Test
    fun `falls back to another repository when the first one fails`() = runBlocking {
        val jar = TestJar.create(mapOf("com/example/Foo.class" to "x"))
        val http = JarFakeHttp(jar, failFirstSuffix = true)

        assertTrue(JarClassVerifier(http).contains(coordinates, "1.0", "com.example.Foo"))
        assertEquals(2, http.suffixRequests)
    }

    /** B10：重复查询要走缓存，不能每次都打网络。 */
    @Test
    fun `repeat lookups are served from cache`() = runBlocking {
        val jar = TestJar.create(mapOf("com/example/Foo.class" to "x"))
        val http = JarFakeHttp(jar)
        val verifier = JarClassVerifier(http)

        assertTrue(verifier.contains(coordinates, "1.0", "com.example.Foo"))
        val afterFirst = http.suffixRequests
        assertTrue(verifier.contains(coordinates, "1.0", "com.example.Foo"))
        assertEquals(afterFirst, http.suffixRequests)
    }


    /** O1：同一 artifact:version 的多个类名查询只下载一次。 */
    @Test
    fun `one jar download serves multiple class lookups`() = runBlocking {
        val jar = TestJar.create(
            mapOf(
                "com/example/Foo.class" to "x",
                "com/example/Bar.class" to "x",
            ),
        )
        val http = JarFakeHttp(jar)
        val verifier = JarClassVerifier(http)

        assertTrue(verifier.contains(coordinates, "1.0", "com.example.Foo"))
        assertTrue(verifier.contains(coordinates, "1.0", "com.example.Bar"))
        assertFalse(verifier.contains(coordinates, "1.0", "com.example.Baz"))
        assertEquals(1, http.suffixRequests)
    }

    private class JarFakeHttp(
        private val bytes: ByteArray,
        private val status: Int = 206,
        private val ignoreRange: Boolean = false,
        private var failFirstSuffix: Boolean = false,
    ) : HttpFetcher {

        var suffixRequests = 0
        var rangeRequests = 0

        override suspend fun get(url: String, accept: String, timeoutMs: Int): HttpResult =
            HttpResult(404, "")

        override suspend fun getSuffix(
            url: String,
            suffixBytes: Int,
            timeoutMs: Int,
        ): BinaryRange {
            suffixRequests++
            if (failFirstSuffix) {
                failFirstSuffix = false
                throw HttpException("simulated timeout")
            }
            if (status !in 200..299) return BinaryRange(ByteArray(0), 0, 0, status)

            if (ignoreRange) {
                // 服务器忽略 Range：返回整个文件，起点为 0
                return BinaryRange(bytes.copyOf(), 0, bytes.size.toLong(), 200)
            }
            val size = minOf(suffixBytes, bytes.size)
            val start = bytes.size - size
            return BinaryRange(
                bytes.copyOfRange(start, bytes.size),
                start.toLong(),
                bytes.size.toLong(),
                206,
            )
        }

        override suspend fun getRange(
            url: String,
            start: Long,
            end: Long,
            timeoutMs: Int,
        ): BinaryRange {
            rangeRequests++
            if (ignoreRange) {
                return BinaryRange(bytes.copyOf(), 0, bytes.size.toLong(), 200)
            }
            val from = start.toInt()
            val to = (end.toInt() + 1).coerceAtMost(bytes.size)
            return BinaryRange(bytes.copyOfRange(from, to), start, bytes.size.toLong(), 206)
        }
    }
}