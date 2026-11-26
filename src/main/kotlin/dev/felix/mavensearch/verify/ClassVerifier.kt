package dev.felix.mavensearch.verify

import dev.felix.mavensearch.model.ArtifactCoordinates

/**
 * 独立确认某个坐标的 jar 中是否存在指定类。
 *
 * 实现允许抛异常表示「无法确认」（网络故障、5xx、响应不可解析）。
 * 调用方必须把异常与 `false`（确认不存在）区别对待，不能吞成 `false`。
 */
fun interface ClassVerifier {
    suspend fun contains(coordinates: ArtifactCoordinates, version: String, fqcn: String): Boolean
}
