package dev.felix.mavensearch.verify

/**
 * **当前仓库**没有这个归档（404 / 410 / 416）。
 *
 * 与 [JarProbeException]（载荷无法解释）和 [dev.felix.mavensearch.net.HttpException]
 * （网络/服务端故障）不同：它只否定「这个仓库」，不能直接推断「所有仓库都没有」。
 * 私有 Nexus 未代理某 artifact 时就会返回 404。
 */
class MissingArtifactException(message: String, val statusCode: Int) : Exception(message)
