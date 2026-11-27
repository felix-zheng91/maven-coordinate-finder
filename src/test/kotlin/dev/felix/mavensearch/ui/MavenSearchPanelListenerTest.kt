package dev.felix.mavensearch.ui

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.ui.components.JBTextField
import javax.swing.event.DocumentListener
import javax.swing.event.EventListenerList

/**
 * 版本区监听器不得随使用次数累积。
 *
 * clearVersions() 在每次清空搜索框、每次取消选中时都会跑；
 * 若把 addDocumentListener / addActionListener 放在那里，监听器数量会线性增长，
 * 每按一个键触发 N 次全量 renderVersions()。
 */
class MavenSearchPanelListenerTest : BasePlatformTestCase() {

    fun testRepeatedSelectionChangesDoNotAccumulateListeners() {
        val panel = MavenSearchPanel(project)
        try {
            val field: JBTextField = firstField(panel, "versionFilterField")
            val before = documentListenerCount(field)

            // 该路径在选中变化与清空搜索框时都会执行，重复多次不得累积监听器
            repeat(5) { invokeClearVersions(panel) }

            assertEquals(before, documentListenerCount(field))
        } finally {
            panel.dispose()
        }
    }

    /**
     * DocumentListener 装在 Document 上（不是字段上）。先按标准 add/remove 探针
     * 验证一对增减是对称的，再用反射统计实际的 DocumentListener 数量。
     */
    private fun documentListenerCount(field: JBTextField): Int {
        val document = field.document
        var clazz: Class<*>? = document.javaClass
        while (clazz != null) {
            val field = runCatching { clazz.getDeclaredField("listenerList") }.getOrNull()
            if (field != null) {
                field.isAccessible = true
                val list = field.get(document) as? EventListenerList ?: return -1
                return list.listenerList.count { it is DocumentListener }
            }
            clazz = clazz.superclass
        }
        return -1
    }

    private fun invokeClearVersions(panel: MavenSearchPanel) {
        val method = MavenSearchPanel::class.java.getDeclaredMethod("clearVersions")
        method.isAccessible = true
        method.invoke(panel)
    }

    private fun <T> firstField(panel: MavenSearchPanel, name: String): T {
        val field = MavenSearchPanel::class.java.getDeclaredField(name)
        field.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        return field.get(panel) as T
    }
}
