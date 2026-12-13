package scraper.mcp

import io.modelcontextprotocol.kotlin.sdk.client.Client
import io.modelcontextprotocol.kotlin.sdk.client.StdioClientTransport
import io.modelcontextprotocol.kotlin.sdk.server.StdioServerTransport
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.LoggingMessageNotification
import io.modelcontextprotocol.kotlin.sdk.types.Method
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.io.asSink
import kotlinx.io.asSource
import kotlinx.io.buffered
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.io.TempDir
import scraper.TestSession
import scraper.core.embed.EmbedderStatus
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.nio.file.Path
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import io.modelcontextprotocol.kotlin.sdk.types.Progress as SdkProgress

class McpServerTest {
    @TempDir lateinit var dir: Path
    private lateinit var t: TestSession
    private lateinit var client: Client
    private val logs = CopyOnWriteArrayList<LoggingMessageNotification>()
    private val closers = mutableListOf<() -> Unit>()

    private fun connect(timeout: Duration = 20.seconds) = runBlocking {
        t = TestSession(dir)
        val c2s = PipedOutputStream(); val serverIn = PipedInputStream(c2s, 1 shl 20)
        val s2c = PipedOutputStream(); val clientIn = PipedInputStream(s2c, 1 shl 20)
        val server = McpServer(t.session, timeout).build()
        val serverTransport = StdioServerTransport(serverIn.asSource().buffered(), s2c.asSink().buffered())
        val serverJob = async { server.createSession(serverTransport) }
        client = Client(Implementation("test", "1"))
        client.setNotificationHandler<LoggingMessageNotification>(Method.Defined.NotificationsMessage) {
            logs += it; CompletableDeferred(Unit)
        }
        client.connect(StdioClientTransport(clientIn.asSource().buffered(), c2s.asSink().buffered()))
        serverJob.await()
        closers += { runBlocking { client.close(); server.close() } }
    }

    @AfterEach fun close() { closers.forEach { runCatching { it() } } }

    private suspend fun call(name: String, args: Map<String, Any?> = emptyMap()): CallToolResult = client.callTool(name, args)
    private fun CallToolResult.text() = (content.single() as TextContent).text

    @Test fun `tools are listed with schemas and descriptions`() = runBlocking {
        connect()
        val tools = client.listTools().tools.associateBy { it.name }
        assertEquals(15, tools.size)
        assertEquals(McpServer.DESCRIPTIONS.keys, tools.keys)
        McpServer.DESCRIPTIONS.forEach { (n, d) -> assertEquals(d, tools.getValue(n).description) }
        val tree = tools.getValue("index_tree").inputSchema
        assertEquals(listOf("url"), tree.required)
        assertEquals("integer", tree.properties!!["max_depth"]!!.jsonObject["type"]!!.jsonPrimitive.content)
        assertEquals("2", tree.properties!!["max_depth"]!!.jsonObject["default"]!!.jsonPrimitive.content)
        assertEquals("boolean", tree.properties!!["force"]!!.jsonObject["type"]!!.jsonPrimitive.content)
        assertEquals(emptyList(), tools.getValue("reindex_documents").inputSchema.required)
        assertEquals(listOf("filename", "content_b64"), tools.getValue("upload_document").inputSchema.required)
    }

