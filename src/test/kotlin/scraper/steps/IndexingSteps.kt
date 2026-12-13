package scraper.steps

import io.cucumber.java.en.Given
import io.cucumber.java.en.Then
import io.cucumber.java.en.When
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.flow.MutableStateFlow
import scraper.Route
import scraper.core.fetch.FetchResult
import scraper.core.fetch.Fetcher
import scraper.core.fetch.RateLimiter
import scraper.core.fetch.Robots
import scraper.core.fetch.RobotsRules
import scraper.core.parse.Chunker
import scraper.core.render.BrowserLocator
import scraper.core.render.BrowserUnavailableException
import scraper.core.render.ChromeRenderer
import scraper.core.render.Intercept
import scraper.core.render.InterceptRules
import scraper.core.render.RenderMode
import scraper.core.render.RenderResult
import scraper.html
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Steps for page-indexing, openapi-indexing and fetching features. */
class IndexingSteps(private val w: World) {
    private val session get() = w.t.session
    private val indexer get() = session.indexer
    private val progress = mutableListOf<String>()

    // ---------- serving content ----------

    private fun page(url: String, body: String) = w.routes.html(url, if (body.trimStart().startsWith("<html")) body else html(body))

    @Given("page {string} serves HTML:")
    @Suppress("unused") fun servesHtmlBlock(url: String, body: String) = page(url, body)

    @Given("page {string} serves HTML {string}")
    fun servesHtml(url: String, body: String) = page(url, body)

    @Given("page {string} serves a full HTML page:")
    fun servesFullHtml(url: String, doc: String) = w.routes.html(url, doc)

    @Given("page {string} serves Markdown:")
    fun servesMarkdownBlock(url: String, text: String) = w.routes.text(url, text, "text/markdown")

    @Given("page {string} serves Markdown {string}")
    fun servesMarkdown(url: String, text: String) = w.routes.text(url, text, "text/markdown")

    @Given("page {string} serves text:")
    fun servesTextBlock(url: String, text: String) = w.routes.text(url, text)

    @Given("page {string} serves text {string}")
    fun servesText(url: String, text: String) = w.routes.text(url, text)

    @Given("page {string} serves JSON:")
    fun servesJson(url: String, json: String) = w.routes.json(url, json)

    @Given("page {string} serves YAML:")
    fun servesYaml(url: String, yaml: String) = w.routes.text(url, yaml, "application/yaml")

    @Given("page {string} serves JavaScript:")
    fun servesJs(url: String, js: String) = w.routes.text(url, js, "application/javascript")

    @Given("page {string} returns HTTP {int}")
    fun returnsStatus(url: String, status: Int) { w.routes[url] = Route(status, "text/plain", "error") }

    @Given("page {string} returns HTTP {int} with Retry-After {string}")
    fun returnsRetryAfter(url: String, status: Int, after: String) {
        w.routes[url] = Route(status, "text/plain", "slow down", headers = mapOf("Retry-After" to after))
    }

    @Given("page {string} redirects to {string}")
    fun redirects(url: String, target: String) { w.routes[url] = Route(301, "text/plain", "", headers = mapOf("Location" to target)) }

    @Given("robots.txt of {string} is:")
    fun robots(origin: String, text: String) = w.routes.text("$origin/robots.txt", text)

    @Given("robots.txt of {string} returns HTTP {int}")
    fun robotsStatus(origin: String, status: Int) = returnsStatus("$origin/robots.txt", status)

    @Given("{string} serves an OpenAPI spec with {int} paths, each with GET and POST")
    fun servesSpec(url: String, paths: Int) {
        val p = (1..paths).joinToString(",") { """"/r$it":{"get":{"summary":"list $it"},"post":{"summary":"create $it"}}""" }
        w.routes.json(url, """{"openapi":"3.0.0","info":{"title":"Spec"},"paths":{$p}}""")
    }

    @Given("page {string} serves an OpenAPI spec that mentions {string}")
    fun specMentioning(url: String, link: String) {
        w.routes.json(url, """{"openapi":"3.0.0","info":{"title":"T","description":"See <a href=\"$link\">this</a> and [md]($link)"},"paths":{"/a":{"get":{"summary":"A"}}}}""")
    }

    @Given("page {string} serves HTML with {int} paragraphs about {string} and a Redoc viewer for {string}")
    fun pageWithViewer(url: String, n: Int, topic: String, spec: String) {
        page(url, (1..n).joinToString("") { "<p>${w.paragraph(topic, it)}</p>" } + """<redoc spec-url="$spec"></redoc>""")
    }

