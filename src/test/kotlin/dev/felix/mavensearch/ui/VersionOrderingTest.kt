package dev.felix.mavensearch.ui

import org.junit.Assert.assertTrue
import org.junit.Test

class VersionOrderingTest {

    private fun assertOrdered(older: String, newer: String) {
        assertTrue(
            "$older should sort before $newer",
            VersionOrdering.compareVersions(older, newer) < 0,
        )
    }

    @Test
    fun `numeric segments compare by value not lexically`() {
        assertOrdered("1.9", "1.10")
        assertOrdered("33.4.8-jre", "33.5.0-jre")
    }

    @Test
    fun `qualifiers sort after the plain version`() {
        assertOrdered("33.7.2-android", "33.7.2-jre")
        assertOrdered("10.0-rc1", "10.0")
    }

    @Test
    fun `equal versions compare as equal`() {
        assertTrue(VersionOrdering.compareVersions("1.0", "1.0") == 0)
    }
}
