package dev.felix.mavensearch.source.central

import dev.felix.mavensearch.model.ArtifactCoordinates
import dev.felix.mavensearch.model.ArtifactVersion
import dev.felix.mavensearch.model.ArtifactVersionList
import org.w3c.dom.Element
import java.io.ByteArrayInputStream
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory

/**
 * 解析 repo1.maven.org 的 maven-metadata.xml。
 *
 * 用 metadata 而不是 Solr 的 core=gav 拿版本列表，因为：
 * 1. 一次请求就能拿全量版本，不用翻 16 页；
 * 2. 带 <release> 字段，能区分正式版与 SNAPSHOT；
 * 3. 实测比搜索 API 更快更稳。
 */
object MavenMetadataParser {

    /**
     * DocumentBuilderFactory 的构造与 feature 设置有一定开销，且配置恒定，
     * 因此每个线程复用一个实例（DocumentBuilderFactory 本身不是线程安全的）。
     */
    private val factory = ThreadLocal.withInitial { hardenedFactory() }

    fun parse(xml: String, coordinates: ArtifactCoordinates): ArtifactVersionList {
        val doc = factory.get().newDocumentBuilder()
            .parse(ByteArrayInputStream(xml.toByteArray(Charsets.UTF_8)))

        val versioning = doc.getElementsByTagName("versioning").item(0) as? Element
        val latest = versioning?.childText("latest")
        val release = versioning?.childText("release")

        // 注意：只在 <versioning> 下找 <version>。阿里云等镜像会在 <metadata> 根节点
        // 额外塞一个非标准 <version>，按全文档搜会混进来。
        val versions = versioning?.getElementsByTagName("version")?.let { nodes ->
            (0 until nodes.length).mapNotNull { index ->
                nodes.item(index).textContent?.trim()?.takeIf { it.isNotEmpty() }
            }
        }.orEmpty().distinct()

        return ArtifactVersionList(
            coordinates = coordinates,
            // metadata 里是发布顺序（旧 -> 新），界面约定新版本在前。
            // 只做去重与反序：多分支并行发布（1.x/2.x 交替）时发布顺序本就不是版本序，
            // 这里不做语义排序，避免把 33.7.2-jre 与 33.7.2-android 之类排错。
            versions = versions.asReversed().map {
                ArtifactVersion(version = it, isLatest = it == latest, isRelease = it == release)
            },
            latest = latest,
            release = release,
        )
    }

    /**
     * XML 来自网络，必须关掉外部实体，防 XXE。
     *
     * 除了 legacy 的 feature 开关，再补 JAXP 1.5 的 ACCESS_EXTERNAL_* 属性：
     * 两者是不同层的防护，同时设上，换 XML 实现时仍然生效。
     */
    private fun hardenedFactory(): DocumentBuilderFactory =
        DocumentBuilderFactory.newInstance().apply {
            setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
            setFeature("http://xml.org/sax/features/external-general-entities", false)
            setFeature("http://xml.org/sax/features/external-parameter-entities", false)
            setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false)
            // 某些实现不支持这两个属性，设置失败不应让插件整体不可用
            runCatching { setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "") }
            runCatching { setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "") }
            isXIncludeAware = false
            isExpandEntityReferences = false
        }

    private fun Element.childText(tag: String): String? =
        getElementsByTagName(tag).item(0)?.textContent?.trim()?.takeIf { it.isNotEmpty() }
}
