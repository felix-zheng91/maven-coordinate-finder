package dev.felix.mavensearch.verify

/**
 * jar 载荷无法解释（不是合法 ZIP、中央目录取不到）。
 *
 * 与「jar 里没有这个类」严格区分：这表示**无法确认**，调用方不应据此丢弃候选。
 */
class JarProbeException(message: String) : Exception(message)
