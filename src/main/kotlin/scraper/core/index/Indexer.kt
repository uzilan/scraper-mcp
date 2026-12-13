package scraper.core.index

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerialName
import scraper.core.Messages
import scraper.core.Result
import scraper.core.Session
import scraper.core.catching
import scraper.core.fetch.ContentTypes
import scraper.core.fetch.FetchResult
import scraper.core.fetch.FetchedPage
import scraper.core.fetch.Fetcher
import scraper.core.render.RenderMode
import scraper.core.render.RenderResult
import scraper.core.openapi.OpenApi
import scraper.core.openapi.SwaggerUi
import scraper.core.parse.Chunker
import scraper.core.parse.HtmlToMarkdown
import scraper.core.parse.Links
import scraper.core.store.Record
import scraper.core.store.Writer
import kotlin.coroutines.cancellation.CancellationException

private val log = KotlinLogging.logger {}

@Serializable
data class IndexedPage(val url: String, val chunks: Int, @SerialName("is_openapi") val isOpenapi: Boolean)

/** Outcome of indexing one fetched response. */
data class IndexOutcome(
    val ok: Boolean,
    val isOpenapi: Boolean,
    val count: Int,
    val specs: List<Pair<String, Int>> = emptyList(),
    val links: List<String> = emptyList(),
    val leafLinks: List<String> = emptyList(),
    /** Markdown alternate the records came from (fetching: Using a Markdown alternate). */
    val alternate: String? = null,
    val rendered: Boolean = false,
    /** Set when rendering was requested but no browser could be started. */
    val renderUnavailable: String? = null,
    /** Operations from specs embedded in the page's text (openapi-indexing: Embedded spec records); [count] is then the number of text chunks. */
    val operations: Int = 0,
)

/** The HTML to use for a page after the render decision (fetching: JavaScript rendering mode). */
private data class PageHtml(val html: String, val rendered: Boolean, val unavailable: String?)

class Indexer(private val session: Session) {
    private val store get() = session.store
    private val fetcher get() = session.fetcher

    // ---------- record building ----------

    /** Records for chunked text: embedded OpenAPI specs become operations, the rest text chunks (openapi-indexing: Embedded spec records). */
    data class Content(val records: List<Record>, val operations: Int, val chunks: Int)

    suspend fun contentRecords(sourceUrl: String, text: String): Content {
        val embedded = OpenApi.extractEmbedded(text)
        if (embedded.specs.isEmpty()) return textRecords(sourceUrl, text).let { Content(it, 0, it.size) }
        val title = text.lineSequence().firstOrNull { it.startsWith("# ") }?.removePrefix("# ")?.trim()
        val ops = embedded.specs.flatMap { OpenApi.operations(it, sourceUrl, title) }.distinctBy { it.id }
        // A remainder of headings only (e.g. "# Delete Race / ## OpenAPI Specification") would outrank the operations.
        val substantive = embedded.remainder.lines().any { it.isNotBlank() && !it.trimStart().startsWith("#") }
        val chunks = if (substantive) Chunker.chunk(embedded.remainder) else emptyList()
        val texts = ops.map { it.text } + chunks
        if (texts.isEmpty()) return Content(emptyList(), 0, 0)
        val vectors = session.embedder.embed(texts)
        val opRecords = ops.mapIndexed { i, op ->
            Record(op.id, sourceUrl, -1, op.text, vectors[i], isOpenapi = true, apiPath = op.path, apiMethod = op.method)
        }
        val chunkRecords = chunks.mapIndexed { i, c -> Record("$sourceUrl::$i", sourceUrl, i, c, vectors[ops.size + i]) }
        return Content(opRecords + chunkRecords, ops.size, chunks.size)
    }

    suspend fun textRecords(sourceUrl: String, text: String): List<Record> {
        val chunks = Chunker.chunk(text)
        if (chunks.isEmpty()) return emptyList()
        val vectors = session.embedder.embed(chunks)
        return chunks.mapIndexed { i, c -> Record("$sourceUrl::$i", sourceUrl, i, c, vectors[i]) }
    }

    suspend fun specRecords(sourceUrl: String, spec: JsonObject): List<Record> {
        val ops = OpenApi.operations(spec, sourceUrl)
        if (ops.isEmpty()) return emptyList()
        val vectors = session.embedder.embed(ops.map { it.text })
        return ops.mapIndexed { i, op ->
            Record(op.id, sourceUrl, -1, op.text, vectors[i], isOpenapi = true, apiPath = op.path, apiMethod = op.method)
        }
    }

    // ---------- rendering ----------

    private suspend fun htmlFor(page: FetchedPage, mode: RenderMode): PageHtml {
        val wanted = when (mode) {
            RenderMode.NEVER -> false
            RenderMode.AUTO -> HtmlToMarkdown.isThin(page.bodyText, page.url)
            RenderMode.ALWAYS -> true
        }
        if (!wanted) return PageHtml(page.bodyText, false, null)
        return when (val r = session.renderer.render(page.url)) {
            is RenderResult.Html -> PageHtml(r.html, true, null)
            is RenderResult.Failed -> {
                log.warn { "rendering ${page.url} failed, using static HTML: ${r.reason}" }
                PageHtml(page.bodyText, false, null)
            }
            is RenderResult.Unavailable -> PageHtml(page.bodyText, false, r.reason)
        }
    }

