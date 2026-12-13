package scraper.steps

import io.cucumber.java.en.Given
import io.cucumber.java.en.Then
import io.cucumber.java.en.When
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.PDPage
import org.apache.pdfbox.pdmodel.PDPageContentStream
import org.apache.pdfbox.pdmodel.font.PDType1Font
import org.apache.pdfbox.pdmodel.font.Standard14Fonts
import org.apache.poi.xssf.usermodel.XSSFWorkbook
import scraper.FakeEmbedder
import scraper.core.Result
import scraper.core.UserError
import scraper.core.embed.EmbedderStatus
import scraper.core.embed.OnnxMiniLmEmbedder
import scraper.core.embed.WarmUp
import scraper.core.search.Search
import scraper.core.search.SearchResponse
import scraper.core.store.NamespaceMeta
import scraper.core.store.Record
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.readText
import kotlin.io.path.writeBytes
import kotlin.io.path.writeText
import kotlin.math.abs
import kotlin.math.sqrt
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** Steps for search, document-upload and vector-store features. */
class CoreSteps(private val w: World) {
    private val session get() = w.t.session
    private val store get() = w.t.store
    private var search: Result<SearchResponse>? = null
    private var requestsBefore = 0

    // ---------- pages and search ----------

    @Given("page {string} with {int} chunk(s) about {string} is indexed")
    fun pageWithChunks(url: String, chunks: Int, topic: String) = runBlocking {
        w.routes.text(url, w.paragraphs(chunks, topic))
        assertIs<Result.Ok<*>>(session.indexer.indexPage(url))
        assertEquals(chunks, store.recordsFor(w.ns, url).size, "fixture should produce $chunks chunks")
    }

    @Given("{int} pages about {string} are indexed")
    fun pagesAbout(n: Int, topic: String) = runBlocking {
        repeat(n) { i ->
            val url = "https://d.com/p$i"
            w.routes.text(url, "$topic page $i")
            session.indexer.indexPage(url)
        }
    }

    @Given("the network is unavailable")
    fun networkDown() {
        w.routes.table.clear()
        requestsBefore = w.routes.requests.size
    }

    @When("I search for {string} with {int} results")
    fun searchFor(query: String, n: Int) = runBlocking {
        requestsBefore = w.routes.requests.size
        search = session.search.searchDocs(query, n).also { w.record(it) }
    }

    private fun hits() = (search as? Result.Ok)?.value ?: error("search failed: $search")

    @Then("the search returns {int} results in descending relevance")
    fun searchReturns(n: Int) {
        val r = hits().results
        assertEquals(n, r.size, r.toString())
        assertTrue(r.zipWithNext().all { (a, b) -> a.relevance_score >= b.relevance_score })
    }

    @Then("the references are {string}")
    fun referencesAre(csv: String) = assertEquals(csv.split(", "), hits().references)

    @Then("no HTTP request was made during the search")
    fun noRequestsDuringSearch() = assertEquals(requestsBefore, w.routes.requests.size)

    // ---------- documents ----------

    private fun upload(name: String, bytes: ByteArray) = runBlocking { w.record(session.documents.upload(name, bytes)) }

    @When("I upload {string} containing {string}")
    fun uploadText(name: String, text: String) = upload(name, text.toByteArray())

    @When("I upload {string} containing:")
    fun uploadBlock(name: String, text: String) = upload(name, text.toByteArray())

    @Given("I uploaded {string} containing {string}")
    fun uploaded(name: String, text: String) {
        upload(name, text.toByteArray())
        assertTrue(w.result!!.startsWith("Indexed"), w.result)
    }

    @Given("I uploaded {string} as a valid PDF saying {string}")
    fun uploadedPdf(name: String, text: String) {
        upload(name, pdf(text))
        assertTrue(w.result!!.startsWith("Indexed"), w.result)
    }

    @When("I upload a workbook {string} with sheets {string} and {string}")
    fun uploadWorkbook(name: String, a: String, b: String) = upload(name, xlsx(a, b))

