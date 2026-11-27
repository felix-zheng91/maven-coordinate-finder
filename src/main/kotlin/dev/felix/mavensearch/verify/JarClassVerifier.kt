package dev.felix.mavensearch.verify

import dev.felix.mavensearch.cache.SearchCache
import dev.felix.mavensearch.model.ArtifactCoordinates
import dev.felix.mavensearch.model.MavenPackaging
import dev.felix.mavensearch.net.BinaryRange
import dev.felix.mavensearch.net.HttpException
import dev.felix.mavensearch.net.HttpFetcher
import dev.felix.mavensearch.source.central.CentralUrls
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

/**
 * 类名反查的独立验证器：直接从 repo1 读取 jar 的中央目录，确认某个 `.class` 真实存在。
 *
 * 这条路径不依赖任何搜索索引，因此即使搜索 API 出问题，对已经拿到的候选 artifact
 * 仍然可以给出确定性的答案。最坏情况下只下载约 64KB + 中央目录。
 *
 * 结论三态，调用方必须区分：
 * - `true` / `false`：读到了 jar 内容并给出确定答案（`false` 包含 jar 本身不存在）；
 * - 抛 [HttpException] / [JarProbeException]：**无法确认**（网络故障、5xx、响应不可解析）。
 *   这种情况绝不写进缓存，也绝不当成“该类不存在”。
 */
