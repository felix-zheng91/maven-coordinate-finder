package dev.felix.mavensearch.ui

import com.intellij.openapi.project.Project
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowFactory
import com.intellij.ui.content.ContentFactory

class MavenSearchToolWindowFactory : ToolWindowFactory {

    override fun createToolWindowContent(project: Project, toolWindow: ToolWindow) {
        val panel = MavenSearchPanel(project)
        val content = ContentFactory.getInstance().createContent(panel.component, "", false).apply {
            isCloseable = false
            setDisposer(panel)
            // 让 IDE 在窗口真正显示时聚焦搜索框：构造期直接 requestFocus 拿不到焦点，
            // 因为此时内容还没挂到可见的窗口上。
            setPreferredFocusableComponent(panel.preferredFocusableComponent)
        }
        toolWindow.contentManager.addContent(content)
    }
}
