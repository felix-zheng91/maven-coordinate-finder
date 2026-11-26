package dev.felix.mavensearch.source.central

import dev.felix.mavensearch.model.ArtifactCoordinates
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CentralUrlsTest {

    @Test
    fun `bare keyword is escaped but unchanged`() {
        assertEquals("guava", CentralUrls.keywordQuery("guava"))
        assertEquals("spring boot", CentralUrls.keywordQuery("  spring boot  "))
    }

    @Test
    fun `group artifact form becomes a fielded query`() {
        assertEquals(
            "g:\"com.google.guava\" AND a:\"guava\"",
            CentralUrls.keywordQuery("com.google.guava:guava"),
        )
    }

    /** B7：g:a 分支必须转义，否则引号/斜杠会拼出畸形 query。 */
    @Test
    fun `group artifact segments are lucene escaped`() {
        assertEquals(
            "g:\"a\\\"b\" AND a:\"c\"",
            CentralUrls.keywordQuery("a\"b:c"),
        )
        assertEquals(
            "g:\"a\\\\b\" AND a:\"c\"",
            CentralUrls.keywordQuery("""a\b:c"""),
        )
    }

    @Test
    fun `lucene special characters are escaped`() {
        assertEquals("a\\+b", CentralUrls.keywordQuery("a+b"))
        assertEquals("spring\\:boot", CentralUrls.escapeLucene("spring:boot"))
        assertEquals("\\(a\\)", CentralUrls.escapeLucene("(a)"))
    }

    @Test
    fun `version list url uses group path`() {
        assertEquals(
            "https://repo1.maven.org/maven2/com/google/guava/guava/maven-metadata.xml",
            CentralUrls.versionListUrl(ArtifactCoordinates("com.google.guava", "guava")),
        )
    }

    /** B5：版本列表要能在 repo1 之外换仓库。 */
    @Test
    fun `version list url honours an alternative repository`() {
        assertTrue(
            CentralUrls.versionListUrl(
                ArtifactCoordinates("com.google.guava", "guava"),
                repositoryBase = "https://mirror.test/maven2",
            ).startsWith("https://mirror.test/maven2/"),
        )
        assertTrue(CentralUrls.REPOSITORIES.size > 1)
    }
}
