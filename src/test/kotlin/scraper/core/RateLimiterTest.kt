package scraper.core

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import scraper.Route
import scraper.Routes
import scraper.core.fetch.FetchResult
import scraper.core.fetch.Fetcher
import scraper.core.fetch.RateLimiter
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class RateLimiterTest {
    @Test fun `same origin spaced by interval`() = runTest {
        val rl = RateLimiter(1000) { currentTime }
        val starts = mutableListOf<Long>()
        repeat(3) { rl.acquire("https://a.com"); starts += currentTime }
        assertEquals(listOf(0L, 1000L, 2000L), starts)
    }

    @Test fun `different origins not delayed`() = runTest {
        val rl = RateLimiter(1000) { currentTime }
        listOf("https://a.com", "https://b.com", "https://c.com").map { async { rl.acquire(it); currentTime } }
            .awaitAll().forEach { assertEquals(0L, it) }
    }

    @Test fun `minimum interval and crawl delay override capped`() = runTest {
        assertEquals(100, RateLimiter(5).intervalMs)
        val rl = RateLimiter(1000) { currentTime }
        rl.setCrawlDelay("https://a.com", 2.5)
        assertEquals(2500, rl.effectiveInterval("https://a.com"))
        rl.setCrawlDelay("https://a.com", 100.0)
        assertEquals(30_000, rl.effectiveInterval("https://a.com"))
    }

    @Test fun `crawl delay from robots applies`() = runTest {
        val routes = Routes()
        routes.text("https://a.com/robots.txt", "User-agent: *\nCrawl-delay: 3\n")
        routes.html("https://a.com/1", "1"); routes.html("https://a.com/2", "2")
        val f = Fetcher(routes.client(), RateLimiter(1000) { currentTime }) { currentTime }
        f.fetch("https://a.com/1")
        val before = currentTime
        f.fetch("https://a.com/2")
        assertTrue(currentTime - before >= 3000, "waited ${currentTime - before}")
    }

    @Test fun `retry-after on 429 retried once and capped`() = runTest {
        val routes = Routes()
        routes["https://a.com/x"] = Route(429, headers = mapOf("Retry-After" to "120"))
        val f = Fetcher(routes.client(), RateLimiter(100) { currentTime }) { currentTime }
        val start = currentTime
        assertEquals(FetchResult.Failed, f.fetch("https://a.com/x"))
        assertEquals(2, routes.requests.count { it == "https://a.com/x" })
        assertTrue(currentTime - start in 60_000..61_000, "waited ${currentTime - start}")
        routes["https://a.com/y"] = Route(503, headers = mapOf("Retry-After" to "2"))
        f.fetch("https://a.com/y")
        assertEquals(2, routes.requests.count { it == "https://a.com/y" })
        routes["https://a.com/z"] = Route(503)
        f.fetch("https://a.com/z")
        assertEquals(1, routes.requests.count { it == "https://a.com/z" })
    }

    @Test fun `cancellation while waiting`() = runTest {
        val rl = RateLimiter(10_000) { currentTime }
        rl.acquire("https://a.com")
        var done = false
        val job = launch { rl.acquire("https://a.com"); done = true }
        advanceTimeBy(500)
        job.cancel()
        advanceTimeBy(20_000)
        assertEquals(false, done)
        assertIs<Unit>(Unit)
    }
}