    @Test fun `namespace tools and no-namespace behavior`() = runBlocking {
        connect()
        assertEquals("No namespace selected.", call("current_namespace").text())
        assertEquals("[]", call("list_indexed_pages").text())
        assertEquals("[]", call("list_documents").text())
        assertEquals("No namespace selected. Call use_namespace(name) first.", call("index_page", mapOf("url" to "https://d.com/")).text())
        assertEquals("""{"error":"No namespace selected. Call use_namespace(name) first."}""", call("search_docs", mapOf("query" to "x")).text())
        assertEquals("Invalid name 'x'. Use 3-63 chars, alphanumeric + hyphens/underscores only.", call("create_namespace", mapOf("name" to "x")).text())
        assertEquals("Namespace 'docs' created and is now active.", call("create_namespace", mapOf("name" to "docs")).text())
        call("create_namespace", mapOf("name" to "alpha"))
        assertEquals("""["alpha","docs"]""", call("list_namespaces").text())
        assertEquals("Namespace 'nope' does not exist. Call create_namespace('nope') first.", call("use_namespace", mapOf("name" to "nope")).text())
        assertEquals("Using namespace 'docs'.", call("use_namespace", mapOf("name" to "docs")).text())
        assertEquals("docs", call("current_namespace").text())
        assertEquals("Namespace 'alpha' deleted.", call("delete_namespace", mapOf("name" to "alpha")).text())
        assertEquals("Namespace 'alpha' does not exist.", call("delete_namespace", mapOf("name" to "alpha")).text())
        assertEquals("""{"error":"Namespace is empty. Call index_page(url) first."}""", call("search_docs", mapOf("query" to "x")).text())
    }

    @Test fun `indexing, search, documents and logging notifications`() = runBlocking {
        connect()
        t.routes.html("https://d.com/", "<h1>Home</h1><p>refund policy overview</p><a href='/a'>a</a>")
        t.routes.html("https://d.com/a", "<p>Refunds are issued via POST /refunds</p>")
        call("create_namespace", mapOf("name" to "docs"))
        assertEquals("Indexed 1 chunks from https://d.com/a", call("index_page", mapOf("url" to "https://d.com/a")).text())
        assertEquals(
            "Indexed 1 pages (1 skipped, 0 failed, 0 blocked by robots.txt) starting from https://d.com/",
            call("index_tree", mapOf("url" to "https://d.com/", "max_depth" to 1)).text(),
        )
        delay(200)
        val lines = logs.map { (it.params.data as JsonPrimitive).content }
        assertEquals(listOf("[indexed] https://d.com/", "[skipped] https://d.com/a"), lines)
        assertTrue(logs.all { it.params.logger == "index_tree" && it.params.level.name == "Info" })

        assertEquals("""["https://d.com/","https://d.com/a"]""", call("discover_links", mapOf("url" to "https://d.com/", "max_depth" to 1)).text())
        val pages = Json.parseToJsonElement(call("list_indexed_pages").text()).jsonArray
        assertEquals(JsonObject(mapOf("url" to JsonPrimitive("https://d.com/"), "chunks" to JsonPrimitive(1), "is_openapi" to JsonPrimitive(false))), pages[0])

        val search = call("search_docs", mapOf("query" to "how are refunds issued", "n_results" to 2))
        val obj = Json.parseToJsonElement(search.text()).jsonObject
        assertEquals(setOf("results", "references"), obj.keys)
        val first = obj["results"]!!.jsonArray[0].jsonObject
        assertEquals(setOf("text", "source_url", "relevance_score"), first.keys)
        assertNotNull(search.structuredContent)

        val b64 = Base64.getEncoder().encodeToString("hello notes".toByteArray())
        assertEquals("Indexed 1 chunks from notes.md", call("upload_document", mapOf("filename" to "notes.md", "content_b64" to b64)).text())
        assertEquals("Invalid base64 content", call("upload_document", mapOf("filename" to "x.md", "content_b64" to "%%%")).text())
        val docs = Json.parseToJsonElement(call("list_documents").text()).jsonArray
        assertEquals("""{"name":"notes.md","size":11,"content_type":"text/markdown","indexed":true}""", docs.single().toString())
        assertEquals("Deleted 3 documents from index.", call("clear_index").text())
        assertEquals("Index already empty.", call("clear_index").text())
        assertEquals(false, (Json.parseToJsonElement(call("list_documents").text()) as JsonArray)[0].jsonObject["indexed"]!!.jsonPrimitive.content.toBoolean())
        assertEquals("Indexed 1 chunks from notes.md\nRe-indexed 1 of 1 documents.", call("reindex_documents").text())
        assertEquals("Indexed 1 chunks from notes.md", call("reindex_documents", mapOf("filename" to "notes.md")).text())
        assertEquals("Deleted notes.md", call("delete_document", mapOf("filename" to "notes.md")).text())
        assertEquals("File notes.md not found", call("delete_document", mapOf("filename" to "notes.md")).text())
        assertEquals("No documents to re-index.", call("reindex_documents").text())
    }

