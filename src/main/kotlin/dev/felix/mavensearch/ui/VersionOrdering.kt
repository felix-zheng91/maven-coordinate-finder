package dev.felix.mavensearch.ui

import dev.felix.mavensearch.model.ArtifactVersion

/**
 * 版本号排序。
 *
 * Maven 版本不是纯字典序：`1.10` 大于 `1.9`，`10.0-rc1` 小于 `10.0`，
 * 而 `33.7.2-jre` 大于 `33.7.2-android`。这里按 Maven 的比较语义处理三件事：
 * 1. 数字段按数值比、文本段按字典序比；
 * 2. 已知的预发布限定词（alpha/beta/milestone/rc/snapshot）排在正式版**之前**；
 * 3. 其他限定词（jre/android/…）按字典序排，且排在正式版之后。
 */
internal object VersionOrdering : Comparator<ArtifactVersion> {

    /** 预发布限定词：越靠前越旧。 */
    private val PRE_RELEASE = listOf("alpha", "beta", "milestone", "rc", "snapshot")

    override fun compare(a: ArtifactVersion, b: ArtifactVersion): Int =
        compareVersions(a.version, b.version)

    fun compareVersions(left: String, right: String): Int {
        val a = tokenize(left)
        val b = tokenize(right)
        for (index in 0 until minOf(a.size, b.size)) {
            val result = compareTokens(a[index], b[index])
            if (result != 0) return result
        }
        if (a.size == b.size) return 0

        // 前缀相同、长度不同：多出来的那一段决定“是续版本还是预发布”。
        val longer = if (a.size > b.size) a else b
        val extra = longer[minOf(a.size, b.size)]
        val longerIsGreater = when (extra) {
            // 1.0 < 1.0.1
            is Int -> true
            // 10.0-rc1 < 10.0
            is String -> !isPreRelease(extra)
            else -> true
        }
        val sign = if (a.size > b.size) 1 else -1
        return if (longerIsGreater) sign else -sign
    }

    private fun compareTokens(x: Any, y: Any): Int = when {
        x is Int && y is Int -> x.compareTo(y)
        // 数字段（1.0.1 的 .1）比文本段（-rc）更新
        x is Int -> 1
        y is Int -> -1
        else -> compareQualifiers(x.toString(), y.toString())
    }

    /** 两个限定词：预发布词排最前，其次是正式版（空），最后是其他限定词。 */
    private fun compareQualifiers(x: String, y: String): Int {
        val rankX = rankOf(x)
        val rankY = rankOf(y)
        if (rankX != rankY || isPreRelease(x) || isPreRelease(y)) {
            return rankX.compareTo(rankY)
        }
        return x.compareTo(y)
    }

    private fun rankOf(qualifier: String): Int {
        val index = PRE_RELEASE.indexOf(qualifier.lowercase())
        // 正式版（空串）与任意其他限定词都排在所有预发布词之后
        return if (index >= 0) index else PRE_RELEASE.size
    }

    private fun isPreRelease(qualifier: String): Boolean =
        qualifier.lowercase() in PRE_RELEASE

    /** 切成数字段与字母段；分隔符（`.`、`-`、`_`）丢弃。 */
    private fun tokenize(version: String): List<Any> {
        val tokens = ArrayList<Any>()
        val buffer = StringBuilder()
        var digits = false
        for (ch in version) {
            when {
                ch.isDigit() -> {
                    if (buffer.isNotEmpty() && !digits) {
                        tokens += buffer.toString()
                        buffer.clear()
                    }
                    digits = true
                    buffer.append(ch)
                }

                ch.isLetter() -> {
                    if (buffer.isNotEmpty() && digits) {
                        tokens += buffer.toString().toIntOrNull() ?: buffer.toString()
                        buffer.clear()
                    }
                    digits = false
                    buffer.append(ch)
                }

                else -> {
                    if (buffer.isNotEmpty()) {
                        tokens += if (digits) {
                            buffer.toString().toIntOrNull() ?: buffer.toString()
                        } else {
                            buffer.toString()
                        }
                        buffer.clear()
                    }
                }
            }
        }
        if (buffer.isNotEmpty()) {
            tokens += if (digits) {
                buffer.toString().toIntOrNull() ?: buffer.toString()
            } else {
                buffer.toString()
            }
        }
        return tokens
    }
}