    @Given("page {string} serves HTML with {int} characters of text")
    fun pageWithText(url: String, chars: Int) = page(url, "<p>${text(chars)}</p>")

    private fun text(chars: Int) = "Server rendered documentation text. ".repeat(chars / 36 + 1).take(chars)

    @Given("a site where {string} links to {string}, and {string} links to {string}")
    fun site(root: String, a: String, from: String, b: String) {
        val origin = root.trimEnd('/')
        page(root, """<h1>Home</h1><p>Welcome home.</p><a href="$a">A</a>""")
        page("$origin$from", """<h1>A</h1><p>Page A text.</p><a href="$b">deeper</a>""")
        page("$origin$b", "<p>Deep page text.</p>")
    }

    @Given("a site where {string} links to {int} pages")
    fun wideSite(root: String, n: Int) {
        val origin = root.trimEnd('/')
        page(root, "<p>Index page.</p>" + (1..n).joinToString("") { """<a href="/p$it">p$it</a>""" })
        (1..n).forEach { page("$origin/p$it", "<p>Page $it text.</p>") }
    }

    @Given("{int} HTML pages under {string}")
    fun htmlPages(n: Int, prefix: String) = (1..n).forEach { page("$prefix$it", "<p>Page $it body.</p>") }

    // ---------- indexing ----------

    @When("I index page {string} with render {string}")
    fun indexWithRender(url: String, mode: String) = runBlocking { w.record(indexer.indexPage(url, RenderMode.parseOrThrow(mode))) }

    @When("each of those {int} pages is indexed")
    fun indexEach(n: Int) = runBlocking { (1..n).forEach { indexer.indexPage("https://d.com/p$it") } }

    private fun crawl(url: String, depth: Int, force: Boolean = false, render: RenderMode = RenderMode.NEVER) = runBlocking {
        progress.clear()
        w.record(indexer.indexTree(url, depth, force, render) { progress += it })
    }

    @When("I crawl {string} with max depth {int}")
    fun crawlDepth(url: String, depth: Int) = crawl(url, depth)

    @When("I crawl {string} with max depth {int} and force")
    fun crawlForce(url: String, depth: Int) = crawl(url, depth, force = true)

    @When("I crawl {string} with max depth {int} and render {string}")
    fun crawlRender(url: String, depth: Int, mode: String) = crawl(url, depth, render = RenderMode.parseOrThrow(mode))

    @When("the crawl of {string} is cancelled after {int} pages are indexed")
    fun cancelCrawl(url: String, n: Int) = runBlocking {
        val gate = CompletableDeferred<Unit>()
        var indexed = 0
        val job = async {
            indexer.indexTree(url, 1) { line ->
                if (line.startsWith("[indexed] ") && ++indexed == n) { gate.complete(Unit); awaitCancellation() }
            }
        }
        gate.await()
        job.cancel()
        runCatching { job.await() }
        Unit
    }

    private var discovered: List<String> = emptyList()

    @When("I discover links from {string} with max depth {int}")
    fun discover(url: String, depth: Int) = runBlocking { discovered = indexer.discoverLinks(url, depth, RenderMode.NEVER) }

    @Then("the discovered links are {string}")
    fun discoveredAre(csv: String) = assertEquals(csv.split(", "), discovered)

    @Then("nothing was indexed in {string}")
    fun nothingIndexed(ns: String) = runBlocking { assertEquals(0, w.t.store.count(ns)) }

    private fun records(url: String) = runBlocking { w.t.store.recordsFor(w.ns, url) }

    private fun indexedText(url: String) = records(url).joinToString("\n\n") { it.text }

    @Then("the indexed text of {string} contains {string}")
    fun textContains(url: String, part: String) = assertTrue(part in indexedText(url), "<${indexedText(url)}> should contain <$part>")

    @Then("the indexed text of {string} does not contain {string}")
    fun textLacks(url: String, part: String) = assertFalse(part in indexedText(url), "<${indexedText(url)}> should not contain <$part>")

    @Then("the indexed text of {string} is:")
    fun textIs(url: String, expected: String) = assertEquals(expected, indexedText(url))

    @Then("source {string} is indexed")
    fun isIndexed(url: String) = assertTrue(records(url).isNotEmpty(), "$url not indexed")

    @Then("source {string} is not indexed")
    fun notIndexed(url: String) = assertTrue(records(url).isEmpty(), "$url should not be indexed")

