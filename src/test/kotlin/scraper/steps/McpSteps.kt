package scraper.steps

import io.cucumber.java.After
import io.cucumber.java.en.Given
import io.cucumber.java.en.Then
import io.cucumber.java.en.When
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.utils.io.ByteChannel
import io.ktor.utils.io.writeFully
import io.modelcontextprotocol.kotlin.sdk.client.Client
import io.modelcontextprotocol.kotlin.sdk.client.StdioClientTransport
import io.modelcontextprotocol.kotlin.sdk.server.StdioServerTransport
import io.modelcontextprotocol.kotlin.sdk.shared.RequestOptions
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequest
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequestParams
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.LoggingMessageNotification
import io.modelcontextprotocol.kotlin.sdk.types.Method
import io.modelcontextprotocol.kotlin.sdk.types.ProgressNotification
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import io.modelcontextprotocol.kotlin.sdk.types.Tool
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.io.asSink
import kotlinx.io.asSource
import kotlinx.io.buffered
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import scraper.core.Session
import scraper.core.embed.EmbedderStatus
import scraper.core.embed.OnnxMiniLmEmbedder
import scraper.mcp.McpServer
import scraper.mcp.runStdio
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.io.PrintStream
import java.nio.file.Files
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.io.path.createDirectories
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import io.modelcontextprotocol.kotlin.sdk.types.Progress as SdkProgress

/** Steps for features/mcp-server.feature, using an in-memory client unless a real process is needed. */
class McpSteps(private val w: World) {
    private var client: Client? = null
    private val closers = mutableListOf<() -> Unit>()
    private val logs = CopyOnWriteArrayList<LoggingMessageNotification>()
    private val rawProgress = CopyOnWriteArrayList<ProgressNotification>()
    private var result: CallToolResult? = null
    private var progress: List<SdkProgress> = emptyList()
    private var tools: List<Tool> = emptyList()

    @After(order = 20_000)
    fun closeClient() = closers.reversed().forEach { runCatching { it() } }

    private val c get() = client ?: error("no MCP client connected")

    @Given("an MCP client connected to the server")
    fun connect() = runBlocking {
        val c2s = PipedOutputStream(); val serverIn = PipedInputStream(c2s, 1 shl 20)
        val s2c = PipedOutputStream(); val clientIn = PipedInputStream(s2c, 1 shl 20)
        val server = McpServer(w.t.session, 3.seconds).build()
        val serverJob = async { server.createSession(StdioServerTransport(serverIn.asSource().buffered(), s2c.asSink().buffered())) }
        val cl = Client(Implementation("cucumber", "1"))
        cl.setNotificationHandler<LoggingMessageNotification>(Method.Defined.NotificationsMessage) { logs += it; CompletableDeferred(Unit) }
        cl.connect(StdioClientTransport(clientIn.asSource().buffered(), c2s.asSink().buffered()))
        serverJob.await()
        client = cl
        closers += { runBlocking { cl.close(); server.close() } }
    }

    private fun call(name: String, args: Map<String, Any?> = emptyMap()) = runBlocking { c.callTool(name, args) }.also { result = it }

    private fun CallToolResult.text() = (content.single() as TextContent).text

    private fun callWithProgress(name: String, args: Map<String, Any?>) = runBlocking { progressCall(name, args) }

    private suspend fun progressCall(name: String, args: Map<String, Any?>): CallToolResult {
        val seen = CopyOnWriteArrayList<SdkProgress>()
        val req = CallToolRequest(CallToolRequestParams(name, JsonObject(args.mapValues { (_, v) ->
            when (v) { is Number -> JsonPrimitive(v); is Boolean -> JsonPrimitive(v); else -> JsonPrimitive(v.toString()) }
        })))
        val r = c.callTool(req, RequestOptions(onProgress = { seen += it }))
        delay(200)
        progress = seen.toList()
        result = r
        return r
    }

    // ---------- calls ----------

    @When("the client lists tools")
    fun listTools() = runBlocking { tools = c.listTools().tools }

    @Given("the client called {string} with name {string}")
    @Suppress("unused") fun calledWithName(tool: String, name: String) { call(tool, mapOf("name" to name)) }

    @When("the client calls {string} with name {string}")
    fun callWithName(tool: String, name: String) { call(tool, mapOf("name" to name)) }

    @When("the client calls {string} without arguments")
    fun callNoArgs(tool: String) { call(tool) }

    private var elapsedMs = 0L

    @When("the client calls {string}")
    fun callPlain(tool: String) {
        val start = System.nanoTime()
        call(tool)
        elapsedMs = (System.nanoTime() - start) / 1_000_000
    }

    @When("the client calls {string} with url {string}")
    fun callWithUrl(tool: String, url: String) { call(tool, mapOf("url" to url)); runBlocking { delay(200) } }

    @When("the client calls {string} with url {string} without a progress token")
    fun callNoToken(tool: String, url: String) {
        // A client-wide handler sees every progress notification (it replaces per-request onProgress routing,
        // so it is only installed here).
        c.setNotificationHandler<ProgressNotification>(Method.Defined.NotificationsProgress) { rawProgress += it; CompletableDeferred(Unit) }
        call(tool, mapOf("url" to url)); runBlocking { delay(200) }
    }

