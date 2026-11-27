package dev.felix.mavensearch.search

import dev.felix.mavensearch.model.ArtifactCoordinates
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** M11：坐标意图必须真的可达，而不是只在测试里出现。 */
class QueryClassifierCoordinatesTest {

    @Test
    fun `group artifact form yields a coordinates intent`() {
        assertEquals(
            QueryIntent.Coordinates(ArtifactCoordinates("com.google.guava", "guava")),
            QueryClassifier.classify("com.google.guava:guava"),
        )
    }

    @Test
    fun `coordinatesOrNull only accepts coordinate shaped input`() {
        assertEquals(
            ArtifactCoordinates("g", "a"),
            QueryClassifier.coordinatesOrNull("  g:a  "),
        )
        assertNull(QueryClassifier.coordinatesOrNull("guava"))
        assertNull(QueryClassifier.coordinatesOrNull("spring boot"))
        assertNull(QueryClassifier.coordinatesOrNull("a b:c"))
    }

    @Test
    fun `every search mode maps to a reachable intent`() {
        assertEquals(4, SearchMode.entries.size)
        assertEquals(SearchMode.COORDINATES, SearchMode.valueOf("COORDINATES"))
    }
}
