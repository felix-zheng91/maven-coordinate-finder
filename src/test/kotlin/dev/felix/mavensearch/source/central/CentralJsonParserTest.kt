package dev.felix.mavensearch.source.central

import dev.felix.mavensearch.Fixtures
import dev.felix.mavensearch.model.ArtifactSearchResult
import dev.felix.mavensearch.model.ClassMatch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class CentralJsonParserTest {

    @Test
    fun `parses artifact search response`() {
        val results = CentralJsonParser.parseArtifactSearch(Fixtures.load("keyword-guava.json"))

        assertEquals(5, results.size)
        assertTrue(results.any { it.coordinates.id == "com.google.guava:failureaccess" })
        assertTrue(results.all { it.coordinates.groupId.isNotBlank() })
    }

    @Test
    fun `class search reports exactly matching class names`() {
        val matches = CentralJsonParser.parseClassSearch(
            Fixtures.load("class-gson.json"),
            "com.google.gson.Gson",
        )

        val gson = matches.first { it.coordinates.id == "com.google.code.gson:gson" }
        assertEquals(ClassMatch.Confidence.EXACT, gson.confidence)
        assertEquals(listOf("com.google.gson.Gson"), gson.matchedClassNames)
        assertEquals("2.8.8", gson.matchedVersion)
    }

    @Test
    fun `shaded copies are downgraded to relocated`() {
        val matches = CentralJsonParser.parseClassSearch(
            Fixtures.load("class-lists.json"),
            "com.google.common.collect.Lists",
        )

        // 5 条文档里有 3 个 com.arakelian:retry 的版本，按 g:a 聚合后剩 3 个 artifact
        assertEquals(3, matches.size)
        assertTrue(matches.all { it.confidence == ClassMatch.Confidence.RELOCATED })
        assertTrue(matches.first().matchedClassNames.first().startsWith("repackaged."))
    }

    @Test
    fun `missing highlighting never produces exact matches`() {
        val json = """{"response":{"docs":[{"id":"g:a:1","g":"g","a":"a","v":"1"}]}}"""

        val matches = CentralJsonParser.parseClassSearch(json, "com.foo.Bar")

        assertEquals(1, matches.size)
        assertEquals(ClassMatch.Confidence.RELOCATED, matches.single().confidence)
    }

    @Test
    fun `empty response yields empty list`() {
        assertEquals(
            emptyList<ArtifactSearchResult>(),
            CentralJsonParser.parseArtifactSearch("""{"response":{}}"""),
        )
    }

    /** B4：HTTP 200 但响应体报告错误的场景不能被解析成空列表。 */
    @Test
    fun `top level error object fails loudly`() {
        val json = """{"responseHeader":{"status":400},"error":{"msg":"Invalid query","code":400}}"""
        assertThrows(CentralApiException::class.java) {
            CentralJsonParser.parseArtifactSearch(json)
        }
    }

    /** B4：responseHeader.status != 0 也算失败。 */
    @Test
    fun `non zero response status fails loudly`() {
        val json = """{"responseHeader":{"status":500},"response":{"numFound":0,"docs":[]}}"""
        assertThrows(CentralApiException::class.java) {
            CentralJsonParser.parseArtifactSearch(json)
        }
    }

    @Test
    fun `class search rejects error payloads too`() {
        val json = """{"error":{"msg":"index unavailable"}}"""
        assertThrows(CentralApiException::class.java) {
            CentralJsonParser.parseClassSearch(json, "com.foo.Bar")
        }
    }

    /** B4 延伸：非 JSON 载荷要变成可读的 API 异常，而不是裸解析异常。 */
    @Test
    fun `non json payload fails as an api error`() {
        assertThrows(CentralApiException::class.java) {
            CentralJsonParser.parseArtifactSearch("<html>gateway timeout</html>")
        }
    }

    /** O5：numFound 必须被读出来，而不是丢掉。 */
    @Test
    fun `page parsing keeps the total hit count`() {
        val page = CentralJsonParser.parseArtifactSearchPage(Fixtures.load("keyword-guava.json"))

        assertEquals(5, page.docs.size)
        assertEquals(88, page.totalFound)
    }
}
