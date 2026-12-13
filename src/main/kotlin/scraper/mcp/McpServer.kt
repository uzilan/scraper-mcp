package scraper.mcp

import io.github.oshai.kotlinlogging.KotlinLogging
import io.modelcontextprotocol.kotlin.sdk.server.ClientConnection
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.server.ServerOptions
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequest
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.LoggingLevel
import io.modelcontextprotocol.kotlin.sdk.types.LoggingMessageNotification
import io.modelcontextprotocol.kotlin.sdk.types.LoggingMessageNotificationParams
import io.modelcontextprotocol.kotlin.sdk.types.ProgressNotification
import io.modelcontextprotocol.kotlin.sdk.types.ProgressNotificationParams
import io.modelcontextprotocol.kotlin.sdk.types.ProgressToken
import io.modelcontextprotocol.kotlin.sdk.types.ServerCapabilities
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import io.modelcontextprotocol.kotlin.sdk.types.ToolSchema
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.KSerializer
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import scraper.BuildInfo
import scraper.core.Messages
import scraper.core.Result
import scraper.core.Session
import scraper.core.embed.EmbedderStatus
import scraper.core.render.RenderMode
import scraper.core.embed.ModelUnavailableException
import scraper.core.files.DocumentInfo
import scraper.core.index.IndexedPage
import scraper.core.search.SearchResponse
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

private val log = KotlinLogging.logger {}

