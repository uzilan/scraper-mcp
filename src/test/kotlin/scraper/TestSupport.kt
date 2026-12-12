package scraper

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import scraper.core.DataDirs
import scraper.core.Session
import scraper.core.embed.Embedder
import scraper.core.embed.EmbedderStatus
import scraper.core.embed.ModelUnavailableException
import scraper.core.fetch.Fetcher
import scraper.core.fetch.RateLimiter
import scraper.core.store.LuceneVectorStore
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.sqrt

/** Deterministic bag-of-words embedder: lexically similar texts score higher. */
class FakeEmbedder : Embedder {
    private val _status = MutableStateFlow<EmbedderStatus>(EmbedderStatus.Ready)
    override val status: StateFlow<EmbedderStatus> = _status

    /** When set, warm-up waits on this gate (completing it with an exception fails the warm-up). */
    @Volatile var gate: CompletableDeferred<Unit>? = null
    @Volatile private var warm: Deferred<Unit>? = null
    var warmUpCalls = 0

    fun hold(status: EmbedderStatus = EmbedderStatus.Downloading(10_000_000, 90_000_000)): CompletableDeferred<Unit> {
        val g = CompletableDeferred<Unit>()
        gate = g
        warm = null
        _status.value = status
        return g
    }

    @Synchronized
    override fun warmUp(): Deferred<Unit> {
        warm?.let { if (!it.isCompleted || it.getCompletionExceptionOrNull() == null) return it }
        warmUpCalls++
        val g = gate ?: return CompletableDeferred(Unit).also { warm = it; _status.value = EmbedderStatus.Ready }
        val d = CompletableDeferred<Unit>()
        g.invokeOnCompletion { e ->
            if (e == null) { _status.value = EmbedderStatus.Ready; d.complete(Unit) }
            else { _status.value = EmbedderStatus.Failed(e.message ?: "x"); d.completeExceptionally(ModelUnavailableException(e.message ?: "x")) }
        }
        warm = d
        return d
    }

    override suspend fun embed(texts: List<String>): List<FloatArray> {
        warmUp().await()
        return texts.map(::vector)
    }

    companion object {
        fun vector(text: String): FloatArray {
            val v = FloatArray(384)
            v[383] = 0.01f
            for (tok in text.lowercase().split(Regex("[^a-z0-9]+")).filter { it.isNotEmpty() }) {
                v[Math.floorMod(tok.hashCode(), 383)] += 1f
            }
            val n = sqrt(v.fold(0f) { a, x -> a + x * x })
            for (i in v.indices) v[i] /= n
            return v
        }
    }
}

data class Route(
    val status: Int = 200,
    val contentType: String = "text/html",
    val body: String = "",
    val headers: Map<String, String> = emptyMap(),
    val delayMs: Long = 0,
)

/** Route table for MockEngine; unknown URLs → 404. */
class Routes {
    val table = mutableMapOf<String, Route>()
    val requests = CopyOnWriteArrayList<String>()

    fun html(url: String, body: String) { table[url] = Route(body = body) }
    fun text(url: String, body: String, ct: String = "text/plain") { table[url] = Route(contentType = ct, body = body) }
    fun json(url: String, body: String) { table[url] = Route(contentType = "application/json", body = body) }
    operator fun set(url: String, r: Route) { table[url] = r }

    fun client() = HttpClient(MockEngine { req ->
        val url = req.url.toString()
        requests += url
        val r = table[url] ?: Route(404, "text/plain", "not found")
        if (r.delayMs > 0) kotlinx.coroutines.delay(r.delayMs)
        val hs = (mapOf(HttpHeaders.ContentType to r.contentType) + r.headers).map { it.key to listOf(it.value) }
        respond(r.body, HttpStatusCode.fromValue(r.status), headersOf(*hs.toTypedArray()))
    }) {
        followRedirects = false
        expectSuccess = false
    }
}

/** Renderer that returns canned HTML per URL and records calls. */
class FakeRenderer(var pages: Map<String, String> = emptyMap(), var unavailable: String? = null) : scraper.core.render.Renderer {
    val calls = CopyOnWriteArrayList<String>()
    override val status: StateFlow<scraper.core.render.RendererStatus> = MutableStateFlow(scraper.core.render.RendererStatus.Ready)
    override suspend fun render(url: String): scraper.core.render.RenderResult {
        calls += url
        unavailable?.let { return scraper.core.render.RenderResult.Unavailable(it) }
        return pages[url]?.let { scraper.core.render.RenderResult.Html(it) }
            ?: scraper.core.render.RenderResult.Failed("no canned page for $url")
    }
}

class TestSession(
    dataDir: Path,
    val routes: Routes = Routes(),
    inMemory: Boolean = true,
    intervalMs: Long = 100,
    val renderer: FakeRenderer = FakeRenderer(),
    defaultRender: scraper.core.render.RenderMode = scraper.core.render.RenderMode.NEVER,
) {
    val embedder = FakeEmbedder()
    val dirs = DataDirs(dataDir)
    val fetcher = Fetcher(routes.client(), RateLimiter(intervalMs))
    val store = LuceneVectorStore(dirs.index, inMemory = inMemory)
    val session = Session(dirs, store, embedder, fetcher, renderer, defaultRender)

    fun withNamespace(name: String = "test-ns"): TestSession = apply { session.namespaces.create(name) }
}

fun html(body: String, title: String = "Page") = "<html><head><title>$title</title></head><body>$body</body></html>"
