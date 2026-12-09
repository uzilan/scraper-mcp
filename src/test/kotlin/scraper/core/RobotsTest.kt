package scraper.core

import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.io.TempDir
import scraper.Route
import scraper.Routes
import scraper.core.fetch.FetchResult
import scraper.core.fetch.Fetcher
import scraper.core.fetch.RateLimiter
import scraper.core.fetch.Robots
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class RobotsTest {
    @TempDir lateinit var dir: Path

    @Test fun `group selection prefers product token`() {
        val r = Robots.parse("User-agent: *\nDisallow: /\n\nUser-agent: scraper-mcp\nDisallow: /private\n")
        assertTrue(r.isAllowed("/public"))
        assertFalse(r.isAllowed("/private/x"))
        val star = Robots.parse("User-agent: other\nDisallow: /\n\nUser-agent: *\nDisallow: /x\n")
        assertTrue(star.isAllowed("/y"))
        assertFalse(star.isAllowed("/x"))
        assertTrue(Robots.parse("User-agent: other\nDisallow: /\n").isAllowed("/anything"))
    }

    @Test fun `multiple matching groups are merged`() {
        val r = Robots.parse("User-agent: scraper-mcp\nDisallow: /a\n\nUser-agent: Scraper-MCP\nDisallow: /b\n")
        assertFalse(r.isAllowed("/a")); assertFalse(r.isAllowed("/b")); assertTrue(r.isAllowed("/c"))
    }

    @Test fun `longest match wins with allow tie break`() {
        val r = Robots.parse("User-agent: *\nDisallow: /docs\nAllow: /docs/public\nAllow: /same\nDisallow: /same\n")
        assertFalse(r.isAllowed("/docs/secret"))
        assertTrue(r.isAllowed("/docs/public/page"))
        assertTrue(r.isAllowed("/same"))
    }

    @Test fun `wildcards and end anchor`() {
        val r = Robots.parse("User-agent: *\nDisallow: /*.pdf$\nDisallow: /tmp*/x\n")
        assertFalse(r.isAllowed("/files/a.pdf"))
        assertTrue(r.isAllowed("/files/a.pdf?x=1"))
        assertFalse(r.isAllowed("/tmp123/x"))
        assertTrue(r.isAllowed("/tmp123/y"))
    }

    @Test fun `query and percent encoding`() {
        val r = Robots.parse("User-agent: *\nDisallow: /search?q=\nDisallow: /%7Euser\n")
        assertFalse(r.isAllowed("/search?q=abc"))
        assertFalse(r.isAllowed("/~user/page"))
        assertTrue(r.isAllowed("/robots.txt"))
        assertTrue(Robots.parse("User-agent: *\nDisallow: /\n").isAllowed("/robots.txt"))
    }

    private fun fetcher(routes: Routes, clock: () -> Long = System::currentTimeMillis) =
        Fetcher(routes.client(), RateLimiter(100, clock), clock)

    @Test fun `404 allows all and 5xx disallows all, cached 5 min`() = runTest {
        val routes = Routes()
        routes.html("https://a.com/page", "<p>x</p>")
        assertIs<FetchResult.Ok>(fetcher(routes).fetch("https://a.com/page"))

        var now = 1_000_000L
        routes["https://b.com/robots.txt"] = Route(503, "text/plain", "")
        routes.html("https://b.com/page", "<p>x</p>")
        val f = fetcher(routes) { now }
        assertEquals(FetchResult.Blocked, f.fetch("https://b.com/page"))
        routes["https://b.com/robots.txt"] = Route(404, "text/plain", "")
        now += 60_000
        assertEquals(FetchResult.Blocked, f.fetch("https://b.com/page"))
        now += 5 * 60_000
        assertIs<FetchResult.Ok>(f.fetch("https://b.com/page"))
    }

    @Test fun `network error disallows all`() = runTest {
        val f = Fetcher(io.ktor.client.HttpClient(io.ktor.client.engine.mock.MockEngine { error("boom") }), RateLimiter(100))
        assertEquals(FetchResult.Blocked, f.fetch("https://c.com/page"))
    }

    @Test fun `robots cached 24h`() = runTest {
        var now = 0L
        val routes = Routes()
        routes.text("https://a.com/robots.txt", "User-agent: *\nDisallow: /x\n")
        routes.html("https://a.com/y", "y")
        val f = fetcher(routes) { now }
        f.fetch("https://a.com/y"); f.fetch("https://a.com/y")
        assertEquals(1, routes.requests.count { it.endsWith("/robots.txt") })
        now += 24 * 3600 * 1000L + 1
        f.fetch("https://a.com/y")
        assertEquals(2, routes.requests.count { it.endsWith("/robots.txt") })
    }

    @Test fun `redirect hop to disallowed path is blocked`() = runTest {
        val routes = Routes()
        routes.text("https://a.com/robots.txt", "User-agent: *\nDisallow: /secret\n")
        routes["https://a.com/start"] = Route(302, headers = mapOf("Location" to "/secret/page"))
        routes.html("https://a.com/secret/page", "s")
        assertEquals(FetchResult.Blocked, fetcher(routes).fetch("https://a.com/start"))
        assertFalse(routes.requests.contains("https://a.com/secret/page"))
    }

    @Test fun `redirects followed and limited`() = runTest {
        val routes = Routes()
        routes["https://a.com/r0"] = Route(301, headers = mapOf("Location" to "https://a.com/final"))
        routes.html("https://a.com/final", "ok")
        val ok = fetcher(routes).fetch("https://a.com/r0")
        assertIs<FetchResult.Ok>(ok)
        assertEquals("https://a.com/final", ok.page.url)
        for (i in 0..11) routes["https://a.com/loop$i"] = Route(302, headers = mapOf("Location" to "/loop${i + 1}"))
        assertEquals(FetchResult.Failed, fetcher(routes).fetch("https://a.com/loop0"))
    }

    @Test fun `bad scheme fails without request`() = runTest {
        val routes = Routes()
        assertEquals(FetchResult.Failed, fetcher(routes).fetch("ftp://a.com/x"))
        assertTrue(routes.requests.isEmpty())
    }
}
