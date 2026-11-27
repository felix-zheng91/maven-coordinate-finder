package dev.felix.mavensearch.ui

import com.intellij.ui.ColoredListCellRenderer
import com.intellij.ui.SimpleTextAttributes
import dev.felix.mavensearch.i18n.MavenSearchBundle
import javax.swing.JList

internal class ArtifactCellRenderer : ColoredListCellRenderer<ArtifactRow>() {
    override fun customizeCellRenderer(
        list: JList<out ArtifactRow>,
        value: ArtifactRow,
        index: Int,
        selected: Boolean,
        hasFocus: Boolean,
    ) {
        append(value.coordinates.artifactId, SimpleTextAttributes.REGULAR_BOLD_ATTRIBUTES)
        append("  ${value.coordinates.groupId}", SimpleTextAttributes.GRAYED_ATTRIBUTES)

        value.packaging?.takeIf { it.isNotBlank() && it != "jar" }?.let {
            // pom/aar/war 无法直接扫描归档校验，标出打包类型让用户理解为何没有 ✓
            append("  $it", SimpleTextAttributes.GRAYED_SMALL_ATTRIBUTES)
        }
        value.hint?.takeIf { it.isNotBlank() }?.let {
            append("  ·  $it", SimpleTextAttributes.GRAYED_SMALL_ATTRIBUTES)
        }
        value.matchedClassName?.let {
            // 展示"凭什么说这个坐标是对的"，这是类名反查的准确性契约
            append("  ·  $it", SimpleTextAttributes.GRAYED_SMALL_ATTRIBUTES)
        }
        // 四种状态必须互相可区分：之前 false 与 null 都渲染成空白，
        // 用户会把“没验过/没验成”误读成“不存在”。
        when {
            value.verified == true ->
                // 通过读取归档中央目录独立确认过，不依赖搜索索引
                append("  ✓", SimpleTextAttributes.GRAYED_SMALL_ATTRIBUTES)

            value.verified == false ->
                append(
                    "  ✗ " + MavenSearchBundle.message("artifact.verify.absent"),
                    SimpleTextAttributes.GRAYED_SMALL_ATTRIBUTES,
                )

            value.verifyFailed ->
                append(
                    "  ⚠ " + MavenSearchBundle.message("artifact.verify.failed"),
                    SimpleTextAttributes.ERROR_ATTRIBUTES,
                )

            value.verifySkipped ->
                append(
                    "  – " + MavenSearchBundle.message("artifact.verify.skipped"),
                    SimpleTextAttributes.GRAYED_SMALL_ATTRIBUTES,
                )
        }
    }
}
