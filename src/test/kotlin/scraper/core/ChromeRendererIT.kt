package scraper.core

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir
import scraper.core.fetch.Fetcher
import scraper.core.fetch.RateLimiter
import scraper.core.parse.HtmlToMarkdown
import scraper.core.render.BrowserLocator
import scraper.core.render.ChromeRenderer
import scraper.core.render.RenderResult
import java.net.InetSocketAddress
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** Opt-in (SCRAPER_IT=1): renders a JavaScript-only page with a real Chrome (installed, SCRAPER_CHROME, or downloaded). */
@EnabledIfEnvironmentVariable(named = "SCRAPER_IT", matches = "1")
class ChromeRendererIT {
    @TempDir lateinit var dir: Path

    /** Also needs SCRAPER_IT_DOWNLOAD=1: ignores installed browsers and downloads chrome-headless-shell (~100 MB). */
    @Test @org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable(named = "SCRAPER_IT_DOWNLOAD", matches = "1")
    fun `downloaded headless shell renders`(): Unit = runBlocking {
        val locator = BrowserLocator(
            dir.resolve("browsers"),
            isExecutable = { p -> !p.toString().startsWith("/Applications/") && !p.toString().contains("/usr/") &&
                java.nio.file.Files.isRegularFile(p) && java.nio.file.Files.isExecutable(p) },
            env = { k -> if (k == "PATH" || k == "SCRAPER_CHROME") null else System.getenv(k) },
        )
        val exe = locator.locate()
        assertTrue(exe.toString().contains("chrome-headless-shell-${BrowserLocator.VERSION}"), exe.toString())
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/app") { ex ->
            val bytes = "<html><body><div id='r'></div><script>document.getElementById('r').innerHTML='<p>Made by headless shell</p>'</script></body></html>".toByteArray()
            ex.responseHeaders.add("Content-Type", "text/html"); ex.sendResponseHeaders(200, bytes.size.toLong()); ex.responseBody.use { it.write(bytes) }
        }
        server.start()
        val renderer = ChromeRenderer(locator, Fetcher(rateLimiter = RateLimiter(100)))
        try {
            val r = renderer.render("http://127.0.0.1:${server.address.port}/app")
            assertIs<RenderResult.Html>(r, r.toString())
            assertTrue(r.html.contains("Made by headless shell"))
        } finally {
            renderer.close(); server.stop(0)
        }
    }

    @Test fun `javascript-built content is rendered and blocked resources are not loaded`(): Unit = runBlocking {
        val hits = CopyOnWriteArrayList<String>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        fun route(path: String, type: String, body: String) = server.createContext(path) { ex ->
            hits += ex.requestURI.path
            val bytes = body.toByteArray()
            ex.responseHeaders.add("Content-Type", type)
            ex.sendResponseHeaders(200, bytes.size.toLong()); ex.responseBody.use { it.write(bytes) }
        }
        route("/app", "text/html", """<html><head><link rel="stylesheet" href="/style.css"></head>
            <body><div id="root"></div><img src="/pixel.png"><script src="/app.js"></script></body></html>""")
        route("/app.js", "application/javascript", """
            fetch('/data.json').then(r => r.json()).then(d => {
              document.getElementById('root').innerHTML = '<h1>' + d.title + '</h1><p>' + d.body + '</p>';
            });""")
        route("/data.json", "application/json", """{"title":"Rendered Title","body":"Text that only exists after JavaScript ran."}""")
        route("/style.css", "text/css", "body{}")
        route("/pixel.png", "image/png", "x")
        server.start()
        val base = "http://127.0.0.1:${server.address.port}"
        val renderer = ChromeRenderer(BrowserLocator(dir.resolve("browsers")), Fetcher(rateLimiter = RateLimiter(100)))
        try {
            val r = renderer.render("$base/app")
            assertIs<RenderResult.Html>(r, r.toString())
            val md = HtmlToMarkdown.convert(r.html, "$base/app")
            assertTrue(md.contains("# Rendered Title"), md)
            assertTrue(md.contains("Text that only exists after JavaScript ran."), md)
            assertTrue("/data.json" in hits)
            assertFalse("/style.css" in hits, "stylesheet should be blocked")
            assertFalse("/pixel.png" in hits, "image should be blocked")
            // second render reuses the browser
            assertIs<RenderResult.Html>(renderer.render("$base/app"))
        } finally {
            renderer.close()
            server.stop(0)
        }
    }
}
