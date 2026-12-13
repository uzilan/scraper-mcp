package scraper.core

import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.io.TempDir
import scraper.Route
import scraper.TestSession
import scraper.core.render.RenderMode
import scraper.html
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AlternatesAndRenderTest {
    @TempDir lateinit var dir: Path

    private fun records(t: TestSession, url: String) = kotlinx.coroutines.runBlocking { t.session.indexer.recordsFor(url) }

    // ---------- fetching: Markdown alternates ----------

    @Test fun `link rel alternate is used and stored under the page url`() = runTest {
        val t = TestSession(dir).withNamespace()
        t.routes.html("https://d.com/page", "<html><head><link rel=\"alternate\" type=\"text/markdown\" href=\"/page.md\"></head><body><p>html body</p></body></html>")
        t.routes.text("https://d.com/page.md", "# Page\n\nmarkdown body with parameters", "text/markdown")
        assertEquals(Result.Ok("Indexed 1 chunks from https://d.com/page (Markdown version: https://d.com/page.md)"), t.session.indexer.indexPage("https://d.com/page"))
        assertTrue(records(t, "https://d.com/page").single().text.contains("markdown body"))
        assertEquals(listOf("https://d.com/page"), t.session.indexer.listIndexedPages().map { it.url })
    }

    @Test fun `cross-origin link alternate is ignored`() = runTest {
        val t = TestSession(dir).withNamespace()
        t.routes.html("https://d.com/page", "<html><head><link rel=\"alternate\" type=\"text/markdown\" href=\"https://evil.com/x.md\"></head><body><p>html body</p></body></html>")
        assertEquals(Result.Ok("Indexed 1 chunks from https://d.com/page"), t.session.indexer.indexPage("https://d.com/page"))
        assertFalse(t.routes.requests.any { it.startsWith("https://evil.com") })
    }

    @Test fun `llms txt match with trailing md and slash, fetched once per origin`() = runTest {
        val t = TestSession(dir).withNamespace()
        t.routes.text("https://d.com/llms.txt", "# Docs\n- [A](https://d.com/a.md): first\n- [B](https://d.com/guide/b.md)\n- [Other](https://x.com/c.md)")
        t.routes.html("https://d.com/a", html("<p>html a</p>"))
        t.routes.html("https://d.com/guide/b/", html("<p>html b</p>"))
        t.routes.text("https://d.com/a.md", "markdown a", "text/markdown")
        t.routes.text("https://d.com/guide/b.md", "markdown b", "text/markdown")
        assertEquals(Result.Ok("Indexed 1 chunks from https://d.com/a (Markdown version: https://d.com/a.md)"), t.session.indexer.indexPage("https://d.com/a"))
        assertEquals(Result.Ok("Indexed 1 chunks from https://d.com/guide/b/ (Markdown version: https://d.com/guide/b.md)"), t.session.indexer.indexPage("https://d.com/guide/b/"))
        assertEquals(1, t.routes.requests.count { it == "https://d.com/llms.txt" })
    }

    @Test fun `missing llms txt, blank or non-text alternate falls back to html`() = runTest {
        val t = TestSession(dir).withNamespace()
        t.routes.html("https://d.com/a", html("<p>html a</p>"))
        assertEquals(Result.Ok("Indexed 1 chunks from https://d.com/a"), t.session.indexer.indexPage("https://d.com/a"))
        t.routes.text("https://e.com/llms.txt", "- [A](https://e.com/a.md)\n- [B](https://e.com/b.md)")
        t.routes.html("https://e.com/a", html("<p>html a</p>"))
        t.routes.html("https://e.com/b", html("<p>html b</p>"))
        t.routes.text("https://e.com/a.md", "   ", "text/markdown")
        t.routes.html("https://e.com/b.md", "<p>not markdown</p>")
        assertEquals(Result.Ok("Indexed 1 chunks from https://e.com/a"), t.session.indexer.indexPage("https://e.com/a"))
        assertEquals(Result.Ok("Indexed 1 chunks from https://e.com/b"), t.session.indexer.indexPage("https://e.com/b"))
        assertTrue(records(t, "https://e.com/b").single().text.contains("html b"))
    }

    @Test fun `crawl follows html links when the alternate is used`() = runTest {
        val t = TestSession(dir).withNamespace()
        t.routes.text("https://d.com/llms.txt", "- [Home](https://d.com/home.md)")
        t.routes.html("https://d.com/home", html("<p>home</p><a href='/next'>next</a>"))
        t.routes.text("https://d.com/home.md", "home markdown [elsewhere](https://d.com/never)", "text/markdown")
        t.routes.html("https://d.com/next", html("<p>next page</p>"))
        val r = t.session.indexer.indexTree("https://d.com/home", 1)
        assertEquals(Result.Ok("Indexed 2 pages (0 skipped, 0 failed, 0 blocked by robots.txt) starting from https://d.com/home"), r)
        assertFalse(t.routes.requests.contains("https://d.com/never"))
    }

    // ---------- openapi-indexing: Well-known spec paths; fetching: Content-type classification (YAML) ----------

    private val yamlSpec = "openapi: 3.0.0\ninfo:\n  title: Y\npaths:\n  /a:\n    get:\n      summary: A\n"

    @Test fun `well-known paths probed, yaml spec over http, missing silent, skip and force`() = runTest {
        val t = TestSession(dir).withNamespace()
        t.routes.html("https://d.com/", html("<p>home</p>"))
        t.routes["https://d.com/openapi.yaml"] = Route(contentType = "text/plain", body = yamlSpec)
        t.routes.json("https://d.com/v3/api-docs", """{"swagger":"2.0","info":{"title":"S"},"paths":{"/b":{"get":{}},"/c":{"post":{}}}}""")
        val progress = mutableListOf<String>()
        val r = t.session.indexer.indexTree("https://d.com/", 1) { progress += it }
        assertEquals(Result.Ok("Indexed 3 pages (0 skipped, 0 failed, 0 blocked by robots.txt) starting from https://d.com/"), r)
        assertEquals(listOf("[indexed] https://d.com/openapi.yaml", "[indexed] https://d.com/v3/api-docs", "[indexed] https://d.com/"), progress)
        val pages = t.session.indexer.listIndexedPages().associate { it.url to (it.chunks to it.isOpenapi) }
        assertEquals(1 to true, pages["https://d.com/openapi.yaml"])
        assertEquals(2 to true, pages["https://d.com/v3/api-docs"])
        progress.clear()
        t.session.indexer.indexTree("https://d.com/", 1) { progress += it }
        assertTrue("[skipped] https://d.com/openapi.yaml" in progress)
        val forced = t.session.indexer.indexTree("https://d.com/", 1, force = true)
        assertEquals(Result.Ok("Indexed 3 pages (0 skipped, 0 failed, 0 blocked by robots.txt) starting from https://d.com/"), forced)
    }

    @Test fun `index page and discover do not probe`() = runTest {
        val t = TestSession(dir).withNamespace()
        t.routes.html("https://d.com/", html("<p>home</p>"))
        t.session.indexer.indexPage("https://d.com/")
        t.session.indexer.discoverLinks("https://d.com/", 1)
        assertFalse(t.routes.requests.any { it.endsWith("/openapi.json") })
    }

    // ---------- openapi-indexing: API viewer discovery ----------

    @Test fun `redoc, rapidoc, scalar and stoplight specs are indexed`() = runTest {
        val t = TestSession(dir).withNamespace()
        fun spec(p: String) = """{"openapi":"3.0.0","info":{"title":"T"},"paths":{"$p":{"get":{}}}}"""
        t.routes.html("https://d.com/docs", html("""
            <p>API reference</p>
            <redoc spec-url="/specs/redoc.json"></redoc>
            <script>Redoc.init('/specs/init.json', {}, el)</script>
            <rapi-doc spec-url="specs/rapi.json"></rapi-doc>
            <script id="api-reference" data-url="https://d.com/specs/scalar.json"></script>
            <elements-api apiDescriptionUrl="/specs/stoplight.yaml" router="hash"></elements-api>
        """))
        for (n in listOf("redoc", "init", "rapi", "scalar")) t.routes.json("https://d.com/specs/$n.json", spec("/$n"))
        t.routes["https://d.com/specs/stoplight.yaml"] = Route(contentType = "application/yaml", body = yamlSpec)
        val r = t.session.indexer.indexPage("https://d.com/docs") as Result.Ok
        for (n in listOf("redoc.json", "init.json", "rapi.json", "scalar.json", "stoplight.yaml")) {
            assertTrue(r.value.contains("+ 1 operations from https://d.com/specs/$n"), r.value)
        }
    }

    // ---------- fetching: JavaScript rendering mode ----------

    private val shell = "<html><body><div id=\"root\"></div><script src=\"/app.js\"></script></body></html>"
    private val renderedPage = html("<h1>Rendered</h1><p>" + "Content built by JavaScript. ".repeat(20) + "</p><a href='/next'>next</a>")

    private fun spa(t: TestSession) {
        t.routes.html("https://d.com/app", shell)
        t.routes.html("https://d.com/full", html("<p>" + "Plenty of server-rendered text here. ".repeat(20) + "</p>"))
        t.routes.html("https://d.com/next", html("<p>" + "next page text ".repeat(30) + "</p>"))
        t.renderer.pages = mapOf("https://d.com/app" to renderedPage, "https://d.com/full" to renderedPage)
    }

    @Test fun `never does not render`() = runTest {
        val t = TestSession(dir).withNamespace(); spa(t)
        assertEquals(Result.Err("No content extracted from https://d.com/app"), t.session.indexer.indexPage("https://d.com/app", RenderMode.NEVER))
        assertTrue(t.renderer.calls.isEmpty())
    }

    @Test fun `auto renders only thin pages`() = runTest {
        val t = TestSession(dir).withNamespace(); spa(t)
        assertEquals(Result.Ok("Indexed 1 chunks from https://d.com/app (rendered)"), t.session.indexer.indexPage("https://d.com/app", RenderMode.AUTO))
        assertEquals(Result.Ok("Indexed 1 chunks from https://d.com/full"), t.session.indexer.indexPage("https://d.com/full", RenderMode.AUTO))
        assertEquals(listOf("https://d.com/app"), t.renderer.calls)
        assertTrue(records(t, "https://d.com/app").single().text.contains("Content built by JavaScript"))
    }

    @Test fun `always renders every html page but not text or openapi`() = runTest {
        val t = TestSession(dir).withNamespace(); spa(t)
        t.routes.text("https://d.com/notes.txt", "plain notes")
        assertEquals(Result.Ok("Indexed 1 chunks from https://d.com/full (rendered)"), t.session.indexer.indexPage("https://d.com/full", RenderMode.ALWAYS))
        t.session.indexer.indexPage("https://d.com/notes.txt", RenderMode.ALWAYS)
        assertEquals(listOf("https://d.com/full"), t.renderer.calls)
    }

    @Test fun `session default applies when no mode is passed`() = runTest {
        val t = TestSession(dir, defaultRender = RenderMode.AUTO).withNamespace(); spa(t)
        assertEquals(Result.Ok("Indexed 1 chunks from https://d.com/app (rendered)"), t.session.indexer.indexPage("https://d.com/app"))
    }

    @Test fun `alternate wins over rendering`() = runTest {
        val t = TestSession(dir).withNamespace(); spa(t)
        t.routes.text("https://d.com/llms.txt", "- [App](https://d.com/app.md)")
        t.routes.text("https://d.com/app.md", "app markdown", "text/markdown")
        assertEquals(Result.Ok("Indexed 1 chunks from https://d.com/app (Markdown version: https://d.com/app.md)"), t.session.indexer.indexPage("https://d.com/app", RenderMode.ALWAYS))
        assertTrue(t.renderer.calls.isEmpty())
    }

    @Test fun `rendered links are followed by crawl and discover`() = runTest {
        val t = TestSession(dir).withNamespace(); spa(t)
        assertEquals(listOf("https://d.com/app"), t.session.indexer.discoverLinks("https://d.com/app", 1, RenderMode.NEVER))
        assertEquals(listOf("https://d.com/app", "https://d.com/next"), t.session.indexer.discoverLinks("https://d.com/app", 1, RenderMode.AUTO))
        val r = t.session.indexer.indexTree("https://d.com/app", 1, render = RenderMode.AUTO)
        assertEquals(Result.Ok("Indexed 2 pages (0 skipped, 0 failed, 0 blocked by robots.txt) starting from https://d.com/app"), r)
    }

    @Test fun `failed render falls back to static html`() = runTest {
        val t = TestSession(dir).withNamespace(); spa(t)
        t.renderer.pages = emptyMap()
        assertEquals(Result.Ok("Indexed 1 chunks from https://d.com/full"), t.session.indexer.indexPage("https://d.com/full", RenderMode.ALWAYS))
    }

    @Test fun `unavailable renderer is noted once`() = runTest {
        val t = TestSession(dir).withNamespace(); spa(t)
        t.renderer.unavailable = "no browser found"
        assertEquals(
            Result.Ok("Indexed 1 chunks from https://d.com/full\n  (JavaScript rendering unavailable: no browser found)"),
            t.session.indexer.indexPage("https://d.com/full", RenderMode.ALWAYS),
        )
        t.routes.html("https://d.com/full", html("<p>" + "text ".repeat(60) + "</p><a href='/next'>n</a>"))
        val progress = mutableListOf<String>()
        val r = t.session.indexer.indexTree("https://d.com/full", 1, force = true, render = RenderMode.ALWAYS) { progress += it }
        assertEquals(1, progress.count { it == "[failed] JavaScript rendering unavailable: no browser found" })
        assertEquals(Result.Ok("Indexed 2 pages (0 skipped, 0 failed, 0 blocked by robots.txt) starting from https://d.com/full"), r)
    }

    @Test fun `render mode parsing`() {
        assertEquals(RenderMode.AUTO, RenderMode.parse(" Auto "))
        assertEquals(null, RenderMode.parse("sometimes"))
        val e = runCatching { RenderMode.parseOrThrow("sometimes") }.exceptionOrNull()
        assertEquals("Invalid render mode 'sometimes'. Use never, auto or always.", e?.message)
    }
}
