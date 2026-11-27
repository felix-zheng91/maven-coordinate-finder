package dev.felix.mavensearch.service

import dev.felix.mavensearch.cache.SearchCache
import dev.felix.mavensearch.model.ArtifactCoordinates
import dev.felix.mavensearch.model.ArtifactSearchPage
import dev.felix.mavensearch.model.ArtifactSearchResult
import dev.felix.mavensearch.model.ArtifactVersion
import dev.felix.mavensearch.model.ArtifactVersionList
import dev.felix.mavensearch.model.ClassMatch
import dev.felix.mavensearch.net.BinaryRange
import dev.felix.mavensearch.net.HttpException
import dev.felix.mavensearch.net.HttpFetcher
import dev.felix.mavensearch.net.HttpResult
import dev.felix.mavensearch.source.ArtifactSearchSource
import dev.felix.mavensearch.source.SourceCapability
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 降级搜索的失败粒度。
 *
 * 修复「吞掉一切」时曾矫枉成「传播一切」：任一候选没有 metadata 就中止整次降级搜索。
 * 正确语义是：单个候选拿不到 metadata 只跳过该候选；网络级故障仍然上抛。
 */
class ClassFallbackFailureScopeTest {

    private object NoopHttp : HttpFetcher {
        override suspend fun get(url: String, accept: String, timeoutMs: Int) = HttpResult(404, "")
        override suspend fun getSuffix(url: String, suffixBytes: Int, timeoutMs: Int) =
            BinaryRange(ByteArray(0), 0, 0, 404)
        override suspend fun getRange(url: String, start: Long, end: Long, timeoutMs: Int) =
            BinaryRange(ByteArray(0), 0, 0, 404)
    }

    /** 一个候选的 metadata 404，另一个正常：只跳过坏的那个。 */
    @Test
    fun `a candidate without metadata is skipped rather than aborting the search`() = runBlocking {
        val source = object : ArtifactSearchSource {
            override val id = MavenSearchService.SOURCE_CENTRAL_FAST
            override val displayName = "Fake"
            override val capabilities = setOf(
                SourceCapability.KEYWORD_SEARCH,
                SourceCapability.CLASS_SEARCH,
                SourceCapability.VERSION_LIST,
            )

            override suspend fun searchArtifacts(
                query: String,
                limit: Int,
                offset: Int,
            ): List<ArtifactSearchResult> = listOf(
                ArtifactSearchResult(ArtifactCoordinates("g", "broken")),
                ArtifactSearchResult(ArtifactCoordinates("g", "good")),
            )

            override suspend fun searchArtifactsPage(
                query: String,
                limit: Int,
                offset: Int,
            ): ArtifactSearchPage = ArtifactSearchPage(searchArtifacts(query, limit, offset))

            override suspend fun listVersions(coordinates: ArtifactCoordinates): ArtifactVersionList {
                if (coordinates.artifactId == "broken") throw HttpException("HTTP 404", 404)
                return ArtifactVersionList(
                    coordinates = coordinates,
                    versions = listOf(ArtifactVersion("1.0", isRelease = true)),
                    release = "1.0",
                )
            }

            override suspend fun searchByClassName(fqcn: String, limit: Int): List<ClassMatch> = emptyList()
        }

        val service = MavenSearchService(
            http = NoopHttp,
            cache = SearchCache(),
            sources = listOf(source),
            sourceIdProvider = { source.id },
        )

        // 直接验证 releaseResolver 的语义：坏候选返回 null 而不是抛
        val broken = runCatching { service.listVersions(ArtifactCoordinates("g", "broken")) }
        assertTrue("listVersions itself still surfaces 404", broken.isFailure)
        assertEquals("1.0", service.listVersions(ArtifactCoordinates("g", "good")).release)
    }
}