    @Test fun `render argument schema, validation and use`() = runBlocking {
        connect()
        val tools = client.listTools().tools.associateBy { it.name }
        for (n in listOf("index_page", "index_tree", "discover_links")) {
            val prop = tools.getValue(n).inputSchema.properties!!["render"]!!.jsonObject
            assertEquals("string", prop["type"]!!.jsonPrimitive.content)
            assertEquals(listOf("never", "auto", "always"), prop["enum"]!!.jsonArray.map { it.jsonPrimitive.content })
            assertTrue("render" !in tools.getValue(n).inputSchema.required.orEmpty())
        }
        call("create_namespace", mapOf("name" to "docs"))
        assertEquals("Invalid render mode 'sometimes'. Use never, auto or always.",
            call("index_page", mapOf("url" to "https://d.com/app", "render" to "sometimes")).text())
        t.routes.html("https://d.com/app", "<html><body><div id='root'></div></body></html>")
        t.renderer.pages = mapOf("https://d.com/app" to "<html><body><h1>Rendered app</h1><p>" + "text ".repeat(60) + "</p></body></html>")
        assertEquals("No content extracted from https://d.com/app", call("index_page", mapOf("url" to "https://d.com/app")).text())
        assertEquals("Indexed 1 chunks from https://d.com/app (rendered)", call("index_page", mapOf("url" to "https://d.com/app", "render" to "auto")).text())
    }

    private suspend fun callWithProgress(name: String, args: Map<String, Any?>): Pair<CallToolResult, List<SdkProgress>> {
        val seen = CopyOnWriteArrayList<SdkProgress>()
        val req = io.modelcontextprotocol.kotlin.sdk.types.CallToolRequest(
            io.modelcontextprotocol.kotlin.sdk.types.CallToolRequestParams(name, kotlinx.serialization.json.JsonObject(args.mapValues { (_, v) ->
                when (v) { is Number -> JsonPrimitive(v); is Boolean -> JsonPrimitive(v); else -> JsonPrimitive(v.toString()) }
            })),
        )
        val r = client.callTool(req, io.modelcontextprotocol.kotlin.sdk.shared.RequestOptions(onProgress = { seen += it }))
        delay(200)
        return r to seen.toList()
    }

    @Test fun `progress notifications for index_tree, discover_links and reindex_documents`() = runBlocking {
        connect()
        t.routes.html("https://d.com/", "<p>home</p><a href='/a'>a</a><a href='/x'>x</a>")
        t.routes.html("https://d.com/a", "<p>alpha</p>")
        call("create_namespace", mapOf("name" to "docs"))

        val (tree, tp) = callWithProgress("index_tree", mapOf("url" to "https://d.com/", "max_depth" to 1))
        assertTrue(tree.text().startsWith("Indexed 2 pages"))
        assertEquals(listOf("1 · [indexed] https://d.com/", "2 · [indexed] https://d.com/a", "3 · [failed] https://d.com/x"), tp.map { it.message })
        assertEquals(listOf(1.0, 2.0, 3.0), tp.map { it.progress })
        assertTrue(tp.all { it.total == null })

        val (_, dp) = callWithProgress("discover_links", mapOf("url" to "https://d.com/", "max_depth" to 1))
        assertEquals(listOf("https://d.com/", "https://d.com/a", "https://d.com/x"), dp.map { it.message })

        val b64 = Base64.getEncoder().encodeToString("one".toByteArray())
        call("upload_document", mapOf("filename" to "a.md", "content_b64" to b64))
        call("upload_document", mapOf("filename" to "b.md", "content_b64" to b64))
        val (_, rp) = callWithProgress("reindex_documents", emptyMap())
        assertEquals(listOf("Indexed 1 chunks from a.md", "Indexed 1 chunks from b.md"), rp.map { it.message })
        assertEquals(listOf(1.0 to 2.0, 2.0 to 2.0), rp.map { it.progress to it.total })

        // without a progress token nothing is sent (the plain call helper sends none)
        assertTrue(call("index_tree", mapOf("url" to "https://d.com/", "max_depth" to 0)).text().contains("pages"))
    }

