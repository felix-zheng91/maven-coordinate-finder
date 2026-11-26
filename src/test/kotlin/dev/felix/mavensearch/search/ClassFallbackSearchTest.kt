package dev.felix.mavensearch.search

import dev.felix.mavensearch.model.ArtifactCoordinates
import dev.felix.mavensearch.model.ArtifactSearchResult
import dev.felix.mavensearch.model.ClassMatch
import dev.felix.mavensearch.net.HttpException
import dev.felix.mavensearch.verify.ClassVerifier
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ClassFallbackSearchTest {

    @Test
    fun `keeps only artifacts whose jar contains the class`() = runBlocking {
        val queried = mutableListOf<String>()
        val fallback = ClassFallbackSearch(
            keywordSearch = { query, _ ->
                queried += query
                listOf(
                    ArtifactSearchResult(
                        ArtifactCoordinates("com.example", "good"),
                        latestVersion = "1.0",
                    ),
                    ArtifactSearchResult(
                        ArtifactCoordinates("com.example", "bad"),
                        latestVersion = "2.0",
                    ),
                )
            },
            releaseResolver = { null },
            verifier = ClassVerifier { coordinates, _, _ -> coordinates.artifactId == "good" },
        )

        val result = fallback.search("com.example.Outer\$Inner", limit = 10)

        assertEquals(listOf("Outer"), queried)
        assertEquals(1, result.size)
        assertEquals("good", result.single().coordinates.artifactId)
        assertEquals(ClassMatch.Confidence.EXACT, result.single().confidence)
        assertEquals("1.0", result.single().matchedVersion)
    }

    @Test
    fun `resolves the release version when a candidate has none`() = runBlocking {
        val fallback = ClassFallbackSearch(
            keywordSearch = { _, _ ->
                listOf(ArtifactSearchResult(ArtifactCoordinates("g", "a")))
            },
            releaseResolver = { "9.9.9" },
            verifier = ClassVerifier { _, version, _ -> version == "9.9.9" },
        )

        val result = fallback.search("g.Foo", limit = 10)

        assertEquals("9.9.9", result.single().matchedVersion)
    }

    /** B2：网络故障不能被说成“没有 artifact 包含该类”，必须上抛。 */
    @Test
    fun `propagates keyword search failures`() {
        val fallback = ClassFallbackSearch(
            keywordSearch = { _, _ -> throw HttpException("network down") },
            releaseResolver = { null },
            verifier = ClassVerifier { _, _, _ -> true },
        )

        assertThrows(HttpException::class.java) {
            runBlocking { fallback.search("g.Foo", limit = 10) }
        }
    }

    /** B2：jar 校验失败（无法确认）同样不能当作“已确认不存在”。 */
    @Test
    fun `propagates verification failures`() {
        val fallback = ClassFallbackSearch(
            keywordSearch = { _, _ ->
                listOf(ArtifactSearchResult(ArtifactCoordinates("g", "a"), latestVersion = "1.0"))
            },
            releaseResolver = { null },
            verifier = ClassVerifier { _, _, _ -> throw HttpException("jar probe failed") },
        )

        assertThrows(HttpException::class.java) {
            runBlocking { fallback.search("g.Foo", limit = 10) }
        }
    }

    @Test
    fun `returns empty when there are no candidates`() = runBlocking {
        val fallback = ClassFallbackSearch(
            keywordSearch = { _, _ -> emptyList() },
            releaseResolver = { null },
            verifier = ClassVerifier { _, _, _ -> true },
        )

        assertTrue(fallback.search("g.Foo", limit = 10).isEmpty())
    }
}
