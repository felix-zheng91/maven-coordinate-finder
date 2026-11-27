package dev.felix.mavensearch.model

import java.util.Locale

/**
 * Maven 的 `packaging` 字段语义。
 *
 * 之前所有 artifact 一律按 `.jar` 去读中央目录：`pom` 打包的 BOM 根本没有归档，
 * `aar`/`war` 里的类在嵌套归档里，直接扫中央目录永远找不到目标 `.class`，
 * 于是这些 artifact 会被稳定判成「确认不存在」——错的是探测方式，不是结论。
 */
object MavenPackaging {

    /** 字段缺失时的默认打包类型：Central 的 `p` 缺省时绝大多数是普通 jar。 */
    private const val DEFAULT = "jar"

    /** 归档文件扩展名；没有归档的打包类型返回 null。 */
    fun extensionOf(packaging: String?): String? = when (val normalized = normalize(packaging)) {
        "pom" -> null
        else -> normalized
    }

    /**
     * 能否用「读取归档中央目录」的方式直接确认某个 `.class` 存在。
     *
     * 只有 `jar` 可以：`aar` 把类放在内层 `classes.jar`，`war` 放在
     * `WEB-INF/classes`，都需要先解出外层归档才能判断。对它们必须报告
     * 「无法确认」，而不是「不存在」。
     */
    fun isDirectlyProbeable(packaging: String?): Boolean = normalize(packaging) == "jar"

    /** 空值按 [DEFAULT] 处理。 */
    private fun normalize(packaging: String?): String {
        val trimmed = packaging?.trim()?.lowercase(Locale.ROOT).orEmpty()
        return trimmed.ifEmpty { DEFAULT }
    }
}