    /** Fetches the Markdown alternate of an HTML page; null if there is none or it is unusable (fetching: Using a Markdown alternate). */
    private suspend fun alternateText(page: FetchedPage, requestedUrl: String): Pair<String, String>? {
        val altUrl = session.alternates.find(page, requestedUrl) ?: return null
        val r = fetcher.fetch(altUrl) as? FetchResult.Ok ?: return null
        if (!ContentTypes.isPlainText(r.page) || r.page.bodyText.isBlank()) return null
        return altUrl to r.page.bodyText
    }

    /** Indexes a fetched page under [url] (page-indexing, openapi-indexing and fetching specs). */
    suspend fun indexResponse(writer: Writer, url: String, page: FetchedPage, mode: RenderMode = session.defaultRender): IndexOutcome {
        ContentTypes.parseSpec(page)?.let { spec ->
            val records = specRecords(url, spec)
            val ok = writer.replaceSource(url, records)
            return IndexOutcome(ok, isOpenapi = true, count = records.size)
        }
        if (ContentTypes.isPlainText(page)) {
            val c = contentRecords(url, page.bodyText)
            val ok = writer.replaceSource(url, c.records)
            return IndexOutcome(ok, false, c.chunks, leafLinks = Links.fromMarkdown(page.bodyText), operations = c.operations)
        }
        // Anything else (incl. non-OpenAPI JSON) goes through the HTML branch (fetching: Content-type classification).
        val alternate = alternateText(page, url)
        val ph = if (alternate == null) htmlFor(page, mode) else PageHtml(page.bodyText, false, null)
        val specs = mutableListOf<Pair<String, Int>>()
        for (specUrl in SwaggerUi.specUrls(fetcher, ph.html, page.url)) {
            val r = fetcher.fetch(specUrl) as? FetchResult.Ok ?: continue
            val spec = ContentTypes.parseSpec(r.page) ?: continue
            val recs = specRecords(specUrl, spec)
            if (writer.replaceSource(specUrl, recs)) specs += specUrl to recs.size
        }
        val text = alternate?.second ?: HtmlToMarkdown.convert(ph.html, page.url)
        val c = contentRecords(url, text)
        val ok = writer.replaceSource(url, c.records)
        return IndexOutcome(
            ok, false, c.chunks, specs, links = Links.fromHtml(ph.html, page.url), operations = c.operations,
            alternate = alternate?.first, rendered = ph.rendered, renderUnavailable = ph.unavailable,
        )
    }

    /** Links of a page for crawling; HTML pages are rendered per [mode]. Third value: render-unavailable reason. */
    private suspend fun linksOf(page: FetchedPage, mode: RenderMode): Triple<List<String>, List<String>, String?> = when {
        ContentTypes.isOpenapi(page) -> Triple(emptyList(), emptyList(), null)
        ContentTypes.isPlainText(page) -> Triple(emptyList(), Links.fromMarkdown(page.bodyText), null)
        else -> htmlFor(page, mode).let { Triple(Links.fromHtml(it.html, page.url), emptyList(), it.unavailable) }
    }

    // ---------- operations ----------

    suspend fun indexPage(url: String, render: RenderMode = session.defaultRender): Result<String> = catching {
        val ns = session.requireNamespace()
        val page = when (val r = fetcher.fetch(url)) {
            is FetchResult.Ok -> r.page
            FetchResult.Blocked -> return Result.Err(Messages.blockedByRobots(url))
            FetchResult.Failed -> return Result.Err(Messages.failedToFetch(url))
        }
        val outcome = store.writeSession(ns) { indexResponse(it, url, page, render) }
        if (!outcome.ok && outcome.specs.isEmpty()) {
            return Result.Err(Messages.noContent(url) + (outcome.renderUnavailable?.let { Messages.renderUnavailableNote(it) } ?: ""))
        }
        buildString {
            if (outcome.ok) {
                append(
                    if (outcome.isOpenapi) Messages.indexedOperations(outcome.count, url)
                    else Messages.indexed(outcome.operations, outcome.count, url),
                )
                outcome.alternate?.let { append(Messages.viaMarkdown(it)) }
                if (outcome.rendered) append(Messages.RENDERED)
            } else {
                append(Messages.noContent(url))
            }
            for ((specUrl, n) in outcome.specs) append(Messages.specOperations(n, specUrl))
            outcome.renderUnavailable?.let { append(Messages.renderUnavailableNote(it)) }
        }
    }