    @When("the client calls {string} with url {string} and a progress token")
    fun callToken(tool: String, url: String) { callWithProgress(tool, mapOf("url" to url)) }

    @When("the client calls {string} with a progress token")
    fun callTokenNoArgs(tool: String) { callWithProgress(tool, emptyMap()) }

    @When("the client uploads {string} with content_b64 {string}")
    fun uploadB64(name: String, b64: String) { call("upload_document", mapOf("filename" to name, "content_b64" to b64)) }

    @Given("the client uploaded {int} documents")
    fun uploadMany(n: Int) = (1..n).forEach {
        call("upload_document", mapOf("filename" to "d$it.md", "content_b64" to Base64.getEncoder().encodeToString("doc $it".toByteArray())))
    }

    @When("the client searches for {string}")
    fun search(q: String) { call("search_docs", mapOf("query" to q)) }

    @When("the client searches for {string} again")
    fun searchAgain(q: String) {
        warmUpsBefore = w.t.embedder.warmUpCalls
        w.t.embedder.gate = null
        search(q)
    }

    @When("the client searches for {string} and the model becomes ready {int} ms later")
    fun searchThenReady(q: String, ms: Int) = runBlocking {
        val pending = async { c.callTool("search_docs", mapOf("query" to q)) }
        delay(ms.toLong())
        gate!!.complete(Unit)
        result = pending.await()
    }

    @When("the client calls {string} with url {string} and a progress token, and the model becomes ready after {double} s")
    fun callTokenThenReady(tool: String, url: String, s: Double) = runBlocking {
        val job = async { progressCall(tool, mapOf("url" to url, "max_depth" to 0)) }
        delay((s * 1000).toLong())
        gate!!.complete(Unit)
        job.await(); Unit
    }

    // ---------- model state ----------

    private var gate: CompletableDeferred<Unit>? = null
    private var warmUpsBefore = 0

    @Given("the search model is downloading")
    fun downloading() { gate = w.t.embedder.hold(EmbedderStatus.Downloading(45_000_000, 90_000_000)) }

    @Given("the search model is loading")
    fun loading() { gate = w.t.embedder.hold(EmbedderStatus.Loading) }

    @Given("the search model download failed with {string}")
    fun downloadFailed(reason: String) { w.t.embedder.hold().completeExceptionally(RuntimeException(reason)) }

    // ---------- assertions ----------

    @Then("it sees exactly the tools {string}")
    fun seesTools(csv: String) = assertEquals(csv.split(", ").toSet(), tools.map { it.name }.toSet())

    @Then("every tool has a description")
    fun descriptions() = assertTrue(tools.all { !it.description.isNullOrBlank() })

    @Then("the call is an error")
    fun isError() = assertEquals(true, result!!.isError)

    @Then("the call is not an error")
    fun notError() = assertTrue(result!!.isError != true)

    @Then("the tool result is {string}")
    fun toolResult(expected: String) = assertEquals(expected, result!!.text())

    @Then("the search ran and reports the namespace is empty")
    fun searchRan() = assertEquals("""{"error":"Namespace is empty. Call index_page(url) first."}""", result!!.text())

    @Then("the {string} parameter of {string} has enum {string}")
    fun paramEnum(param: String, tool: String, csv: String) {
        val prop = tools.single { it.name == tool }.inputSchema.properties!![param]!!.jsonObject
        assertEquals(csv.split(", "), prop["enum"]!!.jsonArray.map { it.jsonPrimitive.content })
    }

    @Then("it answers within {int} second(s)")
    fun answersWithin(s: Int) = assertTrue(elapsedMs < s * 1000, "took $elapsedMs ms")

    @Then("a new warm-up attempt was started")
    fun newAttempt() = assertTrue(w.t.embedder.warmUpCalls > warmUpsBefore)

    @Then("no progress notifications were received")
    fun noProgress() = assertEquals(emptyList(), rawProgress.toList())

    @Then("progress messages include {string}")
    fun progressIncludes(m: String) = assertTrue(progress.any { it.message == m }, progress.map { it.message }.toString())

    @Then("the last progress message is {string}")
    fun lastProgress(pattern: String) {
        val regex = Regex(Regex.escape(pattern).replace("{n}", "\\E\\d+\\Q"))
        assertTrue(regex.matches(progress.last().message.orEmpty()), progress.last().message)
    }

    @Then("progress values strictly increase")
    fun increasing() = assertTrue(progress.zipWithNext().all { (a, b) -> b.progress > a.progress }, progress.map { it.progress }.toString())

    @Then("the progress messages are {string}")
    fun progressAre(csv: String) = assertEquals(csv.split(", "), progress.map { it.message })

    @Then("{int} progress notifications were received, each with total {int}")
    fun progressWithTotal(n: Int, total: Int) {
        assertEquals(n, progress.size)
        assertTrue(progress.all { it.total == total.toDouble() }, progress.toString())
    }

