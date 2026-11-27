package dev.felix.mavensearch.i18n

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 守住 bundle 的加载链：从 properties 文件到 [MavenSearchBundle.message]。
 *
 * 这里覆盖的是"组合式 DynamicBundle"改造后的实际解析路径——
 * 如果 bundle 路径、类加载器或格式化参数出错，其余 UI 测试不会失败，
 * 只会在运行时把原始 key 显示给用户。
 */
class MavenSearchBundleTest {

    @Test
    fun `resolves a plain message from the bundle file`() {
        assertEquals(
            "Search artifact name or a fully-qualified class name",
            MavenSearchBundle.message("search.placeholder"),
        )
    }

    @Test
    fun `substitutes positional parameters`() {
        // bundle 里是 "Found {0} artifacts in {1} ms"
        val text = MavenSearchBundle.message("status.found", 42, 17)
        assertTrue("实际输出: $text", text.contains("42"))
        assertTrue("实际输出: $text", text.contains("17"))
        assertTrue("占位符未被替换: $text", !text.contains("{0}"))
        assertTrue("占位符未被替换: $text", !text.contains("{1}"))
    }

    @Test
    fun `toolwindow stripe title is reachable`() {
        // plugin.xml 的 toolWindow id 是 MavenSearch，条带标题走这个 key
        assertEquals("Maven Coordinates", MavenSearchBundle.message("toolwindow.stripe.MavenSearch"))
    }

    @Test
    fun `unknown key degrades to the key itself instead of throwing`() {
        // DynamicBundle 找不到 key 时返回 !key! 形式，不应抛异常
        val text = MavenSearchBundle.message("this.key.does.not.exist")
        assertTrue("实际输出: $text", text.contains("this.key.does.not.exist"))
    }
}
