package dev.felix.mavensearch.service

import dev.felix.mavensearch.cache.SearchCache
import dev.felix.mavensearch.model.ArtifactCoordinates
import dev.felix.mavensearch.model.ArtifactSearchPage
import dev.felix.mavensearch.model.ArtifactSearchResult
import dev.felix.mavensearch.model.ArtifactVersion
import dev.felix.mavensearch.model.ArtifactVersionList
import dev.felix.mavensearch.model.ClassMatch
import dev.felix.mavensearch.net.BinaryRange
import dev.felix.mavensearch.net.HttpFetcher
import dev.felix.mavensearch.net.HttpResult
import dev.felix.mavensearch.source.ArtifactSearchSource
import dev.felix.mavensearch.source.SourceCapability
import dev.felix.mavensearch.verify.JarProbeException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

/**
 * Service 层编排逻辑的离线测试。
 *
 * 依赖全部走构造注入，因此不需要 IDE 平台、不会联网。
 */
class MavenSearchServiceTest {

    private object NoopHttp : HttpFetcher {
        override suspend fun get(url: String, accept: String, timeoutMs: Int) = HttpResult(404, "")
        override suspend fun getSuffix(url: String, suffixBytes: Int, timeoutMs: Int) =
            BinaryRange(ByteArray(0), 0, 0, 404)
        override suspend fun getRange(url: String, start: Long, end: Long, timeoutMs: Int) =
            BinaryRange(ByteArray(0), 0, 0, 404)
    }

    private class FakeSource(
        override val id: String = MavenSearchService.SOURCE_CENTRAL_FAST,
        override val displayName: String = "Fake",
    ) : ArtifactSearchSource {
        val searchCalls = AtomicInteger(0)
        val versionCalls = AtomicInteger(0)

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
            return listOf(ArtifactSearchResult(ArtifactCoordinates("g", query), versionCount = 3))
        }

        override suspend fun searchArtifactsPage(
            query: String,
            limit: Int,
            offset: Int,
        ): ArtifactSearchPage =
            ArtifactSearchPage(searchArtifacts(query, limit, offset), totalFound = 999)

        override suspend fun listVersions(coordinates: ArtifactCoordinates): ArtifactVersionList {
            versionCalls.incrementAndGet()
            return ArtifactVersionList(
                coordinates = coordinates,
                versions = listOf(ArtifactVersion("1.0", isRelease = true)),
                release = "1.0",
            )
        }

        override suspend fun searchByClassName(fqcn: String, limit: Int): List<ClassMatch> = emptyList()
    }

    private fun service(
        source: ArtifactSearchSource,
        cache: SearchCache = SearchCache(),
    ): MavenSearchService = MavenSearchService(
        http = NoopHttp,
        cache = cache,
        sources = listOf(source),
        sourceIdProvider = { source.id },
    )

    @Test
    fun `keyword search is cached per query`() = runBlocking {
        val source = FakeSource()
        val service = service(source)

        val first = service.searchArtifacts("guava", limit = 50)
        val second = service.searchArtifacts("guava", limit = 50)

        assertEquals(999, first.totalFound)
        assertEquals(999, second.totalFound)
        assertEquals(1, source.searchCalls.get())
    }

    /** O2：release 解析走带缓存的 listVersions，不会重复拉 metadata。 */
    @Test
    fun `release resolution is cached across callers`() = runBlocking {
        val source = FakeSource()
        val service = service(source)
        val coordinates = ArtifactCoordinates("g", "a")

        assertEquals("1.0", service.listVersions(coordinates).release)
        assertEquals("1.0", service.listVersions(coordinates).release)

        assertEquals(1, source.versionCalls.get())
    }

    @Test
    fun `verify without a release version fails instead of reporting absence`() {
        val source = object : ArtifactSearchSource by FakeSource() {
            override suspend fun listVersions(coordinates: ArtifactCoordinates) =
                ArtifactVersionList(coordinates, versions = emptyList(), release = null)
        }
        val service = service(source)

        assertThrows(JarProbeException::class.java) {
            runBlocking { service.verifyClass(ArtifactCoordinates("g", "a"), null, "g.A") }
        }
    }
}