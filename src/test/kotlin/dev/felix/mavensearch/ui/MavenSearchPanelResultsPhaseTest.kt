package dev.felix.mavensearch.ui

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.ui.components.JBList
import dev.felix.mavensearch.i18n.MavenSearchBundle
import org.junit.Assert.assertNotEquals

/**
 * 结果框必须能表达"正在进行 / 没有命中 / 失败 / 空态"四种不同情况。
 *
 * 之前的实现只在状态栏写字，结果框在整个请求往返期间一直显示上一次的内容，
 * 用户敲完关键词后看不到任何变化，无法判断搜索到底有没有发出去。
 */
class MavenSearchPanelResultsPhaseTest : BasePlatformTestCase() {

    fun testSearchingReplacesPreviousContentAndSaysWhatIsRunning() {
        val panel = MavenSearchPanel(project)
        try {
            val list: JBList<ArtifactRow> = firstField(panel, "artifactList")
            val model: Any = firstField(panel, "artifactModel")

            invokePrivate(panel, "showSearching", "guava")

            val text = list.emptyText.text
            assertTrue("等待期间结果框应说明正在搜索，实际: $text", text.contains("guava"))
            assertTrue("应显示进行时态，实际: $text", text.contains("Searching", ignoreCase = true))
            // 旧结果必须先清空，否则"搜索中"和上一轮的命中会同时可见
            assertEquals(0, list.model.size)
            assertNotNull(model)
        } finally {
            panel.dispose()
        }
    }

    fun testFinishingWithoutRowsSaysNothingWasFoundInsteadOfStayingOnSearching() {
        val panel = MavenSearchPanel(project)
        try {
            val list: JBList<ArtifactRow> = firstField(panel, "artifactList")

            invokePrivate(panel, "showSearching", "definitely-no-such-artifact")
            invokePrivate(panel, "finishSearching")

            val text = list.emptyText.text
            val searching = MavenSearchBundle.message("artifact.searching", "definitely-no-such-artifact", "1.0")
            assertNotEquals(searching, text)
            assertFalse("落定后不得再显示进行中，实际: $text", text.contains("Searching", ignoreCase = true))
            assertTrue(
                "空结果应说明没找到，实际: $text",
                text.contains("definitely-no-such-artifact"),
            )
        } finally {
            panel.dispose()
        }
    }

    fun testClearingInputRestoresTheInitialEmptyState() {
        val panel = MavenSearchPanel(project)
        try {
            val list: JBList<ArtifactRow> = firstField(panel, "artifactList")

            invokePrivate(panel, "showSearching", "guava")
            invokePrivate(panel, "clearResults")

            assertEquals(MavenSearchBundle.message("artifact.empty"), list.emptyText.text)
        } finally {
            panel.dispose()
        }
    }

    fun testFailureTextCarriesTheActualErrorInsteadOfTheEmptyHint() {
        val panel = MavenSearchPanel(project)
        try {
            val list: JBList<ArtifactRow> = firstField(panel, "artifactList")

            invokePrivate(panel, "showError", IllegalStateException("HTTP 503"))

            val text = list.emptyText.text
            assertTrue("失败原因应进入结果框，实际: $text", text.contains("HTTP 503"))
            assertNotEquals(MavenSearchBundle.message("artifact.empty"), text)
        } finally {
            panel.dispose()
        }
    }

    private fun invokePrivate(panel: MavenSearchPanel, name: String, vararg args: Any?) {
        val method = MavenSearchPanel::class.java.declaredMethods.first {
            it.name == name && it.parameterCount == args.size
        }
        method.isAccessible = true
        method.invoke(panel, *args)
    }

    private fun <T> firstField(panel: MavenSearchPanel, name: String): T {
        val field = MavenSearchPanel::class.java.getDeclaredField(name)
        field.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        return field.get(panel) as T
    }
}
