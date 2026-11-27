package dev.felix.mavensearch.service

import dev.felix.mavensearch.cache.SearchCache
import dev.felix.mavensearch.model.ArtifactCoordinates
import dev.felix.mavensearch.model.ArtifactSearchPage
import dev.felix.mavensearch.model.ArtifactSearchResult
import dev.felix.mavensearch.model.ArtifactVersionList
import dev.felix.mavensearch.model.ClassMatch
import dev.felix.mavensearch.net.BinaryRange
import dev.felix.mavensearch.net.HttpFetcher
import dev.felix.mavensearch.net.HttpResult
import dev.felix.mavensearch.source.ArtifactSearchSource
import dev.felix.mavensearch.source.SourceCapability
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

/**
 * “刷新”必须同时清掉搜索缓存与校验结论缓存。
 *
 * 校验结论有独立的 10 分钟 TTL，只清 SearchCache 时 ✗/✓ 仍在，
 * 用户会以为刷新没生效。
 */
class ClearCacheTest {

    private object NoopHttp : HttpFetcher {
        override suspend fun get(url: String, accept: String, timeoutMs: Int) = HttpResult(404, "")
        override suspend fun getSuffix(url: String, suffixBytes: Int, timeoutMs: Int) =
            BinaryRange(ByteArray(0), 0, 0, 404)
        override suspend fun getRange(url: String, start: Long, end: Long, timeoutMs: Int) =
            BinaryRange(ByteArray(0), 0, 0, 404)
    }

    private class CountingSource : ArtifactSearchSource {
        val searchCalls = AtomicInteger(0)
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
        ): List<ArtifactSearchResult> {
            searchCalls.incrementAndGet()
            return listOf(ArtifactSearchResult(ArtifactCoordinates("g", query)))
        }

        override suspend fun searchArtifactsPage(
            query: String,
            limit: Int,
            offset: Int,
        ): ArtifactSearchPage = ArtifactSearchPage(searchArtifacts(query, limit, offset))

        override suspend fun listVersions(coordinates: ArtifactCoordinates) =
            ArtifactVersionList(coordinates, versions = emptyList(), release = null)

        override suspend fun searchByClassName(fqcn: String, limit: Int): List<ClassMatch> = emptyList()
    }

    @Test
    fun `clearCache forces the next search to hit the source again`() = runBlocking {
        val source = CountingSource()
        val service = MavenSearchService(
            http = NoopHttp,
            cache = SearchCache(),
            sources = listOf(source),
            sourceIdProvider = { source.id },
        )

        service.searchArtifacts("guava", limit = 10)
        service.searchArtifacts("guava", limit = 10)
        assertEquals(1, source.searchCalls.get())

        service.clearCache()
        service.searchArtifacts("guava", limit = 10)
        assertEquals(2, source.searchCalls.get())
    }
}