    @Given("the stored file {string} is corrupted")
    fun corrupt(name: String) = w.t.dirs.uploads(w.ns).resolve(name).writeText("garbage, not the original format")

    @When("I clear the index")
    fun clear() = runBlocking { w.record(session.indexer.clearIndex()) }

    @When("I delete document {string}")
    fun deleteDocument(name: String) = runBlocking { w.record(session.documents.delete(name)) }

    @When("I re-index document {string}")
    fun reindexOne(name: String) = runBlocking { w.record(session.documents.reindex(name)) }

    @When("I re-index all documents")
    fun reindexAll() = runBlocking { w.record(session.documents.reindex()) }

    @Given("the namespace has {int} more records")
    fun moreRecords(n: Int) = runBlocking {
        val url = "https://d.com/bulk"
        store.replaceSource(w.ns, url, (0 until n).map { rec(url, it) })
    }

    @Then("the upload folder of {string} contains {string}")
    fun uploadContains(ns: String, name: String) = assertTrue(Files.exists(w.t.dirs.uploads(ns).resolve(name)))

    @Then("the upload folder of {string} is empty")
    fun uploadEmpty(ns: String) {
        val dir = w.t.dirs.uploads(ns)
        assertTrue(!Files.exists(dir) || dir.listDirectoryEntries().isEmpty(), "uploads: ${if (Files.exists(dir)) dir.listDirectoryEntries() else ""}")
    }

    @Then("nothing was written outside the upload folder")
    fun nothingOutside() {
        val uploads = w.t.dirs.uploads(w.ns)
        val stray = Files.walk(w.dataDir).use { s ->
            s.filter { Files.isRegularFile(it) && !it.startsWith(uploads) && !it.startsWith(w.t.dirs.index) && !it.startsWith(w.t.dirs.logs) }.toList()
        }
        assertEquals(emptyList(), stray)
    }

    @Then("source {string} has {int} OpenAPI records")
    fun openapiRecords(url: String, n: Int) = runBlocking {
        val recs = store.recordsFor(w.ns, url)
        assertEquals(n, recs.size)
        assertTrue(recs.all { it.isOpenapi })
    }

    private fun sourceText(url: String) = runBlocking { store.recordsFor(w.ns, url).joinToString("\n\n") { it.text } }

    @Then("the text of source {string} is:")
    fun sourceTextIs(url: String, expected: String) = assertEquals(expected, sourceText(url))

    @Then("the text of source {string} contains {string}")
    fun sourceTextContains(url: String, part: String) {
        val text = sourceText(url)
        val p = part.replace("\\t", "\t")
        assertTrue(p in text, "<$text> should contain <$p>")
    }

    @Then("every listed document has indexed = false")
    fun allNotIndexed() = runBlocking {
        val docs = session.documents.list()
        assertTrue(docs.isNotEmpty())
        assertTrue(docs.none { it.indexed }, docs.toString())
    }

    @Then("searching for {string} returns no results from {string}")
    fun noResultsFrom(query: String, url: String) = runBlocking {
        val r = session.search.searchDocs(query, 50)
        if (r is Result.Ok) assertTrue(r.value.results.none { it.source_url == url })
    }

    @Then("source {string} still has its old records")
    fun oldRecords(url: String) = runBlocking {
        val recs = store.recordsFor(w.ns, url)
        assertTrue(recs.isNotEmpty() && recs.all { "beta" in it.text }, recs.toString())
    }

    // ---------- vector store ----------

    private fun meta(ns: String): JsonObject = Json.parseToJsonElement(w.t.dirs.index.resolve(ns).resolve("namespace.json").readText()).jsonObject

    @Then("namespace.json of {string} has embeddingModel {string}")
    fun metaModel(ns: String, v: String) = assertEquals(v, meta(ns)["embeddingModel"]!!.jsonPrimitive.content)

    @Then("namespace.json of {string} has dimensions {int}")
    fun metaDims(ns: String, v: Int) = assertEquals(v, meta(ns)["dimensions"]!!.jsonPrimitive.int)

