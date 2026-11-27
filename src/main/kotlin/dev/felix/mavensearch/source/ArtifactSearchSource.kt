package dev.felix.mavensearch.source

import dev.felix.mavensearch.model.ArtifactCoordinates
import dev.felix.mavensearch.model.ArtifactSearchPage
import dev.felix.mavensearch.model.ArtifactSearchResult
import dev.felix.mavensearch.model.ArtifactVersionList
import dev.felix.mavensearch.model.ClassMatch

interface ArtifactSearchSource {
    val id: String
    val displayName: String
    val capabilities: Set<SourceCapability>

    suspend fun searchArtifacts(query: String, limit: Int, offset: Int = 0): List<ArtifactSearchResult>

    /**
     * 带总命中数的搜索。[totalFound] 为 null 表示数据源不报告该信息。
     * 默认实现丢弃总数，只有能拿到 numFound 的数据源才覆盖。
     */
    suspend fun searchArtifactsPage(
        query: String,
        limit: Int,
        offset: Int = 0,
    ): ArtifactSearchPage = ArtifactSearchPage(searchArtifacts(query, limit, offset))

    suspend fun listVersions(coordinates: ArtifactCoordinates): ArtifactVersionList

    /**
     * 按完整类名反查。实现必须保证 [ClassMatch.matchedClassNames] 是数据源真实报告的
     * 匹配类名，不允许猜测。
     */
    suspend fun searchByClassName(fqcn: String, limit: Int): List<ClassMatch>
}

fun ArtifactSearchSource.supports(capability: SourceCapability): Boolean =
    capability in capabilities
