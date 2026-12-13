package scraper.core

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.io.TempDir
import scraper.TestSession
import scraper.html
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class IndexerTest {
    @TempDir lateinit var dir: Path

    private fun site(t: TestSession) {
        val r = t.routes
        r.text("https://d.com/robots.txt", "User-agent: *\nDisallow: /private\n")
        r.html("https://d.com/", html("""<h1>Home</h1><p>Welcome</p><a href="/a">A</a><a href="/b">B</a><a href="/private/x">P</a><a href="/missing">M</a>"""))
        r.html("https://d.com/a", html("""<h1>A page</h1><p>alpha content</p><a href="/a/deep">deep</a>"""))
        r.html("https://d.com/b", html("""<h1>B page</h1><p>beta content</p>"""))
        r.html("https://d.com/a/deep", html("""<p>deep content</p><a href="/a/deeper">deeper</a>"""))
        r.html("https://d.com/a/deeper", html("<p>too deep</p>"))
    }

    @Test fun `indexPage results`() = runTest {
        val t = TestSession(dir).withNamespace()
        site(t)
        assertEquals(Result.Ok("Indexed 1 chunks from https://d.com/a"), t.session.indexer.indexPage("https://d.com/a"))
        assertEquals(Result.Err("Failed to fetch https://d.com/missing"), t.session.indexer.indexPage("https://d.com/missing"))
        assertEquals(Result.Err("Blocked by robots.txt: https://d.com/private/x"), t.session.indexer.indexPage("https://d.com/private/x"))
        t.routes.html("https://d.com/empty", "<html><body><script>x</script></body></html>")
        assertEquals(Result.Err("No content extracted from https://d.com/empty"), t.session.indexer.indexPage("https://d.com/empty"))
    }

    @Test fun `indexPage requires namespace`() = runTest {
        val t = TestSession(dir)
        assertEquals(Result.Err(Messages.NO_NAMESPACE), t.session.indexer.indexPage("https://d.com/a"))
    }

    @Test fun `indexTree depth, blocked, failed, skip, force`() = runTest {
        val t = TestSession(dir).withNamespace()
        site(t)
        val progress = mutableListOf<String>()
        val r = t.session.indexer.indexTree("https://d.com/", 2) { progress += it }
        assertEquals(Result.Ok("Indexed 4 pages (0 skipped, 1 failed, 1 blocked by robots.txt) starting from https://d.com/"), r)
        assertTrue("[blocked] https://d.com/private/x" in progress)
        assertTrue("[failed] https://d.com/missing" in progress)
        assertTrue("[indexed] https://d.com/a/deep" in progress)
        assertFalse(progress.any { it.endsWith("/a/deeper") })
        progress.forEach { p -> assertTrue(listOf("[indexed] ", "[skipped] ", "[failed] ", "[blocked] ").any { p.startsWith(it) }) }

        progress.clear()
        val again = t.session.indexer.indexTree("https://d.com/", 2) { progress += it }
        assertEquals(Result.Ok("Indexed 0 pages (4 skipped, 1 failed, 1 blocked by robots.txt) starting from https://d.com/"), again)
        assertTrue("[skipped] https://d.com/a/deep" in progress)

        val forced = t.session.indexer.indexTree("https://d.com/", 1, force = true)
        assertEquals(Result.Ok("Indexed 3 pages (0 skipped, 1 failed, 1 blocked by robots.txt) starting from https://d.com/"), forced)
    }

    @Test fun `openapi not followed and llms txt leaves`() = runTest {
        val t = TestSession(dir).withNamespace()
        t.routes.json("https://d.com/openapi.json", """{"openapi":"3.0.0","info":{"title":"T"},"paths":{"/x":{"get":{"summary":"S"}}}}""")
        t.routes.text("https://d.com/llms.txt", "- [A](https://d.com/a)\n- [Ext](https://e.com/z)")
        t.routes.html("https://d.com/a", html("""<p>a</p><a href="/never">n</a>"""))
        t.routes.text("https://e.com/z", "external [y](https://e.com/never2)")
        val r = t.session.indexer.indexTree("https://d.com/llms.txt", 3)
        // 3 pages + /openapi.json found by the well-known path probe (openapi-indexing: Well-known spec paths)
        assertEquals(Result.Ok("Indexed 4 pages (0 skipped, 0 failed, 0 blocked by robots.txt) starting from https://d.com/llms.txt"), r)
        assertFalse(t.routes.requests.any { "never" in it })
        val api = t.session.indexer.indexTree("https://d.com/openapi.json", 2, force = true)
        assertEquals(Result.Ok("Indexed 1 pages (0 skipped, 0 failed, 0 blocked by robots.txt) starting from https://d.com/openapi.json"), api)
        assertEquals(Result.Ok("Indexed 1 operations from https://d.com/openapi.json"), t.session.indexer.indexPage("https://d.com/openapi.json"))
    }

    @Test fun `cancellation keeps committed pages`() = runBlocking {
        val t = TestSession(dir).withNamespace()
        site(t)
        val gate = CompletableDeferred<Unit>()
        val job = async {
            t.session.indexer.indexTree("https://d.com/", 2) { if (it.startsWith("[indexed] https://d.com/a")) { gate.complete(Unit); kotlinx.coroutines.awaitCancellation() } }
        }
        gate.await()
        job.cancel()
        runCatching { job.await() }
        val pages = t.session.indexer.listIndexedPages().map { it.url }
        assertEquals(listOf("https://d.com/", "https://d.com/a"), pages)
    }

    @Test fun `discoverLinks order depth no writes`() = runTest {
        val t = TestSession(dir).withNamespace()
        site(t)
        val seen = mutableListOf<String>()
        val links = t.session.indexer.discoverLinks("https://d.com/", 1) { seen += it }
        assertEquals(listOf("https://d.com/", "https://d.com/a", "https://d.com/b", "https://d.com/missing"), links)
        assertEquals(links, seen)
        assertFalse(t.routes.requests.contains("https://d.com/a"))
        assertEquals(0, t.store.count("test-ns"))
        val deep = t.session.indexer.discoverLinks("https://d.com/", 2)
        assertTrue("https://d.com/a/deep" in deep)
        assertFalse("https://d.com/a/deeper" in deep)
    }

    @Test fun `swagger ui specs indexed separately`() = runTest {
        val t = TestSession(dir).withNamespace()
        val spec = """{"openapi":"3.0.0","info":{"title":"Pets"},"paths":{"/pets":{"get":{"operationId":"listPets"},"post":{}}}}"""
        t.routes.html("https://d.com/docs", html("""<p>API docs</p><a href="/api/swagger/index.html#/">Swagger</a>"""))
        t.routes.text("https://d.com/api/swagger/swagger-initializer.js", "SwaggerUIBundle({ url: \"/api/v1/openapi.json\", dom_id: '#x' })", "application/javascript")
        t.routes.json("https://d.com/api/v1/openapi.json", spec)
        assertEquals(
            Result.Ok("Indexed 1 chunks from https://d.com/docs\n  + 2 operations from https://d.com/api/v1/openapi.json"),
            t.session.indexer.indexPage("https://d.com/docs"),
        )
        val src = t.session.indexer.listIndexedPages().associate { it.url to it.isOpenapi }
        assertEquals(mapOf("https://d.com/api/v1/openapi.json" to true, "https://d.com/docs" to false), src)
    }

    @Test fun `swagger index js urls and petstore ignored`() = runTest {
        val t = TestSession(dir).withNamespace()
        val spec = """{"swagger":"2.0","info":{"title":"S"},"paths":{"/a":{"get":{}}}}"""
        t.routes.html("https://d.com/docs", html("""<p>x</p><a href="https://d.com/swagger/index.html">S</a>"""))
        t.routes.text("https://d.com/swagger/swagger-initializer.js", "url: \"https://petstore.swagger.io/v2/swagger.json\"", "application/javascript")
        t.routes.text("https://d.com/swagger/index.js", "var c = JSON.parse('{\"urls\":[{\"url\":\"/v1/spec.json\",\"name\":\"v1\"}]}');", "application/javascript")
        t.routes.json("https://d.com/v1/spec.json", spec)
        val r = t.session.indexer.indexPage("https://d.com/docs")
        assertEquals(Result.Ok("Indexed 1 chunks from https://d.com/docs\n  + 1 operations from https://d.com/v1/spec.json"), r)
    }

    @Test fun `clear index`() = runTest {
        val t = TestSession(dir).withNamespace()
        site(t)
        assertEquals(Result.Ok("Index already empty."), t.session.indexer.clearIndex())
        t.session.indexer.indexPage("https://d.com/a")
        assertEquals(Result.Ok("Deleted 1 documents from index."), t.session.indexer.clearIndex())
    }
}