    @Then("namespace.json of {string} has similarity {string}")
    fun metaSim(ns: String, v: String) = assertEquals(v, meta(ns)["similarity"]!!.jsonPrimitive.content)

    @Then("namespace.json of {string} has the current schema version")
    fun metaSchema(ns: String) = assertEquals(NamespaceMeta.SCHEMA_VERSION, meta(ns)["schemaVersion"]!!.jsonPrimitive.int)

    @Given("namespace.json of {string} says dimensions {int}")
    fun setDims(ns: String, v: Int) {
        val updated = JsonObject(meta(ns) + ("dimensions" to JsonPrimitive(v)))
        w.t.dirs.index.resolve(ns).resolve("namespace.json").writeText(updated.toString())
    }

    @Given("{string} serves an OpenAPI spec with {string} without operationId")
    fun specWithoutOpId(url: String, op: String) {
        val (method, path) = op.split(" ")
        w.routes.json(url, """{"openapi":"3.0.0","info":{"title":"T"},"paths":{"$path":{"${method.lowercase()}":{"summary":"s"}}}}""")
    }

    @Then("source {string} has a record with ID {string}")
    fun recordWithId(url: String, id: String) = runBlocking {
        assertTrue(store.recordsFor(w.ns, url).any { it.id == id }, store.recordsFor(w.ns, url).map { it.id }.toString())
    }

    private fun rec(url: String, i: Int) = "text $i of $url".let { Record("$url::$i", url, i, it, FakeEmbedder.vector(it)) }

    @Given("source {string} is stored with {int} chunks")
    fun storeChunks(url: String, n: Int) = runBlocking { store.replaceSource(w.ns, url, (0 until n).map { rec(url, it) }); Unit }

    @Then("source {string} has exactly {int} records")
    fun exactRecords(url: String, n: Int) = runBlocking { assertEquals(n, store.recordsFor(w.ns, url).size) }

