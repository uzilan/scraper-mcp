package scraper.core

import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.io.TempDir
import scraper.TestSession
import scraper.core.search.Search
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class SearchTest {
    @TempDir lateinit var dir: Path

    @Test fun `relevance conversion`() {
        assertEquals(0.62, Search.fromLuceneScore(0.81))
        assertEquals(0.0, Search.fromLuceneScore(0.3))
        assertEquals(1.0, Search.fromLuceneScore(1.0))
        assertEquals(0.123, Search.relevance(0.12345))
    }

    @Test fun `errors`() = runTest {
        val t = TestSession(dir)
        assertEquals(Result.Err(Messages.NO_NAMESPACE), t.session.search.searchDocs("x"))
        t.withNamespace()
        assertEquals(Result.Err("Namespace is empty. Call index_page(url) first."), t.session.search.searchDocs("x"))
    }

    @Test fun `results references order and k clamping, drops non-positive`() = runTest {
        val t = TestSession(dir).withNamespace()
        t.routes.text("https://d.com/refunds.txt", "Refunds are issued via POST refunds endpoint.")
        t.routes.text("https://d.com/charges.txt", "Charges are created with POST charges and refunds may follow.")
        t.routes.text("https://d.com/cats.txt", "Totally unrelated felines.")
        for (u in listOf("refunds", "charges", "cats")) t.session.indexer.indexPage("https://d.com/$u.txt")
        val r = t.session.search.searchDocs("how are refunds issued", 50)
        assertIs<Result.Ok<*>>(r)
        val resp = (r as Result.Ok).value
        assertEquals("https://d.com/refunds.txt", resp.results.first().source_url)
        assertTrue(resp.results.none { it.source_url.endsWith("cats.txt") })
        assertEquals(resp.results.map { it.source_url }.distinct(), resp.references)
        assertTrue(resp.results.zipWithNext().all { (a, b) -> a.relevance_score >= b.relevance_score })
        val one = (t.session.search.searchDocs("refunds", 0) as Result.Ok).value
        assertEquals(1, one.results.size)
    }
}
