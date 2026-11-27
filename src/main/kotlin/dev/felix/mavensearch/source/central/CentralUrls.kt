package dev.felix.mavensearch.source.central

import dev.felix.mavensearch.model.ArtifactCoordinates
import java.net.URLEncoder

object CentralUrls {
    /** 新版 Central 兼容端点：实测更快、更稳，且 latestVersion 索引更新。 */
    const val NEW_SOLR = "https://central.sonatype.com/solrsearch/select"

    /** Legacy 端点：索引更全，也是目前唯一还带类名（fc:）索引的地方。 */
    const val LEGACY_SOLR = "https://search.maven.org/solrsearch/select"

    const val REPO1 = "https://repo1.maven.org/maven2"

    /**
     * 制品仓库候选列表，按顺序兜底。
     *
     * repo1 偶发抖动或被墙时，版本列表与 jar 校验要能换一个等价仓库继续，
     * 而不是整块功能不可用。第二个是 Apache 官方别名，内容与 repo1 一致。
     */
    val REPOSITORIES: List<String> = listOf(
        REPO1,
        "https://repo.maven.apache.org/maven2",
    )

    fun enc(value: String): String = URLEncoder.encode(value, Charsets.UTF_8)

    /**
     * 把用户输入转成 Solr 查询串。
     * - `g:a` 形式 → `g:"g" AND a:"a"`
     * - 其余 → 转义后的裸关键词
     *
     * 两段都必须先 [escapeLucene] 再拼进引号：否则 `a"b:c` 这类输入会拼出
     * 引号未闭合的畸形 query，被服务端 400 或语义错乱。
     */
    fun keywordQuery(raw: String): String {
        val text = raw.trim()
        val colon = text.indexOf(':')
        if (colon > 0 && colon < text.length - 1 && !text.contains(' ')) {
            val groupId = text.substring(0, colon).trim()
            val artifactId = text.substring(colon + 1).trim()
            if (groupId.isNotEmpty() && artifactId.isNotEmpty()) {
                return "g:\"${escapeLucene(groupId)}\" AND a:\"${escapeLucene(artifactId)}\""
            }
        }
        return escapeLucene(text)
    }

    fun versionListUrl(
        coordinates: ArtifactCoordinates,
        repositoryBase: String = REPO1,
    ): String = "$repositoryBase/${coordinates.directoryPath}/maven-metadata.xml"

    /**
     * Lucene 保留字符必须转义，否则用户输入 `spring:boot` 之类会直接 400。
     * 每个 `&`/`|` 单独转义，顺带覆盖 `&&`、`||`。
     */
    private const val LUCENE_SPECIAL = "+-&|!(){}[]^\"~*?:\\/"

    fun escapeLucene(value: String): String = buildString {
        for (ch in value) {
            if (ch in LUCENE_SPECIAL) append('\\')
            append(ch)
        }
    }

    /** artifact 归档的下载地址；[extension] 由 packaging 决定（jar/aar/war…）。 */
    fun archiveUrl(
        coordinates: ArtifactCoordinates,
        version: String,
        extension: String = "jar",
        repositoryBase: String = REPO1,
    ): String = "$repositoryBase/${coordinates.directoryPath}/$version/" +
        "${coordinates.artifactId}-$version.$extension"
}