/** MCP tool registration: thin wrappers over core (mcp-server spec). */
class McpServer(
    private val session: Session,
    private val warmUpTimeout: Duration = 20.seconds,
) {
    private val json = Json { encodeDefaults = true }

    private class BadArgument(message: String) : RuntimeException(message)

    private sealed interface Param {
        val name: String
        data class Str(override val name: String, val required: Boolean = true) : Param
        data class IntP(override val name: String, val default: Int) : Param
        data class Bool(override val name: String, val default: Boolean) : Param
        data class Choice(override val name: String, val values: List<String>) : Param
    }

    private fun schema(vararg params: Param) = ToolSchema(
        properties = buildJsonObject {
            for (p in params) putJsonObject(p.name) {
                when (p) {
                    is Param.Str -> put("type", "string")
                    is Param.IntP -> { put("type", "integer"); put("default", p.default) }
                    is Param.Bool -> { put("type", "boolean"); put("default", p.default) }
                    is Param.Choice -> {
                        put("type", "string")
                        put("enum", kotlinx.serialization.json.JsonArray(p.values.map { JsonPrimitive(it) }))
                    }
                }
            }
        },
        required = params.filter { it is Param.Str && it.required }.map { it.name },
    )

    /** Sends notifications/progress for one call if the client asked for them (mcp-server: Progress notifications). Best-effort. */
    class Progress(private val conn: ClientConnection, private val token: ProgressToken?) {
        private var last = 0.0
        /** Value of the last notification; later counts are offset by it so progress never decreases. */
        private var base = 0.0

        suspend fun send(progress: Double, total: Double?, message: String) {
            val t = token ?: return
            last = maxOf(progress, last)
            try {
                conn.notification(ProgressNotification(ProgressNotificationParams(t, last, total, message)))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log.debug { "progress notification failed: ${e.message}" }
            }
        }

        /** A waiting tick (seconds waited); later [step]s continue after it. */
        suspend fun tick(message: String) { send(last + 1, null, message); base = last }

        /** Step [n] of the tool's own work (1-based), optionally of [total]. */
        suspend fun step(n: Int, message: String, total: Int? = null) = send(base + n, total?.let { base + it }, message)
    }

    private class Args(private val obj: JsonObject?, val progress: Progress) {
        fun str(name: String): String = opt(name) ?: throw BadArgument("Missing required argument: $name")
        fun opt(name: String): String? = (obj?.get(name) as? JsonPrimitive)?.contentOrNull
        fun int(name: String, default: Int): Int = (obj?.get(name) as? JsonPrimitive)?.let {
            it.intOrNull ?: it.contentOrNull?.toDoubleOrNull()?.toInt()
        } ?: default
        /** Optional render mode; null means the session default. Invalid values raise UserError. */
        fun render(): RenderMode? = opt("render")?.let { RenderMode.parseOrThrow(it) }

        fun bool(name: String, default: Boolean): Boolean =
            (obj?.get(name) as? JsonPrimitive)?.let { it.booleanOrNull ?: it.contentOrNull?.toBooleanStrictOrNull() } ?: default
    }

    private fun text(s: String) = CallToolResult(content = listOf(TextContent(s)))

    private fun <T> jsonResult(serializer: KSerializer<T>, value: T): CallToolResult {
        val el = json.encodeToJsonElement(serializer, value)
        return CallToolResult(content = listOf(TextContent(el.toString())), structuredContent = el as? JsonObject)
    }

    private fun errorDict(message: String) = buildJsonObject { put("error", message) }.let {
        CallToolResult(content = listOf(TextContent(it.toString())), structuredContent = it)
    }

    private fun stringResult(r: Result<String>) = text(
        when (r) {
            is Result.Ok -> r.value
            is Result.Err -> r.message
        },
    )

    /** Waits for the model warm-up (mcp-server: Embedding tools wait for the model). Returns a message if the tool must return without doing work. */
    private suspend fun modelNotReady(progress: Progress): String? {
        val d = session.embedder.warmUp()
        val deadline = System.nanoTime() + warmUpTimeout.inWholeNanoseconds
        return try {
            while (true) {
                val remaining = (deadline - System.nanoTime()) / 1_000_000
                if (remaining <= 0) break
                if (withTimeoutOrNull(minOf(1_000L, remaining)) { d.await() } != null) return null
                if (System.nanoTime() < deadline) progress.tick(waitingMessage())
            }
            when (val s = session.embedder.status.value) {
                is EmbedderStatus.Downloading -> {
                    val pct = if (s.total > 0) (s.bytes * 100 / s.total).toInt() else 0
                    val mb = if (s.total > 0) s.total / 1_000_000 else 0
                    Messages.modelDownloading(pct, mb)
                }
                else -> Messages.MODEL_LOADING
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Messages.modelDownloadFailed((e as? ModelUnavailableException)?.reason ?: e.message)
        }
    }

    private fun waitingMessage(): String = when (val s = session.embedder.status.value) {
        is EmbedderStatus.Downloading ->
            "Downloading search model… ${if (s.total > 0) s.bytes * 100 / s.total else 0}%"
        else -> "Loading search model…"
    }

    private fun Server.tool(
        name: String,
        vararg params: Param,
        embeds: Boolean = false,
        handler: suspend ClientConnection.(Args) -> CallToolResult,
    ) {
        addTool(name = name, description = DESCRIPTIONS.getValue(name), inputSchema = schema(*params)) { req: CallToolRequest ->
            try {
                val progress = Progress(this, req.meta?.progressToken)
                if (embeds) modelNotReady(progress)?.let { return@addTool text(it) }
                handler(Args(req.arguments, progress))
            } catch (e: CancellationException) {
                throw e
            } catch (e: ModelUnavailableException) {
                text(Messages.modelDownloadFailed(e.reason))
            } catch (e: scraper.core.UserError) {
                text(e.message ?: "")
            } catch (e: BadArgument) {
                CallToolResult(content = listOf(TextContent(e.message ?: "")), isError = true)
            } catch (e: Exception) {
                log.error(e) { "tool $name failed" }
                CallToolResult(content = listOf(TextContent(e.message ?: e.javaClass.simpleName)), isError = true)
            }
        }
    }

    fun build(): Server {
        val server = Server(
            Implementation(name = "scraper", version = BuildInfo.VERSION),
            ServerOptions(
                capabilities = ServerCapabilities(
                    tools = ServerCapabilities.Tools(listChanged = false),
                    logging = ServerCapabilities.Logging,
                ),
            ),
        )
        val ns = session.namespaces
        val idx = session.indexer
        val docs = session.documents
        server.apply {
            tool("create_namespace", Param.Str("name")) { stringResult(ns.create(it.str("name"))) }
            tool("use_namespace", Param.Str("name")) { stringResult(ns.use(it.str("name"))) }
            tool("delete_namespace", Param.Str("name")) { stringResult(ns.delete(it.str("name"))) }
            tool("list_namespaces") { jsonResult(ListSerializer(String.serializer()), ns.list()) }
            tool("current_namespace") { text(ns.current()) }
            tool("index_page", Param.Str("url"), RENDER, embeds = true) { a ->
                val mode = a.render() ?: session.defaultRender
                stringResult(idx.indexPage(a.str("url"), mode))
            }
            tool("index_tree", Param.Str("url"), Param.IntP("max_depth", 2), Param.Bool("force", false), RENDER, embeds = true) { a ->
                val mode = a.render() ?: session.defaultRender
                var n = 0
                val r = idx.indexTree(a.str("url"), a.int("max_depth", 2), a.bool("force", false), mode) { line ->
                    sendLoggingMessage(
                        LoggingMessageNotification(LoggingMessageNotificationParams(LoggingLevel.Info, JsonPrimitive(line), "index_tree")),
                    )
                    n++
                    a.progress.step(n, "$n · $line")
                }
                stringResult(r)
            }
            tool("discover_links", Param.Str("url"), Param.IntP("max_depth", 2), RENDER) { a ->
                val mode = a.render() ?: session.defaultRender
                var n = 0
                val links = idx.discoverLinks(a.str("url"), a.int("max_depth", 2), mode) { url -> n++; a.progress.step(n, url) }
                jsonResult(ListSerializer(String.serializer()), links)
            }
            tool("list_indexed_pages") { jsonResult(ListSerializer(IndexedPage.serializer()), idx.listIndexedPages()) }
            tool("clear_index") { stringResult(idx.clearIndex()) }
            tool("upload_document", Param.Str("filename"), Param.Str("content_b64"), embeds = true) { a ->
                stringResult(docs.uploadBase64(a.str("filename"), a.str("content_b64")))
            }
            tool("list_documents") { jsonResult(ListSerializer(DocumentInfo.serializer()), docs.list()) }
            tool("delete_document", Param.Str("filename")) { stringResult(docs.delete(it.str("filename"))) }
            tool("search_docs", Param.Str("query"), Param.IntP("n_results", 5), embeds = true) { a ->
                when (val r = session.search.searchDocs(a.str("query"), a.int("n_results", 5))) {
                    is Result.Ok -> jsonResult(SearchResponse.serializer(), r.value)
                    is Result.Err -> errorDict(r.message)
                }
            }
            tool("reindex_documents", Param.Str("filename", required = false), embeds = true) { a ->
                var total = 0
                var n = 0
                val result = docs.reindex(a.opt("filename"), onStart = { total = it }) { line ->
                    n++
                    a.progress.step(n, when (line) { is Result.Ok -> line.value; is Result.Err -> line.message }, total)
                }
                when (val r = result) {
                    is Result.Ok -> text(r.value.text)
                    is Result.Err -> text(r.message)
                }
            }
        }
        return server
    }

    companion object {
        private val RENDER = Param.Choice("render", RenderMode.entries.map { it.id })
        val DESCRIPTIONS = linkedMapOf(
            "create_namespace" to "Create a new namespace and switch to it immediately.",
            "use_namespace" to "Set the active namespace for this session.",
            "delete_namespace" to "Delete a namespace and all its indexed data.",
            "list_namespaces" to "List all existing namespaces.",
            "current_namespace" to "Return the active namespace name, or a message if none is set.",
            "index_page" to "Fetch a documentation page and add it to the current namespace index. Set render to auto or always for pages built with JavaScript.",
            "index_tree" to "Fetch a documentation site and recursively index all pages on the same domain. Set render to auto or always for sites built with JavaScript.",
            "discover_links" to "Discover all pages reachable from a URL within max_depth hops on the same domain. Set render to auto or always for sites built with JavaScript.",
            "list_indexed_pages" to "List all pages currently in the active namespace index.",
            "clear_index" to "Delete all documents from the active namespace index.",
            "upload_document" to "Upload a document to the current namespace and index it for search. content_b64 must be base64-encoded file content.",
            "list_documents" to "List uploaded documents in the current namespace.",
            "delete_document" to "Delete an uploaded document from the current namespace and remove it from the index.",
            "reindex_documents" to "Re-index uploaded documents in the current namespace from their stored files. Pass filename to re-index one document; omit it to re-index all. Use after clear_index.",
            "search_docs" to "Search the active namespace. Returns relevant chunks with source URLs and a deduplicated references list.",
        )
    }
}