    @Then("source {string} has no OpenAPI records")
    fun noOpenapi(url: String) {
        val r = records(url)
        assertTrue(r.isNotEmpty() && r.none { it.isOpenapi }, r.toString())
    }

    @Then("the operations of {string} are {string}")
    fun operationsAre(url: String, csv: String) =
        assertEquals(csv.split(", "), records(url).map { "${it.apiMethod!!.uppercase()} ${it.apiPath}" })

    @Then("the crawl reports {string}")
    fun crawlReports(line: String) = assertTrue(line in progress, progress.toString())

    @Then("the indexed pages are {string}")
    fun indexedPages(csv: String) = runBlocking { assertEquals(csv.split(", "), indexer.listIndexedPages().map { it.url }) }

    @Then("{int} pages are indexed")
    fun pagesIndexed(n: Int) = runBlocking { assertEquals(n, indexer.listIndexedPages().size) }

    // ---------- requests ----------

    @Then("no request was sent to {string}")
    fun noRequestTo(url: String) = assertFalse(url in w.routes.requests, w.routes.requests.toString())

    @Then("{string} was requested {int} times")
    fun requestedTimes(url: String, n: Int) = assertEquals(n, w.routes.requests.count { it == url })

    @Then("robots.txt of {string} was requested {int} times")
    fun robotsRequested(origin: String, n: Int) = requestedTimes("$origin/robots.txt", n)

    // ---------- fetching (virtual time) ----------

    private val fetches = mutableListOf<FetchResult>()
    private var elapsed = 0L
    private val starts = mutableListOf<Long>()

    private fun virtualFetcher(intervalMs: Long, now: () -> Long) = Fetcher(w.routes.client(), RateLimiter(intervalMs, now), now)

    @When("I fetch {string}")
    fun fetch(url: String) = runTest { fetches += virtualFetcher(100) { currentTime }.fetch(url) }

    @When("I fetch {string}, wait 5 minutes, and fetch it again")
    fun fetchTwice(url: String) = runTest {
        val f = virtualFetcher(100) { currentTime }
        fetches += f.fetch(url)
        delay(5 * 60_000L + 1)
        fetches += f.fetch(url)
    }

    @When("{string} and then {string} are fetched with a {int} ms interval")
    fun fetchPair(a: String, b: String, interval: Int) = runTest {
        val f = virtualFetcher(interval.toLong()) { currentTime }
        f.fetch(a); starts += currentTime
        f.fetch(b); starts += currentTime
    }

    @When("{string} is fetched with a {int} ms interval")
    fun fetchTimed(url: String, interval: Int) = runTest {
        val f = virtualFetcher(interval.toLong()) { currentTime }
        val start = currentTime
        fetches += f.fetch(url)
        elapsed = currentTime - start
    }

    private fun name(r: FetchResult) = when (r) { is FetchResult.Ok -> "Ok"; FetchResult.Blocked -> "Blocked"; FetchResult.Failed -> "Failed" }

    @Then("the fetch result is {word}")
    fun fetchResultIs(expected: String) = assertEquals(expected, name(fetches.last()))

    @Then("both fetches were {word}")
    fun bothWere(expected: String) = assertEquals(listOf(expected, expected), fetches.map(::name))

    @Then("the second request started at least {int} ms after the first")
    fun spacedBy(ms: Int) = assertTrue(starts[1] - starts[0] >= ms, "started ${starts[1] - starts[0]} ms apart")

    @Then("the fetch waited {int} seconds")
    fun waited(s: Int) = assertTrue(elapsed in s * 1000L..s * 1000L + 1000, "waited $elapsed ms")

    // ---------- robots rules ----------

    private var rules: RobotsRules? = null

    @Given("robots.txt rules:")
    fun robotsRules(text: String) { rules = Robots.parse(text) }

    @Then("path {string} is allowed")
    fun allowed(path: String) = assertTrue(rules!!.isAllowed(path))

    @Then("path {string} is blocked")
    fun blocked(path: String) = assertFalse(rules!!.isAllowed(path))

    // ---------- chunking ----------

    private var chunks: List<String> = emptyList()

    @When("a text of {int} tokens is chunked")
    fun chunkTokens(n: Int) {
        val words = mutableListOf<String>()
        while (Chunker.countTokens(words.joinToString(" ")) < n) words += "word"
        chunks = Chunker.chunk(words.joinToString(" "))
    }

    @When("a blank text is chunked")
    fun chunkBlank() { chunks = Chunker.chunk("  \n\n  ") }

