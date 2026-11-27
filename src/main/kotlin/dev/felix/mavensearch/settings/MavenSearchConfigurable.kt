package dev.felix.mavensearch.settings

import com.intellij.openapi.options.Configurable
import com.intellij.openapi.options.ConfigurationException
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBTextField
import com.intellij.util.ui.FormBuilder
import com.intellij.util.ui.JBUI
import dev.felix.mavensearch.i18n.MavenSearchBundle
import dev.felix.mavensearch.service.MavenSearchService
import dev.felix.mavensearch.source.central.CentralUrls
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.JSpinner
import javax.swing.SpinnerNumberModel

/**
 * 设置界面。
 *
 * 之前 State 里定义了 pageSize / requestTimeoutMs / debounceMs / showRelocatedClassMatches，
 * 但没有任何 Configurable，除 sourceId、defaultFormat 外全是不可达配置：
 * 用户既调不了超时，也改不了每页条数。
 */
class MavenSearchConfigurable : Configurable {

    private var panel: JPanel? = null
    private var pageSizeSpinner: JSpinner? = null
    private var timeoutSpinner: JSpinner? = null
    private var debounceSpinner: JSpinner? = null
    private var relocatedCheck: javax.swing.JCheckBox? = null
    private var repositoryField: JBTextField? = null

    override fun getDisplayName(): String = MavenSearchBundle.message("settings.displayName")

    override fun createComponent(): JComponent {
        val created = FormBuilder.createFormBuilder()
            .addLabeledComponent(
                JBLabel(MavenSearchBundle.message("settings.pageSize")),
                JSpinner(SpinnerNumberModel(50, 1, 500, 10)).also { pageSizeSpinner = it },
            )
            .addLabeledComponent(
                JBLabel(MavenSearchBundle.message("settings.timeout")),
                JSpinner(SpinnerNumberModel(4_000, 500, 60_000, 500)).also { timeoutSpinner = it },
            )
            .addLabeledComponent(
                JBLabel(MavenSearchBundle.message("settings.debounce")),
                JSpinner(SpinnerNumberModel(250, 0, 5_000, 50)).also { debounceSpinner = it },
            )
            .addLabeledComponent(
                JBLabel(MavenSearchBundle.message("settings.repository")),
                JBTextField().also { repositoryField = it },
            )
            .addComponent(
                JBLabel(MavenSearchBundle.message("settings.repository.hint")),
            )
            .addComponent(
                javax.swing.JCheckBox(MavenSearchBundle.message("settings.showRelocated"))
                    .also { relocatedCheck = it },
            )
            .addComponentFillVertically(JPanel(), 0)
            .panel
            .apply { border = JBUI.Borders.empty(8) }

        panel = created
        reset()
        return created
    }

    override fun isModified(): Boolean {
        val state = MavenSearchSettings.getInstance().state
        return pageSizeSpinner?.value != state.pageSize ||
            timeoutSpinner?.value != state.requestTimeoutMs ||
            debounceSpinner?.value != state.debounceMs ||
            relocatedCheck?.isSelected != state.showRelocatedClassMatches ||
            normalizedRepository() != state.repositoryBase
    }

    /**
     * 输入框里的仓库地址规范化。
     *
     * isModified 与 apply 必须用同一套规则，否则填 `https://x/maven2/` 点 Apply 之后
     * 页面仍然显示「已修改」——apply 存的是去尾斜杠的值，isModified 却在比原值。
     */
    private fun normalizedRepository(): String =
        repositoryField?.text.orEmpty().trim().trimEnd('/').ifEmpty { CentralUrls.REPO1 }

    override fun apply() {
        val state = MavenSearchSettings.getInstance().state
        val repo = normalizedRepository()
        // 仓库地址必须是 http(s) 绝对地址，否则请求会在运行期才失败
        if (!repo.startsWith("https://") && !repo.startsWith("http://")) {
            throw ConfigurationException(
                MavenSearchBundle.message("settings.repository.invalid", repo),
            )
        }
        state.pageSize = pageSizeSpinner?.value as? Int ?: state.pageSize
        state.requestTimeoutMs = timeoutSpinner?.value as? Int ?: state.requestTimeoutMs
        state.debounceMs = debounceSpinner?.value as? Int ?: state.debounceMs
        state.showRelocatedClassMatches = relocatedCheck?.isSelected ?: false
        state.repositoryBase = repo
        // 仓库/每页条数变了以后旧缓存不再可信；也是用户“刷新”的入口
        MavenSearchService.getInstance().clearCache()
    }

    override fun reset() {
        val state = MavenSearchSettings.getInstance().state
        pageSizeSpinner?.value = state.pageSize
        timeoutSpinner?.value = state.requestTimeoutMs
        debounceSpinner?.value = state.debounceMs
        relocatedCheck?.isSelected = state.showRelocatedClassMatches
        repositoryField?.text = state.repositoryBase
    }

    override fun disposeUIResources() {
        panel = null
        pageSizeSpinner = null
        timeoutSpinner = null
        debounceSpinner = null
        relocatedCheck = null
        repositoryField = null
    }
}