class JarClassVerifier(
    private val http: HttpFetcher,
    private val timeoutMs: () -> Int = { HttpFetcher.DEFAULT_TIMEOUT_MS },
    /**
     * 制品仓库候选，按顺序兜底：首选仓库（可配置）在前，官方仓库兜底。
     * 用提供者而非固定列表，这样设置变更后无需重建验证器（也就不会丢缓存）。
     */
    private val repositories: () -> List<String> = { CentralUrls.REPOSITORIES },
    /** 同时进行的 jar 探测上限，避免被 repo1 限流。 */
    private val maxParallelProbes: Int = DEFAULT_MAX_PARALLEL_PROBES,
) : ClassVerifier {
    /**
     * 按 `artifact:version` 缓存**解析后的条目名集合**，而不是按类名缓存布尔值。
     *
     * 一个 jar 的中央目录只下载一次，之后同一 artifact 的其它类名在内存里判断即可
     * （maven-metadata.xml 那种一次列出一批类的场景省掉 N-1 次下载）。
     * 仍然带 TTL/容量上限，且只有解析成功的集合才进缓存。
     */
    private val cache = SearchCache(maxEntries = MAX_CACHED_RESULTS, ttlMs = CACHE_TTL_MS)

    /**
     * jar 探测的并发闸门。
     *
     * 之前面板的 5 个校验协程与降级搜索的 6 路并发各管各的，合计最多 11 条
     * 并发连接打向 repo1。现在由验证器统一持有：所有调用方共享这一个上限，
     * 降级搜索因此不再自己维护 Semaphore。
     */
    private val permits = Semaphore(maxParallelProbes)

    override suspend fun contains(
        coordinates: ArtifactCoordinates,
        version: String,
        fqcn: String,
    ): Boolean = contains(coordinates, version, fqcn, packaging = null)

    /**
     * 带打包类型的校验。
     *
     * `pom`/`aar`/`war` 无法通过扫描归档中央目录确认类是否存在
     * （它们的类在嵌套归档里，或者根本没有归档）。这类 artifact 抛
     * [JarProbeException] 表示为「无法确认」，而不是谎报「不存在」。
     */
    suspend fun contains(
        coordinates: ArtifactCoordinates,
        version: String,
        fqcn: String,
        packaging: String?,
    ): Boolean {
        if (!MavenPackaging.isDirectlyProbeable(packaging)) {
            throw JarProbeException(
                "${coordinates.id} is packaged as ${packaging ?: "pom"}; " +
                    "its classes cannot be confirmed by scanning the archive directory",
            )
        }
        val extension = MavenPackaging.extensionOf(packaging) ?: "jar"
        return entries(coordinates, version, extension).contains(fqcn.replace('.', '/') + ".class")
    }

    /**
     * 该 artifact:version 的 jar 内全部条目名。
     *
     * 一次下载服务任意多次类名查询；抛异常表示无法确认（不会被缓存），
     * 返回空集合表示 jar 确定不存在。
     */
    private suspend fun entries(
        coordinates: ArtifactCoordinates,
        version: String,
        extension: String,
    ): Set<String> {
        val key = "${coordinates.id}:$version:$extension"
        return cache.getOrLoad(key) {
            // 只有确定结论才会被记住；loader 抛出的异常不会产生缓存条目。
            probeWithRepoFallback(coordinates, version, extension)
        }
    }

    /**
     * 逐个仓库重试：只有“端点不可用”类故障才换仓库；
     * 一旦某个仓库给出确定答案（存在 / 不存在），立刻返回。
     */
    private suspend fun probeWithRepoFallback(
        coordinates: ArtifactCoordinates,
        version: String,
        extension: String,
    ): Set<String> {
        val candidates = repositories()
        var lastError: HttpException? = null
        for ((index, base) in candidates.withIndex()) {
            val url = CentralUrls.archiveUrl(coordinates, version, extension, base)
            try {
                return permits.withPermit { probe(url) }
            } catch (e: HttpException) {
                lastError = e
                if (index < candidates.lastIndex) delay(RETRY_DELAY_MS)
            }
        }
        throw lastError ?: HttpException("no repository available")
    }

    private suspend fun probe(url: String): Set<String> {
        val tail = http.getSuffix(url, TAIL_BYTES, timeoutMs())
        if (!hasUsablePayload(tail.statusCode)) return emptySet()

        val location = ZipCentralDirectory.locate(tail.bytes, tail.startOffset, tail.totalSize)
            ?: throw JarProbeException("no ZIP central directory in $url")

        val cdBytes = centralDirectory(url, location, tail)
        return ZipCentralDirectory.entryNames(cdBytes).toHashSet()
    }

    /**
     * 取回中央目录字节。
     *
     * 关键点：返回的载荷不一定以请求的偏移为起点——服务器可能忽略 Range 直接返回整个文件
     * （此时 `startOffset == 0`、状态码 200）。因此必须按载荷的绝对起点切片，
     * 绝不能把整个载荷当成中央目录。切不出来时在载荷内重新定位，而不是直接判否。
     */
    private suspend fun centralDirectory(
        url: String,
        location: ZipCentralDirectory.Location,
        tail: BinaryRange,
    ): ByteArray {
        sliceAt(tail.bytes, tail.startOffset, location.offset, location.size)?.let { return it }

        val range = http.getRange(
            url,
            location.offset,
            location.offset + location.size - 1,
            timeoutMs(),
        )
        if (!hasUsablePayload(range.statusCode)) return ByteArray(0)

        sliceAt(range.bytes, range.startOffset, location.offset, location.size)?.let { return it }

        val relocated = ZipCentralDirectory.locate(range.bytes, range.startOffset, range.totalSize)
            ?: throw JarProbeException("central directory range is not a valid ZIP payload: $url")
        return sliceAt(range.bytes, range.startOffset, relocated.offset, relocated.size)
            ?: throw JarProbeException("central directory out of reach in the returned range: $url")
    }

    /**
     * 状态码分类。
     *
     * - 2xx：拿到可用载荷，返回 true
     * - 404 / 410 / 416：jar 确定不存在，返回 false
     * - 其余：抛异常。瞬时故障不能被固化成“该类不存在”
     */
    private fun hasUsablePayload(statusCode: Int): Boolean = when {
        statusCode in 200..299 -> true
        statusCode == 404 || statusCode == 410 || statusCode == 416 -> false
        else -> throw HttpException("HTTP $statusCode while reading jar", statusCode)
    }

    /** 按 [base]（载荷首字节的绝对偏移）切出 `[offset, offset + size)`；越界返回 null。 */
    private fun sliceAt(bytes: ByteArray, base: Long, offset: Long, size: Long): ByteArray? {
        if (offset < base || size <= 0) return null
        val from = offset - base
        if (from + size > bytes.size) return null
        return bytes.copyOfRange(from.toInt(), (from + size).toInt())
    }

    private companion object {
        const val TAIL_BYTES = 64 * 1024
        const val RETRY_DELAY_MS = 150L
        const val MAX_CACHED_RESULTS = 512
        const val DEFAULT_MAX_PARALLEL_PROBES = 4
        const val CACHE_TTL_MS = 10 * 60_000L
    }
}