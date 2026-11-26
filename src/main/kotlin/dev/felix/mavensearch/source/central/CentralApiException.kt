package dev.felix.mavensearch.source.central

/**
 * Solr 响应明确报告失败（顶层 `error` 对象，或 `responseHeader.status != 0`）。
 *
 * 与「查询成功但没有命中」严格区分：后者返回空列表，前者必须让调用方看到错误，
 * 否则真实的解析/服务端故障会被伪装成“未找到匹配的 artifact”。
 */
class CentralApiException(
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause)
