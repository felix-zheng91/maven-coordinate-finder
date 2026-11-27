package dev.felix.mavensearch.service

import com.intellij.openapi.Disposable
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import dev.felix.mavensearch.cache.SearchCache
import dev.felix.mavensearch.model.ArtifactCoordinates
import dev.felix.mavensearch.model.ArtifactSearchPage
import dev.felix.mavensearch.model.ArtifactVersionList
import dev.felix.mavensearch.model.ClassSearchOutcome
import dev.felix.mavensearch.net.HttpFetcher
import dev.felix.mavensearch.net.IntellijHttpFetcher
import dev.felix.mavensearch.search.ClassFallbackSearch
import dev.felix.mavensearch.settings.MavenSearchSettings
import dev.felix.mavensearch.source.ArtifactSearchSource
import dev.felix.mavensearch.source.ClassIndexUnavailableException
import dev.felix.mavensearch.source.MavenCentralSource
import dev.felix.mavensearch.source.SourceCapability
import dev.felix.mavensearch.source.central.CentralUrls
import dev.felix.mavensearch.source.supports
import dev.felix.mavensearch.verify.JarClassVerifier
import dev.felix.mavensearch.verify.JarProbeException

/**
 * application 级服务：搜索结果与项目无关，缓存应当跨项目共享。
 *
 * 依赖全部从构造函数注入（[http]、[sources]、[cache]），默认参数才去查
 * 全局单例。这样 Service 层的编排逻辑可以在纯单元测试里离线验证，
 * 不需要启动 IDE 平台。
 */
