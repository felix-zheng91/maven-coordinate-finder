package dev.felix.mavensearch.source

import dev.felix.mavensearch.model.ArtifactCoordinates
import dev.felix.mavensearch.model.ArtifactSearchPage
import dev.felix.mavensearch.model.ArtifactSearchResult
import dev.felix.mavensearch.model.ArtifactVersionList
import dev.felix.mavensearch.model.ClassMatch
import dev.felix.mavensearch.net.HttpException
import dev.felix.mavensearch.net.HttpFetcher
import dev.felix.mavensearch.source.central.CentralJsonParser
import dev.felix.mavensearch.source.central.CentralUrls
import dev.felix.mavensearch.source.central.MavenMetadataParser
import kotlinx.coroutines.delay
import java.util.concurrent.atomic.AtomicInteger

/**
 * Maven Central 数据源。
 *
 * 两个端点分工不同，不能混用：
 * - 关键词搜索走 [primaryEndpoint]（新版端点更稳、latestVersion 更新）；
 * - 类名反查固定走 [CentralUrls.LEGACY_SOLR] —— 新版端点的 fc: 索引实测是坏的
 *   （numFound 恒为 10000 且结果无关）；
 * - 版本列表固定走 [CentralUrls.REPOSITORIES] 的 maven-metadata.xml（最权威）。
 */
