package dev.felix.mavensearch.ui

import com.intellij.ui.SimpleListCellRenderer
import dev.felix.mavensearch.model.ArtifactCoordinates
import dev.felix.mavensearch.source.ArtifactSearchSource
import javax.swing.JList

/** artifact 列表里的一行。关键词结果和类名反查结果共用同一套渲染。 */
internal data class ArtifactRow(
    val coordinates: ArtifactCoordinates,
    val hint: String? = null,
    val matchedClassName: String? = null,
    val relocated: Boolean = false,
    /** 类名反查时用于校验的版本。 */
    val verifyVersion: String? = null,
    /** 索引报告的打包类型，决定能否直接扫描归档校验。 */
    val packaging: String? = null,
    /** null = 未校验/进行中，true = 归档中确实存在该类，false = 确认不存在。 */
    val verified: Boolean? = null,
    /** 校验本身失败（网络错误、打包类型不支持等），区别于“确认不包含该类”。 */
    val verifyFailed: Boolean = false,
    /** 本次搜索没有对它发起校验（超出自动校验上限），区别于“校验中”。 */
    val verifySkipped: Boolean = false,
)

/** 数据源下拉框的条目。 */
internal data class SourceItem(val source: ArtifactSearchSource) {
    val displayName: String get() = source.displayName

    /** 该数据源支持的全部能力，供模式下拉框过滤。 */
    val capabilities: Set<dev.felix.mavensearch.source.SourceCapability>
        get() = source.capabilities
}

/** 下拉框渲染器。`SimpleListCellRenderer.create` 在新版本已弃用，直接用匿名子类。 */
internal fun <T> listCellRenderer(toText: (T?) -> String): SimpleListCellRenderer<T> =
    object : SimpleListCellRenderer<T>() {
        override fun customize(
            list: JList<out T>,
            value: T?,
            index: Int,
            selected: Boolean,
            hasFocus: Boolean,
        ) {
            text = toText(value)
        }
    }