    @When("a text of {int} paragraphs about {string} is chunked")
    fun chunkParagraphs(n: Int, topic: String) { chunks = Chunker.chunk(w.paragraphs(n, topic)) }

    @When("a single paragraph of {int} tokens is chunked")
    fun chunkLong(n: Int) {
        val words = mutableListOf<String>()
        var i = 0
        while (Chunker.countTokens(words.joinToString(" ")) < n) words += "w${i++}"
        chunks = Chunker.chunk(words.joinToString(" "))
    }

    @Then("{int} chunk(s) is/are produced")
    fun chunkCount(n: Int) = assertEquals(n, chunks.size, chunks.toString())

    @Then("every chunk has at most {int} tokens")
    fun maxTokens(n: Int) {
        assertTrue(chunks.size > 1)
        chunks.forEach { assertTrue(Chunker.countTokens(it) <= n, "chunk has ${Chunker.countTokens(it)} tokens") }
    }

    @Then("consecutive chunks overlap")
    fun overlap() = chunks.zipWithNext().forEach { (a, b) ->
        val firstWord = b.split(Regex("\\s+")).first()
        assertTrue(firstWord in a.split(Regex("\\s+")), "<$firstWord> should appear in the previous chunk")
    }

    @Then("the second chunk starts with text from the end of the first, cut at a word boundary")
    fun overlapPrefix() {
        val prefix = chunks[1].substringBefore("\n\n")
        assertTrue(prefix.isNotBlank() && chunks[0].endsWith(prefix), "<$prefix> should end chunk 1")
        assertTrue(chunks[0].removeSuffix(prefix).let { it.isEmpty() || it.last().isWhitespace() }, "cut mid-word")
    }

    // ---------- rendering ----------

    @Given("the browser renders {string} with {int} characters of text")
    fun browserRenders(url: String, chars: Int) {
        w.renderer.pages = w.renderer.pages + (url to html("<p>${text(chars)}</p>"))
    }

    @Given("rendering of every page fails")
    fun renderFails() { w.renderer.pages = emptyMap() }

    @Given("the browser is unavailable because {string}")
    fun browserUnavailable(reason: String) { w.renderer.unavailable = reason }

    @Then("the browser was not used")
    fun browserNotUsed() = assertEquals(emptyList(), w.renderer.calls.toList())

    private var intercept: Boolean? = null

    @When("the rendered page {string} requests a {word} at {string}")
    fun interceptRequest(page: String, type: String, url: String) = runBlocking {
        intercept = when (InterceptRules.classify(type, url, page)) {
            Intercept.CONTINUE -> true
            Intercept.BLOCK -> false
            Intercept.CHECK_ROBOTS -> session.fetcher.isAllowed(url)
        }
    }

    @Then("the request is blocked")
    fun requestBlocked() = assertEquals(false, intercept)

    private var lookups = 0
    private var downloads = 0
    private var renderer: ChromeRenderer? = null

    private fun locator(env: Map<String, String> = emptyMap()) = BrowserLocator(
        w.dataDir.resolve("browsers"), null, null, { env[it] },
        isExecutable = { lookups++; false },
        download = { _, _, _ -> downloads++; error("no downloads in tests") },
    )

    @Given("a Chrome renderer that records browser lookups")
    fun watchedRenderer() { renderer = ChromeRenderer(locator(), session.fetcher, MutableStateFlow(scraper.core.render.RendererStatus.Idle)) }

    @When("the renderer is closed without rendering any page")
    fun closeRenderer() = renderer!!.close()

    @Then("no browser was looked up or started")
    fun noLookups() {
        assertEquals(0, lookups)
        assertEquals(0, downloads)
    }

    private var located: BrowserLocator? = null

    @Given("no browser is installed and SCRAPER_NO_BROWSER_DOWNLOAD is {string}")
    fun noBrowser(v: String) { located = locator(mapOf("SCRAPER_NO_BROWSER_DOWNLOAD" to v, "PATH" to "/nonexistent")) }

    private var locateError: BrowserUnavailableException? = null

    @When("a browser is located")
    fun locate() = runBlocking { locateError = assertFailsWith<BrowserUnavailableException> { located!!.locate() } }

    @Then("locating fails without downloading anything")
    fun locateFails() {
        assertTrue(locateError != null)
        assertEquals(0, downloads)
        assertFalse(Path.of(w.dataDir.toString(), "browsers").toFile().listFiles().orEmpty().isNotEmpty())
    }

    @Suppress("unused") private val unusedRender = RenderResult.Failed("")
}