class MavenCentralSource(
    private val http: HttpFetcher,
    private val primaryEndpoint: String,
    private val fallbackEndpoint: String,
    override val id: String,
    override val displayName: String,
    private val timeoutMs: () -> Int = { HttpFetcher.DEFAULT_TIMEOUT_MS },
    /**
     * 制品仓库候选（提供者）。默认官方仓库；应用可以注入可配置的链。
     * 用提供者而非固定列表，设置变更后无需重建数据源。
     */
    private val repositoriesProvider: () -> List<String> = { CentralUrls.REPOSITORIES },
) : ArtifactSearchSource {

    override val capabilities: Set<SourceCapability> = setOf(
        SourceCapability.KEYWORD_SEARCH,
        SourceCapability.CLASS_SEARCH,
        SourceCapability.VERSION_LIST,
    )

    /**
     * 类名索引连续超时次数。
     *
     * 单次抖动不该触发最昂贵的降级路径（最多 20 个 jar 的 Range 请求），
     * 连续多次拿不到任何响应才认定索引真的不可用。
     */
    private val consecutiveTimeouts = AtomicInteger(0)

    override suspend fun searchArtifacts(
        query: String,
        limit: Int,
        offset: Int,
    ): List<ArtifactSearchResult> =
        searchArtifactsPage(query, limit, offset).docs

    override suspend fun searchArtifactsPage(
        query: String,
        limit: Int,
        offset: Int,
    ): ArtifactSearchPage {
        val luceneQuery = CentralUrls.keywordQuery(query)
        val body = fetchWithFallback { endpoint ->
            "$endpoint?q=${CentralUrls.enc(luceneQuery)}&rows=$limit&start=$offset&wt=json"
        }
        return CentralJsonParser.parseArtifactSearchPage(body)
    }

    override suspend fun listVersions(coordinates: ArtifactCoordinates): ArtifactVersionList {
        val body = fetchWithRepoFallback { base ->
            CentralUrls.versionListUrl(coordinates, base)
        }
        return MavenMetadataParser.parse(body, coordinates)
    }

    override suspend fun searchByClassName(fqcn: String, limit: Int): List<ClassMatch> {
        // hl=true 是硬性要求：没有 highlighting.fch 就无法验证匹配到的到底是不是这个类。
        // 只有 legacy 端点有可用的 fc: 索引，因此这里不能走 fallback。
        val url = "${CentralUrls.LEGACY_SOLR}?q=${CentralUrls.enc("fc:$fqcn")}" +
            "&rows=$limit&wt=json&hl=true&hl.fl=fch&hl.snippets=5"
        val body = try {
            withRetry { http.get(url, timeoutMs = timeoutMs()).requireSuccess().body }
                .also { consecutiveTimeouts.set(0) }
        } catch (e: HttpException) {
            // 只有“索引确实不可用”才交给上层走降级路径：
            // - 404/410：端点或索引已下线；
            // - 连续多次无响应：持续超时/被拦截。
            // 普通 5xx / 429 / 其它 4xx 是瞬时或请求问题，原样上抛走通用错误提示，
            // 既不浪费降级成本，也不把真实错误说成“没有匹配”。
            if (!isIndexUnavailable(e)) throw e
            throw ClassIndexUnavailableException(
                "Maven Central class index unavailable: ${e.message}",
                e,
            )
        }
        return CentralJsonParser.parseClassSearch(body, fqcn)
    }

    /**
     * 先打主端点，失败再换备用端点。
     *
     * 实测：legacy 端点排序明显更好（搜 guava 第一条就是 com.google.guava:guava），
     * 但约 1/5 的请求会超时；新端点稳定但把 guava 排到第 9 位。两者互补。
     */
    /**
     * 每个端点最多尝试 [ATTEMPTS_PER_ENDPOINT] 次。
     *
     * 首轮只等 [FIRST_ATTEMPT_TIMEOUT_CAP_MS]，避免一次挂住的请求把用户按在
     * 4 秒超时上干等；重试时才用完整超时。之前这里完全没有重试，
     * 而版本列表却有，两套策略不一致。
     */
    private suspend fun fetchWithFallback(urlFor: (String) -> String): String {
        val endpoints = listOf(primaryEndpoint, fallbackEndpoint).distinct()
        var lastError: HttpException? = null
        for ((index, endpoint) in endpoints.withIndex()) {
            try {
                return getWithRetry(urlFor(endpoint))
            } catch (e: HttpException) {
                lastError = e
                if (index < endpoints.lastIndex) delay(150)
            }
        }
        throw lastError ?: HttpException("no endpoint available")
    }

    /** 轻量重试：首轮用较短超时快速失败，重试时才允许等满配置的超时。 */
    private suspend fun getWithRetry(url: String): String {
        var lastError: HttpException? = null
        for (attempt in 0 until ATTEMPTS_PER_ENDPOINT) {
            val budget = if (attempt == 0) {
                minOf(timeoutMs(), FIRST_ATTEMPT_TIMEOUT_CAP_MS)
            } else {
                timeoutMs()
            }
            try {
                return http.get(url, timeoutMs = budget).requireSuccess().body
            } catch (e: HttpException) {
                lastError = e
                // 4xx 是确定性结果，重试无意义
                if (e.statusCode != null && e.statusCode in 400..499) throw e
                if (attempt < ATTEMPTS_PER_ENDPOINT - 1) delay(150)
            }
        }
        throw lastError ?: HttpException("request failed")
    }

    /**
     * 版本列表：按候选仓库链顺序尝试。
     *
     * 404 也要换仓库：私有 Nexus 未代理某个 artifact、镜像尚未同步时都会 404，
     * 此时官方仓库往往仍有 metadata。只有**每个**仓库都明确说没有，才是真的没有。
     *
     * 其他 4xx（如 403）表示服务端听懂了但拒绝，换仓库不会变好，直接上抛。
     */
    private suspend fun fetchWithRepoFallback(urlFor: (String) -> String): String {
        val repositories = repositoriesProvider()
        var lastError: HttpException? = null
        var sawDefinitiveMiss = false
        for ((index, base) in repositories.withIndex()) {
            try {
                return withRetry {
                    http.get(urlFor(base), accept = "application/xml", timeoutMs = timeoutMs())
                        .requireSuccess().body
                }
            } catch (e: HttpException) {
                lastError = e
                val missing = e.statusCode == 404 || e.statusCode == 410
                if (!missing && !isEndpointUnavailable(e)) throw e
                if (missing) sawDefinitiveMiss = true
                if (index < repositories.lastIndex) delay(150)
            }
        }
        if (sawDefinitiveMiss) throw lastError ?: HttpException("metadata not found")
        throw lastError ?: HttpException("no repository available")
    }

    /** repo1 偶发失败，单次退避重试能显著改善体感；4xx 不重试。 */
    private suspend fun <T> withRetry(block: suspend () -> T): T =
        try {
            block()
        } catch (e: HttpException) {
            if (e.statusCode != null && e.statusCode in 400..499) throw e
            delay(400)
            block()
        }

    /** 类名索引是否真的不可用。见 [searchByClassName] 的判定说明。 */
    private fun isIndexUnavailable(e: HttpException): Boolean = when {
        e.statusCode == 404 || e.statusCode == 410 -> true
        e.statusCode == null -> consecutiveTimeouts.incrementAndGet() >= MAX_CONSECUTIVE_TIMEOUTS
        else -> false
    }

    /**
     * 端点级不可用：无状态码（连不上/超时）或 5xx / 429。
     * 4xx 表示服务端听懂了请求但拒绝，不属于“端点不可用”。
     */
    private fun isEndpointUnavailable(e: HttpException): Boolean =
        e.statusCode == null || e.statusCode >= 500 || e.statusCode == 429

    private companion object {
        const val MAX_CONSECUTIVE_TIMEOUTS = 2
        const val ATTEMPTS_PER_ENDPOINT = 2
        const val FIRST_ATTEMPT_TIMEOUT_CAP_MS = 2_000
    }
}