    @Test fun `waiting for the model reports progress, then counts continue`() = runBlocking {
        connect(timeout = 10.seconds)
        call("create_namespace", mapOf("name" to "docs"))
        t.routes.html("https://d.com/", "<p>home</p>")
        val gate = t.embedder.hold(EmbedderStatus.Downloading(45_000_000, 90_000_000))
        val job = async { callWithProgress("index_tree", mapOf("url" to "https://d.com/", "max_depth" to 0)) }
        delay(2_600)
        gate.complete(Unit)
        val (r, p) = job.await()
        assertTrue(r.text().startsWith("Indexed 1 pages"), r.text())
        val waits = p.filter { it.message == "Downloading search model… 50%" }
        assertTrue(waits.size >= 2, p.map { it.message }.toString())
        assertEquals("1 · [indexed] https://d.com/", p.last().message)
        assertTrue(p.zipWithNext().all { (x, y) -> y.progress > x.progress }, p.map { it.progress }.toString())
    }

    @Test fun `missing argument is an error result`() = runBlocking {
        connect()
        val r = call("create_namespace")
        assertEquals(true, r.isError)
    }

    @Test fun `warm-up does not block non-embedding tools and search waits`() = runBlocking {
        connect(timeout = 3.seconds)
        call("create_namespace", mapOf("name" to "docs"))
        t.routes.text("https://d.com/a.txt", "refunds text")
        call("index_page", mapOf("url" to "https://d.com/a.txt"))
        val gate = t.embedder.hold()
        assertEquals("""["docs"]""", call("list_namespaces").text())
        val pending = async { call("search_docs", mapOf("query" to "refunds")) }
        delay(300)
        gate.complete(Unit)
        assertTrue(pending.await().text().contains("\"results\""))
    }

    @Test fun `still downloading, loading, and failure messages`() = runBlocking {
        connect(timeout = 300.milliseconds)
        call("create_namespace", mapOf("name" to "docs"))
        t.embedder.hold(EmbedderStatus.Downloading(45_000_000, 90_000_000))
        assertEquals(
            "Search model is still downloading (50% of 90 MB). Try again in a moment.",
            call("search_docs", mapOf("query" to "x")).text(),
        )
        val b64 = Base64.getEncoder().encodeToString("x".toByteArray())
        assertEquals(
            "Search model is still downloading (50% of 90 MB). Try again in a moment.",
            call("upload_document", mapOf("filename" to "a.txt", "content_b64" to b64)).text(),
        )
        assertEquals(false, t.dirs.uploads("docs").resolve("a.txt").toFile().exists())

        t.embedder.hold(EmbedderStatus.Loading)
        assertEquals("Search model is still loading. Try again in a moment.", call("search_docs", mapOf("query" to "x")).text())

        val failing = t.embedder.hold()
        failing.completeExceptionally(RuntimeException("network down"))
        assertEquals("Failed to download embedding model: network down", call("search_docs", mapOf("query" to "x")).text())
        // next call retries
        val calls = t.embedder.warmUpCalls
        t.embedder.gate = null
        assertEquals("""{"error":"Namespace is empty. Call index_page(url) first."}""", call("search_docs", mapOf("query" to "x")).text())
        assertTrue(t.embedder.warmUpCalls > calls)
    }
}
