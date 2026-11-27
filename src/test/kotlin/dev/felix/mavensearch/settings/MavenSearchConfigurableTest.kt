package dev.felix.mavensearch.settings

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.ui.components.JBTextField

/**
 * 设置界面在真实平台里构造一次。
 *
 * M1 的核心问题就是「定义了字段但没有 Configurable」：只有真的把组件建起来，
 * 才能确认它没有引用不存在的 bundle key、也没有在 init 期访问平台单例失败。
 */
class MavenSearchConfigurableTest : BasePlatformTestCase() {

    /**
     * N5 回归：填带尾斜杠的仓库地址点 Apply 后，页面不得仍然显示「已修改」。
     * isModified() 与 apply() 必须用同一套规范化规则。
     */
    fun testTrailingSlashRepositoryIsNotLeftModified() {
        val configurable = MavenSearchConfigurable()
        try {
            configurable.createComponent()
            val field = MavenSearchConfigurable::class.java
                .getDeclaredField("repositoryField")
                .apply { isAccessible = true }
                .get(configurable) as JBTextField

            field.text = "https://nexus.test/maven2/"
            assertTrue("a trailing slash is a real change", configurable.isModified)

            configurable.apply()
            assertFalse(
                "after Apply the page must match the stored value",
                configurable.isModified,
            )
        } finally {
            configurable.disposeUIResources()
        }
    }

    fun testConfigurableCanBeCreatedAndReset() {
        val configurable = MavenSearchConfigurable()
        try {
            assertNotNull(configurable.createComponent())
            assertEquals("Maven Coordinate Finder", configurable.displayName)
            assertFalse(configurable.isModified)
            configurable.reset()
            configurable.apply()
        } finally {
            configurable.disposeUIResources()
        }
    }
}