    suspend fun indexTree(
        url: String,
        maxDepth: Int = 2,
        force: Boolean = false,
        render: RenderMode = session.defaultRender,
        onProgress: suspend (String) -> Unit = {},
    ): Result<String> = catching {
        val ns = session.requireNamespace()
        val visited = HashSet<String>()
        val leaves = HashSet<String>()
        val queue = ArrayDeque<Pair<String, Int>>().apply { add(url to 0) }
        var indexed = 0; var skipped = 0; var failed = 0; var blocked = 0
        var unavailableReported = false

        fun enqueue(links: List<String>, leafLinks: List<String>, d: Int) {
            for (l in links) if (l !in visited) queue.add(l to d + 1)
            for (l in leafLinks) if (l !in visited) { leaves += l; queue.add(l to d + 1) }
        }

        suspend fun noteUnavailable(reason: String?) {
            if (reason != null && !unavailableReported) {
                unavailableReported = true
                onProgress(Messages.renderUnavailableLine(reason))
            }
        }

        store.writeSession(ns) { writer ->
            // Well-known OpenAPI paths on the start origin (openapi-indexing: Well-known spec paths).
            Fetcher.parse(url)?.let { Fetcher.originOf(it) }?.let { origin ->
                for (path in SwaggerUi.WELL_KNOWN_PATHS) {
                    currentCoroutineContext().ensureActive()
                    val specUrl = origin + path
                    if (specUrl == url || !visited.add(specUrl)) continue // the start URL is crawled below
                    if (!force && store.hasSource(ns, specUrl)) {
                        skipped++; onProgress(Messages.PREFIX_SKIPPED + specUrl); continue
                    }
                    val r = fetcher.fetch(specUrl) as? FetchResult.Ok ?: continue
                    val spec = ContentTypes.parseSpec(r.page) ?: continue
                    val ok = try {
                        writer.replaceSource(specUrl, specRecords(specUrl, spec))
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        log.warn(e) { "indexing $specUrl failed" }
                        false
                    }
                    if (ok) { indexed++; onProgress(Messages.PREFIX_INDEXED + specUrl) }
                }
            }
            while (queue.isNotEmpty()) {
                currentCoroutineContext().ensureActive()
                val (u, d) = queue.removeFirst()
                if (!visited.add(u)) continue
                val isLeaf = u in leaves
                if (!force && store.hasSource(ns, u)) {
                    skipped++; onProgress(Messages.PREFIX_SKIPPED + u)
                    if (!isLeaf && d < maxDepth) {
                        (fetcher.fetch(u) as? FetchResult.Ok)?.let {
                            val (l, lf, unavailable) = linksOf(it.page, render)
                            noteUnavailable(unavailable)
                            enqueue(l, lf, d)
                        }
                    }
                    continue
                }
                val page = when (val r = fetcher.fetch(u)) {
                    is FetchResult.Ok -> r.page
                    FetchResult.Blocked -> { blocked++; onProgress(Messages.PREFIX_BLOCKED + u); continue }
                    FetchResult.Failed -> { failed++; onProgress(Messages.PREFIX_FAILED + u); continue }
                }
                val result = try {
                    indexResponse(writer, u, page, render)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    log.warn(e) { "indexing $u failed" }
                    failed++; onProgress(Messages.PREFIX_FAILED + u); continue
                }
                noteUnavailable(result.renderUnavailable)
                if (result.ok) { indexed++; onProgress(Messages.PREFIX_INDEXED + u) }
                if (!isLeaf && d < maxDepth && !result.isOpenapi) enqueue(result.links, result.leafLinks, d)
            }
        }
        Messages.treeSummary(indexed, skipped, failed, blocked, url)
    }

    suspend fun discoverLinks(
        url: String,
        maxDepth: Int = 2,
        render: RenderMode = session.defaultRender,
        onProgress: suspend (String) -> Unit = {},
    ): List<String> {
        val visited = HashSet<String>()
        val leaves = HashSet<String>()
        val result = mutableListOf<String>()
        val queue = ArrayDeque<Pair<String, Int>>().apply { add(url to 0) }
        while (queue.isNotEmpty()) {
            currentCoroutineContext().ensureActive()
            val (u, d) = queue.removeFirst()
            if (!visited.add(u)) continue
            if (!fetcher.isAllowed(u)) continue
            result += u
            onProgress(u)
            if (u in leaves || d >= maxDepth) continue
            val page = (fetcher.fetch(u) as? FetchResult.Ok)?.page ?: continue
            val (links, leafLinks) = linksOf(page, render)
            for (l in links) if (l !in visited) queue.add(l to d + 1)
            for (l in leafLinks) if (l !in visited) { leaves += l; queue.add(l to d + 1) }
        }
        return result
    }

    suspend fun listIndexedPages(): List<IndexedPage> {
        val ns = session.namespace?.takeIf { session.store.exists(it) } ?: return emptyList()
        return store.sources(ns).map { IndexedPage(it.url, it.chunks, it.isOpenapi) }
    }

    suspend fun clearIndex(): Result<String> = catching {
        val ns = session.requireNamespace()
        val n = store.deleteAll(ns)
        if (n == 0) Messages.INDEX_ALREADY_EMPTY else Messages.deletedDocuments(n)
    }

    suspend fun recordsFor(url: String): List<Record> {
        val ns = session.namespace ?: return emptyList()
        return store.recordsFor(ns, url)
    }
}
