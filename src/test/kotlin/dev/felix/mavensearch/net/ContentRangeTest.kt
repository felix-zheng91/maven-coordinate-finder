package dev.felix.mavensearch.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ContentRangeTest {

    @Test
    fun `parses a normal content range`() {
        assertEquals(100L to 1234L, IntellijHttpFetcher.parseContentRange("bytes 100-199/1234"))
    }

    @Test
    fun `parses a suffix range`() {
        assertEquals(1200L to 1300L, IntellijHttpFetcher.parseContentRange("bytes 1200-1299/1300"))
    }

    @Test
    fun `rejects missing or malformed headers`() {
        assertNull(IntellijHttpFetcher.parseContentRange(null))
        assertNull(IntellijHttpFetcher.parseContentRange(""))
        assertNull(IntellijHttpFetcher.parseContentRange("bytes 100-199"))
        assertNull(IntellijHttpFetcher.parseContentRange("bytes */1234"))
        assertNull(IntellijHttpFetcher.parseContentRange("garbage"))
    }
}