@Service(Service.Level.APP)
class MavenSearchService(
    private val http: HttpFetcher = IntellijHttpFetcher(),
    private val cache: SearchCache = SearchCache(),
    sources: List<ArtifactSearchSource>? = null,
    /** 当前数据源 id 的来源。默认读设置，测试里可以固定住而不碰平台单例。 */
    private val sourceIdProvider: () -> String = {
        MavenSearchSettings.getInstance().state.sourceId
    },
) : Disposable {

    private val sources: Map<String, ArtifactSearchSource> = (
        sources ?: listOf(
            MavenCentralSource(
                http = http,
                // 默认源：legacy 排序更好，失败时回退到更快的新端点
                primaryEndpoint = CentralUrls.LEGACY_SOLR,
                fallbackEndpoint = CentralUrls.NEW_SOLR,
                id = SOURCE_CENTRAL,
                displayName = "Maven Central",
                timeoutMs = { MavenSearchSettings.getInstance().state.requestTimeoutMs },
                repositoriesProvider = ::repositoryChain,
            ),
            MavenCentralSource(
                http = http,
                // 备用源：新端点优先（更快），失败时回退到 legacy
                primaryEndpoint = CentralUrls.NEW_SOLR,
                fallbackEndpoint = CentralUrls.LEGACY_SOLR,
                id = SOURCE_CENTRAL_FAST,
                displayName = "Maven Central (Fast)",
                timeoutMs = { MavenSearchSettings.getInstance().state.requestTimeoutMs },
                repositoriesProvider = ::repositoryChain,
            ),
        )
    ).associateBy { it.id }

    /**
     * 仓库候选链：设置里的首选仓库在前，官方仓库兜底。
     * 之前 repo1 是硬编码常量，私有仓库/镜像无法接入。
     */
    private fun repositoryChain(): List<String> {
        val preferred = MavenSearchSettings.getInstance().state.repositoryBase
            .trim()
            .trimEnd('/')
            .ifEmpty { CentralUrls.REPO1 }
        return (listOf(preferred) + CentralUrls.REPOSITORIES).distinct()
    }

    private val jarVerifier = JarClassVerifier(http, repositories = ::repositoryChain)

    /** 类名索引失效时的降级搜索：新端点找候选 + jar 内容校验。 */
    private val classFallback = ClassFallbackSearch(
        keywordSearch = { query, limit -> stableSource.searchArtifacts(query, limit) },
        // 走带缓存的 listVersions，而不是直连数据源：metadata 只拉一次，
        // 降级路径里 20 个候选不会各拉一次。
        //
        // 单个候选拿不到 metadata（404/网络问题）只说明**这个候选**无法用 release
        // 校验，不该中止整次降级搜索——返回 null 让该候选被跳过即可。
        // 网络级故障仍会向上抛，由调用方显示为请求失败。
        releaseResolver = { coordinates ->
            try {
                listVersions(coordinates).release
            } catch (e: ClassIndexUnavailableException) {
                throw e
            } catch (e: dev.felix.mavensearch.net.HttpException) {
                null
            }
        },
        verifier = jarVerifier,
    )

    /** 新端点优先的源，不依赖 legacy 索引。 */
    private val stableSource: ArtifactSearchSource
        get() = sources.getValue(SOURCE_CENTRAL_FAST)

    val availableSources: List<ArtifactSearchSource>
        get() = sources.values.toList()

    /** 设置里的 id 失效时回退到主数据源。 */
    val currentSource: ArtifactSearchSource
        get() = sources[sourceIdProvider()] ?: sources.getValue(SOURCE_CENTRAL)

    suspend fun searchArtifacts(
        query: String,
        limit: Int,
        offset: Int = 0,
    ): ArtifactSearchPage {
        val source = currentSource
        return cache.getOrLoad("${source.id}|kw|$query|$limit|$offset") {
            source.searchArtifactsPage(query, limit, offset)
        }
    }

    suspend fun listVersions(coordinates: ArtifactCoordinates): ArtifactVersionList {
        val source = currentSource
        return cache.getOrLoad("${source.id}|ver|${coordinates.id}") {
            source.listVersions(coordinates)
        }
    }

    suspend fun searchByClassName(fqcn: String, limit: Int): ClassSearchOutcome {
        val source = currentSource
        check(source.supports(SourceCapability.CLASS_SEARCH)) {
            "${source.displayName} does not support class name search"
        }

        return try {
            val matches = cache.getOrLoad("${source.id}|cls|$fqcn|$limit") {
                source.searchByClassName(fqcn, limit)
            }
            ClassSearchOutcome(matches, degraded = false)
        } catch (e: ClassIndexUnavailableException) {
            // 索引失效：走独立于索引的 jar 校验路径。
            // 降级路径自身的失败不在这里吞掉，交给调用方显示成请求失败。
            val matches = cache.getOrLoad("fallback|cls|$fqcn|$limit") {
                classFallback.search(fqcn, limit)
            }
            ClassSearchOutcome(matches, degraded = true)
        }
    }

    /**
     * 独立校验：读取 jar 中央目录，确认 [fqcn] 是否真实存在。
     * 不依赖任何搜索索引；[version] 为空时用该 artifact 的 release 版本。
     *
     * 返回 `false` 只表示“确认不存在”。网络失败、版本无法确定等情况抛异常，
     * 由调用方显示为“校验失败”，绝不伪装成“不存在”。
     */
    suspend fun verifyClass(
        coordinates: ArtifactCoordinates,
        version: String?,
        fqcn: String,
        packaging: String? = null,
    ): Boolean {
        // 走带缓存的 listVersions：同一 artifact 的 release 只解析一次
        val resolved = version
            ?: listVersions(coordinates).release
            ?: throw JarProbeException("no release version for ${coordinates.id}")
        return jarVerifier.contains(coordinates, resolved, fqcn, packaging)
    }

    /**
     * 清空所有缓存。
     *
     * 刚发布的 artifact 在 TTL（默认 5 分钟）内查不到，用户需要一条自救路径；
     * 之前 invalidateSource 全仓库无调用，等于缓存只能等过期。
     */
    fun clearCache() {
        cache.clear()
        // 校验结论有独立的 10 分钟缓存；只清搜索缓存的话「刷新」清不掉 ✓/✗
        jarVerifier.clearCache()
    }

    override fun dispose() = Unit

    companion object {
        const val SOURCE_CENTRAL = "maven-central"
        const val SOURCE_CENTRAL_FAST = "maven-central-fast"

        fun getInstance(): MavenSearchService = service()
    }
}