    @Then("{int} logging notifications were received from logger {string}")
    fun loggingCount(n: Int, logger: String) {
        assertEquals(n, logs.size, logs.map { it.params.data }.toString())
        assertTrue(logs.all { it.params.logger == logger })
    }

    @Given("page {string} links on to {string}")
    fun linksOn(url: String, next: String) = w.routes.html(url, scraper.html("""<p>Deep page text.</p><a href="$next">next</a>"""))

    // ---------- real process: clean stdout ----------

    private val stdoutLines = CopyOnWriteArrayList<String>()

    @When("the real {string} process runs with a model that fails to load and a search is called")
    fun realProcess(@Suppress("UNUSED_PARAMETER") name: String) {
        val models = w.dataDir.resolve("fake-model").createDirectories()
        models.resolve(OnnxMiniLmEmbedder.MODEL_FILE).writeText("not a model")
        models.resolve(OnnxMiniLmEmbedder.TOKENIZER_FILE).writeText("not a tokenizer")
        val data = w.dataDir.resolve("mcp-data")
        val pb = ProcessBuilder(Processes.jvm("scraper.MainKt", "mcp", "--data-dir", data.toString()))
        pb.environment()["SCRAPER_MODEL_DIR"] = models.toString()
        val p = pb.start()
        val reader = thread { p.inputStream.bufferedReader().forEachLine { stdoutLines += it } }
        thread { p.errorStream.bufferedReader().readText() }
        val stdin = p.outputStream.bufferedWriter()
        fun send(json: String) { stdin.write(json); stdin.newLine(); stdin.flush() }
        send("""{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-06-18","capabilities":{},"clientInfo":{"name":"t","version":"1"}}}""")
        send("""{"jsonrpc":"2.0","method":"notifications/initialized"}""")
        send("""{"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"create_namespace","arguments":{"name":"docs"}}}""")
        send("""{"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"search_docs","arguments":{"query":"x"}}}""")
        val deadline = System.currentTimeMillis() + 60_000
        while (stdoutLines.none { "\"id\":3" in it } && System.currentTimeMillis() < deadline) Thread.sleep(100)
        stdin.close()
        if (!p.waitFor(30, TimeUnit.SECONDS)) p.destroyForcibly()
        reader.join(5000)
        assertTrue(stdoutLines.any { "\"id\":3" in it && "Failed to download embedding model" in it }, stdoutLines.toString())
    }

    @Then("the warning {string} is in the log file")
    fun warningInLog(text: String) {
        val log = w.dataDir.resolve("mcp-data/logs/scraper.log")
        assertTrue(Files.exists(log) && text in log.readText(), if (Files.exists(log)) log.readText() else "no log file")
    }

    @Then("every line the process wrote to stdout is a JSON-RPC message")
    fun cleanStdout() {
        assertTrue(stdoutLines.isNotEmpty())
        stdoutLines.forEach { line ->
            val obj = runCatching { Json.parseToJsonElement(line).jsonObject }.getOrNull()
            assertTrue(obj?.get("jsonrpc")?.jsonPrimitive?.content == "2.0", "not JSON-RPC: <$line>")
        }
    }

    // ---------- shutdown ----------

    private val modelDir by lazy { w.dataDir.resolve("models") }
    private var c2s: PipedOutputStream? = null
    private var serverDone: CompletableDeferred<Unit>? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Given("an MCP server whose model download is in progress")
    fun downloadInProgress() = runBlocking {
        val stalling = {
            HttpClient(MockEngine {
                val body = ByteChannel()
                scope.launch { body.writeFully(ByteArray(64 * 1024)); body.flush() } // some bytes, then nothing
                respond(body, HttpStatusCode.OK, headersOf("Content-Length", "90000000"))
            })
        }
        val embedder = OnnxMiniLmEmbedder(modelDir, stalling, "https://models.test")
        val session = Session(w.t.dirs, w.t.store, embedder, w.t.fetcher)
        c2s = PipedOutputStream()
        val serverIn = PipedInputStream(c2s, 1 shl 16)
        val sink = PipedInputStream(1 shl 16).let { PrintStream(PipedOutputStream(it), true) }
        val done = CompletableDeferred<Unit>()
        scope.launch { runStdio(session, sink, serverIn); done.complete(Unit) }
        serverDone = done
        withTimeout(10_000) { while (!Files.exists(modelDir) || modelDir.listDirectoryEntries().none { it.toString().endsWith(".part") }) delay(50) }
    }

    @When("the client disconnects")
    fun disconnect() = c2s!!.close()

    @Then("the server shuts down")
    fun serverStops() = runBlocking { withTimeout(10_000) { serverDone!!.await() } }

    @Then("no partial model file is left in the model directory")
    fun noPartial() = runBlocking {
        withTimeout(5_000) { while (Files.exists(modelDir) && modelDir.listDirectoryEntries().isNotEmpty()) delay(50) }
        assertFalse(Files.exists(modelDir) && modelDir.listDirectoryEntries().isNotEmpty())
    }
}
