package dev.felix.mavensearch.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MavenPackagingTest {

    @Test
    fun `missing packaging is treated as a jar`() {
        assertEquals("jar", MavenPackaging.extensionOf(null))
        assertEquals("jar", MavenPackaging.extensionOf(""))
        assertEquals("jar", MavenPackaging.extensionOf("  "))
        assertTrue(MavenPackaging.isDirectlyProbeable(null))
    }

    @Test
    fun `pom has no archive to probe`() {
        assertNull(MavenPackaging.extensionOf("pom"))
        assertFalse(MavenPackaging.isDirectlyProbeable("pom"))
    }

    /** aar/war 的类在嵌套归档里，扫中央目录不可能找到，必须报告“无法确认”。 */
    @Test
    fun `aar and war cannot be probed directly`() {
        assertEquals("aar", MavenPackaging.extensionOf("aar"))
        assertEquals("war", MavenPackaging.extensionOf("war"))
        assertFalse(MavenPackaging.isDirectlyProbeable("aar"))
        assertFalse(MavenPackaging.isDirectlyProbeable("war"))
    }

    @Test
    fun `packaging is case and whitespace insensitive`() {
        assertTrue(MavenPackaging.isDirectlyProbeable(" JAR "))
        assertEquals("aar", MavenPackaging.extensionOf("Aar"))
    }
}
