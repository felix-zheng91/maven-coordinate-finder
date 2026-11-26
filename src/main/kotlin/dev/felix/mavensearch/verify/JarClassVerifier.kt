package dev.felix.mavensearch.verify

import dev.felix.mavensearch.cache.SearchCache
import dev.felix.mavensearch.model.ArtifactCoordinates
import dev.felix.mavensearch.net.BinaryRange
import dev.felix.mavensearch.net.HttpException
import dev.felix.mavensearch.net.HttpFetcher
import dev.felix.mavensearch.source.central.CentralUrls
import kotlinx.coroutines.delay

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
    /** 制品仓库候选，按顺序兜底：repo1 抖动时换等价仓库，而不是让校验整块失败。 */
    private val repositories: List<String> = CentralUrls.REPOSITORIES,
) : ClassVerifier {
    /**
     * 使用带 TTL/容量上限的缓存，而不是无限增长的裸 map：
     * 长期使用下条目数有界，且错误结论不会永久驻留。
     */
    private val cache = SearchCache(maxEntries = MAX_CACHED_RESULTS, ttlMs = CACHE_TTL_MS)

    override suspend fun contains(
        coordinates: ArtifactCoordinates,
        version: String,
        fqcn: String,
    ): Boolean {
        val classPath = fqcn.replace('.', '/') + ".class"
        val key = "${coordinates.id}:$version|$classPath"
        // 只有确定结论才会被 cache 记住；loader 抛出的异常不会产生缓存条目。
        return cache.getOrLoad(key) { probeWithRepoFallback(coordinates, version, classPath) }
    }

    /**
     * 逐个仓库重试：只有“端点不可用”类故障才换仓库；
     * 一旦某个仓库给出确定答案（存在 / 不存在），立刻返回。
     */
    private suspend fun probeWithRepoFallback(
        coordinates: ArtifactCoordinates,
        version: String,
        classPath: String,
    ): Boolean {
        var lastError: HttpException? = null
        for ((index, base) in repositories.withIndex()) {
            val url = CentralUrls.jarUrl(coordinates, version, base)
            try {
                return probe(url, classPath)
            } catch (e: HttpException) {
                lastError = e
                if (index < repositories.lastIndex) delay(RETRY_DELAY_MS)
            }
        }
        throw lastError ?: HttpException("no repository available")
    }

    private suspend fun probe(url: String, classPath: String): Boolean {
        val tail = http.getSuffix(url, TAIL_BYTES, timeoutMs())
        if (!hasUsablePayload(tail.statusCode)) return false

        val location = ZipCentralDirectory.locate(tail.bytes, tail.startOffset, tail.totalSize)
            ?: throw JarProbeException("no ZIP central directory in $url")

        val cdBytes = centralDirectory(url, location, tail)
        return ZipCentralDirectory.containsEntry(cdBytes, classPath)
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
        const val CACHE_TTL_MS = 10 * 60_000L
    }
}