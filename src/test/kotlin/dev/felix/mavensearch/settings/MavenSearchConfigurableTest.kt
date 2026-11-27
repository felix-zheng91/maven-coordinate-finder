package dev.felix.mavensearch.settings

import com.intellij.testFramework.fixtures.BasePlatformTestCase

/**
 * 设置界面在真实平台里构造一次。
 *
 * M1 的核心问题就是「定义了字段但没有 Configurable」：只有真的把组件建起来，
 * 才能确认它没有引用不存在的 bundle key、也没有在 init 期访问平台单例失败。
 */
class MavenSearchConfigurableTest : BasePlatformTestCase() {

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
