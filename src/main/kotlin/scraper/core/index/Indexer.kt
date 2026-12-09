package scraper.core.index

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.Json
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
)

class Indexer(private val session: Session) {
    private val store get() = session.store
    private val fetcher get() = session.fetcher
    private val json = Json { ignoreUnknownKeys = true }

    // ---------- record building ----------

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

    /** Indexes a fetched page under [url] (§4.2–4.6). */
    suspend fun indexResponse(writer: Writer, url: String, page: FetchedPage): IndexOutcome {
        if (ContentTypes.isOpenapi(page)) {
            val spec = json.parseToJsonElement(page.bodyText) as JsonObject
            val records = specRecords(url, spec)
            val ok = writer.replaceSource(url, records)
            return IndexOutcome(ok, isOpenapi = true, count = records.size)
        }
        if (ContentTypes.isPlainText(page)) {
            val records = textRecords(url, page.bodyText)
            val ok = writer.replaceSource(url, records)
            return IndexOutcome(ok, false, records.size, leafLinks = Links.fromMarkdown(page.bodyText))
        }
        // Anything else (incl. non-OpenAPI JSON) goes through the HTML branch (§4.2).
        val specs = mutableListOf<Pair<String, Int>>()
        for (link in SwaggerUi.findLinks(page.bodyText, page.url)) {
            for (specUrl in SwaggerUi.resolveSpecUrls(fetcher, link)) {
                val r = fetcher.fetch(specUrl) as? FetchResult.Ok ?: continue
                if (!ContentTypes.isOpenapi(r.page)) continue
                val spec = json.parseToJsonElement(r.page.bodyText) as JsonObject
                val recs = specRecords(specUrl, spec)
                if (writer.replaceSource(specUrl, recs)) specs += specUrl to recs.size
            }
        }
        val markdown = HtmlToMarkdown.convert(page.bodyText, page.url)
        val records = textRecords(url, markdown)
        val ok = writer.replaceSource(url, records)
        return IndexOutcome(ok, false, records.size, specs, links = Links.fromHtml(page.bodyText, page.url))
    }

    private fun linksOf(page: FetchedPage): Pair<List<String>, List<String>> = when {
        ContentTypes.isOpenapi(page) -> emptyList<String>() to emptyList()
        ContentTypes.isPlainText(page) -> emptyList<String>() to Links.fromMarkdown(page.bodyText)
        else -> Links.fromHtml(page.bodyText, page.url) to emptyList()
    }

    // ---------- operations ----------

    suspend fun indexPage(url: String): Result<String> = catching {
        val ns = session.requireNamespace()
        val page = when (val r = fetcher.fetch(url)) {
            is FetchResult.Ok -> r.page
            FetchResult.Blocked -> return Result.Err(Messages.blockedByRobots(url))
            FetchResult.Failed -> return Result.Err(Messages.failedToFetch(url))
        }
        val outcome = store.writeSession(ns) { indexResponse(it, url, page) }
        if (!outcome.ok && outcome.specs.isEmpty()) return Result.Err(Messages.noContent(url))
        buildString {
            if (outcome.ok) {
                append(
                    if (outcome.isOpenapi) Messages.indexedOperations(outcome.count, url)
                    else Messages.indexedChunks(outcome.count, url),
                )
            } else {
                append(Messages.noContent(url))
            }
            for ((specUrl, n) in outcome.specs) append(Messages.specOperations(n, specUrl))
        }
    }

    suspend fun indexTree(
        url: String,
        maxDepth: Int = 2,
        force: Boolean = false,
        onProgress: suspend (String) -> Unit = {},
    ): Result<String> = catching {
        val ns = session.requireNamespace()
        val visited = HashSet<String>()
        val leaves = HashSet<String>()
        val queue = ArrayDeque<Pair<String, Int>>().apply { add(url to 0) }
        var indexed = 0; var skipped = 0; var failed = 0; var blocked = 0

        fun enqueue(links: List<String>, leafLinks: List<String>, d: Int) {
            for (l in links) if (l !in visited) queue.add(l to d + 1)
            for (l in leafLinks) if (l !in visited) { leaves += l; queue.add(l to d + 1) }
        }

        store.writeSession(ns) { writer ->
            while (queue.isNotEmpty()) {
                currentCoroutineContext().ensureActive()
                val (u, d) = queue.removeFirst()
                if (!visited.add(u)) continue
                val isLeaf = u in leaves
                if (!force && store.hasSource(ns, u)) {
                    skipped++; onProgress(Messages.PREFIX_SKIPPED + u)
                    if (!isLeaf && d < maxDepth) {
                        (fetcher.fetch(u) as? FetchResult.Ok)?.let { val (l, lf) = linksOf(it.page); enqueue(l, lf, d) }
                    }
                    continue
                }
                val page = when (val r = fetcher.fetch(u)) {
                    is FetchResult.Ok -> r.page
                    FetchResult.Blocked -> { blocked++; onProgress(Messages.PREFIX_BLOCKED + u); continue }
                    FetchResult.Failed -> { failed++; onProgress(Messages.PREFIX_FAILED + u); continue }
                }
                val result = try {
                    indexResponse(writer, u, page)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    log.warn(e) { "indexing $u failed" }
                    failed++; onProgress(Messages.PREFIX_FAILED + u); continue
                }
                if (result.ok) { indexed++; onProgress(Messages.PREFIX_INDEXED + u) }
                if (!isLeaf && d < maxDepth && !result.isOpenapi) enqueue(result.links, result.leafLinks, d)
            }
        }
        Messages.treeSummary(indexed, skipped, failed, blocked, url)
    }

    suspend fun discoverLinks(url: String, maxDepth: Int = 2, onProgress: suspend (String) -> Unit = {}): List<String> {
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
            val (links, leafLinks) = linksOf(page)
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
