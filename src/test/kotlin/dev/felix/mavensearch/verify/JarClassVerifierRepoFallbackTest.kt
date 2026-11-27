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
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 仓库回退语义。
 *
 * 私有 Nexus 未代理某个 artifact 时会返回 404，这**不代表**官方仓库也没有。
 * 这里锁住“404 也要继续尝试下一个仓库”的行为。
 */
class JarClassVerifierRepoFallbackTest {

    private val coordinates = ArtifactCoordinates("com.example", "demo")
    private val privateRepo = "https://private.test/maven2"
    private val officialRepo = "https://repo1.maven.org/maven2"

    @Test
    fun `a 404 from the preferred repository falls through to the official one`() = runBlocking {
        val jar = TestJar.create(mapOf("com/example/Foo.class" to "x"))
        val http = RecordingHttp(jar, missingPrefixes = setOf(privateRepo))
        val verifier = JarClassVerifier(
            http,
            repositories = { listOf(privateRepo, officialRepo) },
        )

        assertTrue(verifier.contains(coordinates, "1.0", "com.example.Foo"))
        assertTrue(
            "expected the official repository to be tried, got ${http.requested}",
            http.requested.any { it.startsWith(officialRepo) },
        )
    }

    @Test
    fun `absence is only reported when every repository says it has no file`() = runBlocking {
        val jar = TestJar.create(mapOf("com/example/Foo.class" to "x"))
        val http = RecordingHttp(
            jar,
            missingPrefixes = setOf(privateRepo, officialRepo),
        )
        val verifier = JarClassVerifier(
            http,
            repositories = { listOf(privateRepo, officialRepo) },
        )

        assertFalse(verifier.contains(coordinates, "1.0", "com.example.Foo"))
        assertEquals(2, http.requested.size)
    }

    @Test
    fun `a transient failure is not reported as absence`() {
        val http = RecordingHttp(
            ByteArray(0),
            failingPrefixes = setOf(privateRepo, officialRepo),
        )
        val verifier = JarClassVerifier(
            http,
            repositories = { listOf(privateRepo, officialRepo) },
        )

        var threw = false
        try {
            runBlocking { verifier.contains(coordinates, "1.0", "com.example.Foo") }
        } catch (e: HttpException) {
            threw = true
        }
        assertTrue("a network failure must not become 'class not present'", threw)
    }

    /**
     * 混合结果：仓库1 明确 404，仓库2 网络故障。
     *
     * 不能因为见过一次 404 就判“不存在”——另一个仓库没答上来，
     * 整体结论只能是「无法确认」。
     */
    @Test
    fun `one 404 plus one network failure is not conclusive`() {
        val http = MixedHttp(
            privateRepo = privateRepo,
            privateOutcome = Outcome.MISSING,
            officialOutcome = Outcome.NETWORK_FAILURE,
        )
        val verifier = JarClassVerifier(
            http,
            repositories = { listOf(privateRepo, officialRepo) },
        )

        var threw = false
        try {
            runBlocking { verifier.contains(coordinates, "1.0", "com.example.Foo") }
        } catch (e: Exception) {
            threw = true
        }
        assertTrue("a 404 plus a network failure must not become 'absent'", threw)
    }

    /** 仓库1 返回非 ZIP 载荷：必须继续问仓库2，而不是中断整条回退链。 */
    @Test
    fun `an unreadable payload falls through to the next repository`() = runBlocking {
        val jar = TestJar.create(mapOf("com/example/Foo.class" to "x"))
        val http = MixedHttp(
            privateRepo = privateRepo,
            privateOutcome = Outcome.NOT_A_ZIP,
            officialOutcome = Outcome.OK,
            jar = jar,
        )
        val verifier = JarClassVerifier(
            http,
            repositories = { listOf(privateRepo, officialRepo) },
        )

        assertTrue(verifier.contains(coordinates, "1.0", "com.example.Foo"))
        assertTrue(
            "the official repository must still be tried, got ${http.requested}",
            http.requested.any { it.startsWith(officialRepo) },
        )
    }

    private enum class Outcome { OK, MISSING, NETWORK_FAILURE, NOT_A_ZIP }

    private class MixedHttp(
        private val privateRepo: String,
        private val privateOutcome: Outcome,
        private val officialOutcome: Outcome,
        private val jar: ByteArray = TestJar.create(mapOf("com/example/Foo.class" to "x")),
    ) : HttpFetcher {

        val requested = mutableListOf<String>()

        override suspend fun get(url: String, accept: String, timeoutMs: Int) = HttpResult(404, "")

        override suspend fun getSuffix(
            url: String,
            suffixBytes: Int,
            timeoutMs: Int,
        ): BinaryRange {
            requested += url
            val outcome = if (url.startsWith(privateRepo)) privateOutcome else officialOutcome
            return when (outcome) {
                Outcome.MISSING -> BinaryRange(ByteArray(0), 0, 0, 404)
                Outcome.NETWORK_FAILURE -> throw HttpException("simulated timeout")
                // 200 且内容不是 ZIP：解析会失败，但属于“这个仓库的载荷不可用”
                Outcome.NOT_A_ZIP -> BinaryRange(ByteArray(1024) { 0x41 }, 0, 1024, 200)
                Outcome.OK -> {
                    val size = minOf(suffixBytes, jar.size)
                    val start = jar.size - size
                    BinaryRange(
                        jar.copyOfRange(start, jar.size),
                        start.toLong(),
                        jar.size.toLong(),
                        206,
                    )
                }
            }
        }

        override suspend fun getRange(
            url: String,
            start: Long,
            end: Long,
            timeoutMs: Int,
        ): BinaryRange {
            requested += url
            val from = start.toInt()
            val to = (end.toInt() + 1).coerceAtMost(jar.size)
            return BinaryRange(jar.copyOfRange(from, to), start, jar.size.toLong(), 206)
        }
    }

    private class RecordingHttp(
        private val bytes: ByteArray,
        private val missingPrefixes: Set<String> = emptySet(),
        private val failingPrefixes: Set<String> = emptySet(),
    ) : HttpFetcher {

        val requested = mutableListOf<String>()

        override suspend fun get(url: String, accept: String, timeoutMs: Int) = HttpResult(404, "")

        override suspend fun getSuffix(
            url: String,
            suffixBytes: Int,
            timeoutMs: Int,
        ): BinaryRange {
            requested += url
            if (failingPrefixes.any { url.startsWith(it) }) {
                throw HttpException("simulated network failure")
            }
            if (missingPrefixes.any { url.startsWith(it) }) {
                return BinaryRange(ByteArray(0), 0, 0, 404)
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
            requested += url
            val from = start.toInt()
            val to = (end.toInt() + 1).coerceAtMost(bytes.size)
            return BinaryRange(bytes.copyOfRange(from, to), start, bytes.size.toLong(), 206)
        }
    }
}