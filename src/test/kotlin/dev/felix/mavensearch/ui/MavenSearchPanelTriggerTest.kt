package dev.felix.mavensearch.ui

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBTextField
import dev.felix.mavensearch.i18n.MavenSearchBundle
import java.awt.event.ActionEvent
import java.awt.event.KeyEvent
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JTextField
import javax.swing.KeyStroke
import javax.swing.text.JTextComponent

/**
 * 搜索只能由用户显式触发。
 *
 * 之前的实现把 DocumentListener 直接接到 scheduleSearch()：每输入一个字符就发一次请求，
 * 结果框在用户还没打完字的时候就被改写成 "Searching xxx" 再改写回结果，
 * 用户既看不完自己的输入，也分不清框里剩的是哪一次的命中。
 */
class MavenSearchPanelTriggerTest : BasePlatformTestCase() {

    fun testTypingDoesNotStartASearch() {
        val panel = MavenSearchPanel(project)
        try {
            val field: JBTextField = firstField(panel, "queryField")
            val list: JBList<ArtifactRow> = firstField(panel, "artifactList")
            val emptyTextBefore = list.emptyText.text

            // 逐个字符敲进去，模拟真实输入
            "guava".forEach { ch -> field.text = field.text + ch }

            assertNull("打字不得启动搜索任务", firstField<Any?>(panel, "searchJob"))
            assertEquals(
                "打字不得改写结果框",
                emptyTextBefore,
                list.emptyText.text,
            )
            assertEquals(MavenSearchBundle.message("artifact.empty"), list.emptyText.text)
        } finally {
            panel.dispose()
        }
    }

    fun testEnterTriggersExactlyOneSearch() {
        val panel = MavenSearchPanel(project)
        try {
            val field: JBTextField = firstField(panel, "queryField")
            field.text = "guava"

            fireEnter(field)

            assertNotNull("回车必须发起搜索", firstField<Any?>(panel, "searchJob"))
            assertEquals("guava", firstField<String?>(panel, "lastTriggeredQuery"))
        } finally {
            panel.dispose()
        }
    }

    fun testSearchButtonTriggersASearch() {
        val panel = MavenSearchPanel(project)
        try {
            val field: JBTextField = firstField(panel, "queryField")
            val button: JButton = firstField(panel, "searchButton")
            field.text = "guava"

            button.doClick()

            assertNotNull("搜索按钮必须发起搜索", firstField<Any?>(panel, "searchJob"))
            assertEquals("guava", firstField<String?>(panel, "lastTriggeredQuery"))
        } finally {
            panel.dispose()
        }
    }

    /**
     * 按住回车会连续触发 action，但同一个查询不该被反复重发：
     * 每次重发都会取消上一个在途请求，结果框跟着闪一轮，还白烧一次往返。
     */
    fun testRepeatedEnterOnTheSameQueryDoesNotRestartTheSearch() {
        val panel = MavenSearchPanel(project)
        try {
            val field: JBTextField = firstField(panel, "queryField")
            field.text = "guava"

            fireEnter(field)
            val generationAfterFirst = firstField<Long>(panel, "searchGeneration")

            repeat(3) { fireEnter(field) }

            assertEquals(
                "同一查询的在途请求不得被自己取消",
                generationAfterFirst,
                firstField<Long>(panel, "searchGeneration"),
            )
        } finally {
            panel.dispose()
        }
    }

    fun testEnterOnAChangedQueryStartsANewSearch() {
        val panel = MavenSearchPanel(project)
        try {
            val field: JBTextField = firstField(panel, "queryField")
            field.text = "guava"
            fireEnter(field)
            val first = firstField<Long>(panel, "searchGeneration")

            field.text = "guice"
            fireEnter(field)

            assertTrue(
                "换了查询必须重新发起",
                firstField<Long>(panel, "searchGeneration") > first,
            )
            assertEquals("guice", firstField<String?>(panel, "lastTriggeredQuery"))
        } finally {
            panel.dispose()
        }
    }

    fun testSearchButtonIsDisabledUntilThereIsSomethingToSearch() {
        val panel = MavenSearchPanel(project)
        try {
            val field: JBTextField = firstField(panel, "queryField")
            val button: JButton = firstField(panel, "searchButton")

            assertFalse("空输入没有可搜的内容", button.isEnabled)

            field.text = "guava"
            assertTrue("有输入后即可搜索", button.isEnabled)

            field.text = "   "
            assertFalse("只有空白等同于空输入", button.isEnabled)
        } finally {
            panel.dispose()
        }
    }

    /**
     * 全选后重打会先 remove 触发一次空文本、再 insert 触发一次新文本。
     * 结果框不得在这个瞬间被重置：那会让用户在打完字之后看到空框。
     */
    fun testReplacingTheWholeQueryDoesNotResetTheResultsBox() {
        val panel = MavenSearchPanel(project)
        try {
            val field: JBTextField = firstField(panel, "queryField")
            val list: JBList<ArtifactRow> = firstField(panel, "artifactList")
            val emptyTextBefore = list.emptyText.text

            field.text = "guava"
            field.text = ""          // removeUpdate
            field.text = "guice"     // insertUpdate

            assertEquals(
                "全选重打不得在中间的空文本上重置结果框",
                emptyTextBefore,
                list.emptyText.text,
            )
            assertNull("全选重打本身不是搜索动作", firstField<Any?>(panel, "searchJob"))
        } finally {
            panel.dispose()
        }
    }

    /** Esc 是明确的"重来"信号，文字和结果框都不该再留着上一轮的东西。 */
    fun testEscapeClearsBothTheQueryAndTheResultsBox() {
        val panel = MavenSearchPanel(project)
        try {
            val field: JBTextField = firstField(panel, "queryField")
            val list: JBList<ArtifactRow> = firstField(panel, "artifactList")
            field.text = "guava"
            fireEnter(field)

            fireEscape(field)

            assertEquals("", field.text)
            assertEquals(
                "清空输入后结果框必须回到初始空态",
                MavenSearchBundle.message("artifact.empty"),
                list.emptyText.text,
            )
        } finally {
            panel.dispose()
        }
    }

    /** JTextField 的 fireActionPerformed 是 protected，正是回车走的那条路径。 */
    private fun fireEnter(field: JTextComponent) {
        val method = JTextField::class.java.getDeclaredMethod("fireActionPerformed")
        method.isAccessible = true
        method.invoke(field)
    }

    /** Esc 走的是 registerKeyboardAction 装进 inputMap 的 action，这里按同一条路触发。 */
    private fun fireEscape(field: JTextComponent) {
        val stroke = KeyStroke.getKeyStroke(KeyEvent.VK_ESCAPE, 0)
        val actionKey = field.getInputMap(JComponent.WHEN_FOCUSED).get(stroke)
            ?: error("Esc 没有绑定任何 action")
        val action = field.actionMap.get(actionKey)
            ?: error("inputMap 指向的 action 不存在：$actionKey")
        action.actionPerformed(ActionEvent(field, ActionEvent.ACTION_PERFORMED, actionKey.toString()))
    }

    private fun <T> firstField(panel: MavenSearchPanel, name: String): T {
        val field = MavenSearchPanel::class.java.getDeclaredField(name)
        field.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        return field.get(panel) as T
    }
}
