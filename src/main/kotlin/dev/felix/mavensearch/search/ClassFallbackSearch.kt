package dev.felix.mavensearch.search

import dev.felix.mavensearch.model.ArtifactCoordinates
import dev.felix.mavensearch.model.ArtifactSearchResult
import dev.felix.mavensearch.model.ClassMatch
import dev.felix.mavensearch.verify.ClassVerifier
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope

/**
 * 类名索引不可用时的降级搜索。
 *
 * 思路：用简单类名在稳定端点上找候选 artifact，然后逐个读取 jar 中央目录，
 * 只有 jar 里真的存在这个 `.class` 才返回。召回率不高（简单类名不一定出现在
 * artifact 名称里），但**每一条结果都是经过 jar 内容验证的**，不会给错坐标。
 *
 * 失败语义：本类**不吞异常**。候选搜索或 jar 验证失败时会向上抛出，
 * 调用方据此显示“请求失败”，而不是把“没查到”说成“不存在”。
 * 只有 `null` 版本（artifact 没有 release 版本）这类确定结论才会被跳过。
 *
 * 并发：这里不再自己限流。jar 探测的并发闸门统一由 [ClassVerifier] 的实现持有，
 * 否则面板校验与降级搜索各算各的上限，合起来会把 repo1 打到限流。
 */
class ClassFallbackSearch(
    private val keywordSearch: suspend (query: String, limit: Int) -> List<ArtifactSearchResult>,
    private val releaseResolver: suspend (coordinates: ArtifactCoordinates) -> String?,
    private val verifier: ClassVerifier,
) {
    suspend fun search(fqcn: String, limit: Int): List<ClassMatch> = coroutineScope {
        val simpleName = fqcn.substringAfterLast('.').substringBefore('$')
        if (simpleName.isBlank()) return@coroutineScope emptyList()

        val candidates = keywordSearch(simpleName, MAX_CANDIDATES)

        candidates.map { candidate ->
            async {
                // 优先用 maven-metadata.xml 的 <release>：搜索索引的 latestVersion
                // 实测会滞后数月（见 README），拿它去探测 jar 会 404 或验到旧版本。
                // 索引值只在 metadata 拿不到时兜底。
                val version = releaseResolver(candidate.coordinates)
                    ?: candidate.latestVersion
                    ?: return@async null
                if (!verifier.contains(candidate.coordinates, version, fqcn)) {
                    return@async null
                }
                ClassMatch(
                    coordinates = candidate.coordinates,
                    matchedClassNames = listOf(fqcn),
                    confidence = ClassMatch.Confidence.EXACT,
                    matchedVersion = version,
                )
            }
        }.awaitAll().filterNotNull().take(limit)
    }

    private companion object {
        const val MAX_CANDIDATES = 20
    }
}