    @Then("no record IDs are duplicated")
    fun noDuplicates() = runBlocking {
        val ids = store.sources(w.ns).flatMap { s -> store.recordsFor(w.ns, s.url).map { it.id } }
        assertEquals(ids.distinct(), ids)
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val release = CompletableDeferred<Unit>()
    private var otherWrite: Deferred<Boolean>? = null

    @Given("another process holds the write lock on {string}")
    fun otherHoldsLock(ns: String) = runBlocking {
        val other = w.otherProcess()
        val holding = CompletableDeferred<Unit>()
        otherWrite = scope.async {
            other.store.writeSession(ns) { writer ->
                holding.complete(Unit)
                release.await()
                writer.replaceSource("https://d.com/crawl", listOf(rec("https://d.com/crawl", 0)))
            }
        }
        holding.await()
    }

    @When("this process writes to {string}")
    fun thisWrites(ns: String) = runBlocking {
        w.result = try {
            store.replaceSource(ns, "https://d.com/mine", listOf(rec("https://d.com/mine", 0))).toString()
        } catch (e: UserError) {
            e.message
        }
    }

    @Then("the other process can still finish its write")
    fun otherFinishes() = runBlocking {
        release.complete(Unit)
        assertTrue(withTimeout(10_000) { otherWrite!!.await() })
    }

    @Given("another process commits source {string} with {int} chunks to {string}")
    fun otherCommits(url: String, n: Int, ns: String) = runBlocking {
        w.otherProcess().store.replaceSource(ns, url, (0 until n).map { rec(url, it) }); Unit
    }

    @Then("this process sees source {string} with {int} records")
    fun thisSees(url: String, n: Int) = runBlocking { assertEquals(n, store.recordsFor(w.ns, url).size) }

    private var score = 0.0

    @When("Lucene returns score {double}")
    fun luceneScore(s: Double) { score = s }

    @Then("relevance is {double}")
    fun relevanceIs(r: Double) = assertEquals(r, Search.fromLuceneScore(score))

    @Given("source {string} is stored with {int} operations and {int} text chunk(s)")
    fun storeMixed(url: String, ops: Int, chunks: Int) = runBlocking {
        val records = (0 until ops).map { Record("$url::op$it", url, -1, "op $it", FakeEmbedder.vector("op $it"), true, "/p$it", "get") } +
            (0 until chunks).map { rec(url, it) }
        store.replaceSource(w.ns, url, records); Unit
    }

    @Then("the source summary for {string} shows {int} records and is OpenAPI")
    fun summaryShows(url: String, n: Int) = runBlocking {
        val s = store.sources(w.ns).single { it.url == url }
        assertEquals(n, s.chunks)
        assertTrue(s.isOpenapi)
    }

    private var pooled: FloatArray? = null

    @When("the model's token vectors for a text are pooled")
    fun pool() {
        val rnd = Random(42)
        val tokens = Array(7) { FloatArray(384) { rnd.nextFloat() * 2 - 1 } }
        val mask = longArrayOf(1, 1, 1, 1, 1, 0, 0) // two padding tokens
        pooled = OnnxMiniLmEmbedder.meanPoolNormalize(tokens, mask, 0)
    }

    @Then("the embedding has {int} components and unit length")
    fun unitLength(dim: Int) {
        val v = pooled!!
        assertEquals(dim, v.size)
        assertTrue(abs(sqrt(v.fold(0.0) { a, x -> a + x * x }) - 1.0) < 1e-5)
    }

    private var embedder: OnnxMiniLmEmbedder? = null

    @Given("the model download serves files with the wrong SHA-256")
    fun corruptDownload() {
        val client = { HttpClient(MockEngine { respond("not the model") }) }
        embedder = OnnxMiniLmEmbedder(w.dataDir.resolve("models"), client, "https://models.test")
    }

    @When("the embedding model warms up")
    fun warmUp() = runBlocking { runCatching { embedder!!.warmUp().await() }; Unit }

    @Then("the warm-up fails with a checksum mismatch")
    fun checksumMismatch() {
        val s = embedder!!.status.value
        assertIs<EmbedderStatus.Failed>(s)
        assertTrue("checksum mismatch" in s.reason, s.reason)
        embedder!!.close()
    }

    @Then("no model file is left in the model directory")
    fun noModelFiles() {
        val dir = w.dataDir.resolve("models")
        assertTrue(!Files.exists(dir) || dir.listDirectoryEntries().isEmpty(), dir.listDirectoryEntries().toString())
    }

    private var attempts = 0
    private var warm: WarmUp? = null
    private var second: Result<Unit>? = null

    @Given("a warm-up that fails on its first attempt")
    fun flakyWarmUp() {
        warm = WarmUp(scope) { if (++attempts == 1) error("network down") }
    }

    @When("warm-up is started, fails, and is started again")
    fun startTwice() = runBlocking {
        assertTrue(runCatching { warm!!.start().await() }.isFailure)
        second = runCatching { warm!!.start().await() }.fold({ Result.Ok(it) }, { Result.Err(it.message ?: "") })
    }

    @Then("a second attempt runs and succeeds")
    fun secondSucceeds() {
        assertEquals(2, attempts)
        assertIs<Result.Ok<Unit>>(second)
    }

    // ---------- file builders ----------

    private fun pdf(text: String): ByteArray = PDDocument().use { d ->
        val p = PDPage(); d.addPage(p)
        PDPageContentStream(d, p).use { cs ->
            cs.beginText(); cs.setFont(PDType1Font(Standard14Fonts.FontName.HELVETICA), 12f)
            cs.newLineAtOffset(50f, 700f); cs.showText(text); cs.endText()
        }
        ByteArrayOutputStream().also { d.save(it) }.toByteArray()
    }

    private fun xlsx(a: String, b: String): ByteArray = XSSFWorkbook().use { wb ->
        wb.createSheet(a).createRow(0).apply { createCell(0).setCellValue("apple"); createCell(1).setCellValue(3.0) }
        wb.createSheet(b).createRow(0).createCell(0).setCellValue("remember the milk")
        ByteArrayOutputStream().also { wb.write(it) }.toByteArray()
    }
}
