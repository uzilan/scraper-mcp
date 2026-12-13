package scraper.core.render

import io.github.oshai.kotlinlogging.KotlinLogging
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocketSession
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import scraper.core.fetch.Fetcher
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.coroutines.cancellation.CancellationException

private val log = KotlinLogging.logger {}

/** Renders pages in headless Chrome over the DevTools Protocol (fetching: Rendering a page, Browser process). */
class ChromeRenderer(
    private val locator: BrowserLocator,
    private val fetcher: Fetcher,
    private val statusFlow: MutableStateFlow<RendererStatus> = MutableStateFlow(RendererStatus.Idle),
    private val maxRenderMs: Long = 15_000,
    private val idleMs: Long = 500,
) : Renderer {
    override val status: StateFlow<RendererStatus> = statusFlow

    private class Browser(val process: Process, val profile: Path, val http: HttpClient, val cdp: Cdp) {
        val alive get() = process.isAlive && !cdp.closed
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutex = Mutex()
    @Volatile private var browser: Browser? = null

    override suspend fun render(url: String): RenderResult = mutex.withLock {
        val b = try {
            ensureBrowser()
        } catch (e: BrowserUnavailableException) {
            statusFlow.value = RendererStatus.Failed(e.reason)
            return@withLock RenderResult.Unavailable(e.reason)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.warn(e) { "could not start browser" }
            val reason = "could not start browser: ${e.message ?: e.javaClass.simpleName}"
            statusFlow.value = RendererStatus.Failed(reason)
            return@withLock RenderResult.Unavailable(reason)
        }
        try {
            RenderResult.Html(renderIn(b, url))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.warn(e) { "render of $url failed" }
            if (!b.alive) shutdown()
            RenderResult.Failed(e.message ?: e.javaClass.simpleName)
        }
    }

    private suspend fun ensureBrowser(): Browser {
        browser?.takeIf { it.alive }?.let { return it }
        shutdown()
        val exe = locator.locate()
        statusFlow.value = RendererStatus.Starting
        val profile = withContext(Dispatchers.IO) { Files.createTempDirectory("scraper-chrome-") }
        val process = withContext(Dispatchers.IO) {
            ProcessBuilder(
                exe.toString(), "--headless", "--remote-debugging-port=0", "--remote-debugging-address=127.0.0.1",
                "--user-data-dir=$profile", "--no-first-run", "--no-default-browser-check", "--disable-extensions",
                "--disable-sync", "--disable-background-networking", "--disable-gpu", "--mute-audio", "about:blank",
            ).redirectOutput(ProcessBuilder.Redirect.DISCARD).start()
        }
        try {
            val wsUrl = readDevToolsUrl(process)
            val http = HttpClient(CIO) { install(WebSockets) { maxFrameSize = Long.MAX_VALUE } }
            val ws = http.webSocketSession(wsUrl)
            val b = Browser(process, profile, http, Cdp(ws, scope))
            browser = b
            statusFlow.value = RendererStatus.Ready
            return b
        } catch (e: Exception) {
            process.destroyForcibly()
            profile.toFile().deleteRecursively()
            throw e
        }
    }

    /** Reads `DevTools listening on ws://…` from stderr, then keeps draining it. */
    private suspend fun readDevToolsUrl(process: Process): String {
        val found = CompletableDeferred<String>()
        val regex = Regex("DevTools listening on (ws://\\S+)")
        scope.launch {
            process.errorStream.bufferedReader().useLines { lines ->
                for (line in lines) {
                    if (!found.isCompleted) regex.find(line)?.let { found.complete(it.groupValues[1]) }
                }
            }
            found.completeExceptionally(IllegalStateException("browser exited before DevTools was ready"))
        }
        return withTimeout(20_000) { found.await() }
    }

    private suspend fun renderIn(b: Browser, url: String): String {
        val cdp = b.cdp
        val targetId = cdp.call("Target.createTarget", buildJsonObject { put("url", "about:blank") })["targetId"]!!.jsonPrimitive.content
        val sid = cdp.call("Target.attachToTarget", buildJsonObject { put("targetId", targetId); put("flatten", true) })["sessionId"]!!.jsonPrimitive.content
        val events = cdp.events(sid)
        var nav: kotlinx.coroutines.Deferred<JsonObject>? = null
        try {
            cdp.call("Fetch.enable", buildJsonObject {
                put("patterns", buildJsonArray { add(buildJsonObject { put("urlPattern", "*"); put("requestStage", "Request") }) })
            }, sid)
            cdp.call("Network.enable", sessionId = sid)
            cdp.call("Page.enable", sessionId = sid)
            val start = System.currentTimeMillis()
            // Page.navigate only answers once the (intercepted) document request is released,
            // so it runs concurrently with the event loop below.
            nav = scope.async { cdp.call("Page.navigate", buildJsonObject { put("url", url) }, sid, maxRenderMs) }

            val inflight = HashSet<String>()
            var loaded = false
            var lastActivity = System.currentTimeMillis()
            while (true) {
                val now = System.currentTimeMillis()
                if (now - start >= maxRenderMs) break
                val n = nav
                if (n.isCompleted) {
                    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
                    val navResult = n.getCompletionExceptionOrNull()?.let { throw it } ?: n.getCompleted()
                    (navResult["errorText"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotEmpty() }
                        ?.let { throw CdpException("navigation failed: $it") }
                }
                if (loaded && inflight.isEmpty() && now - lastActivity >= idleMs) break
                val ev = withTimeoutOrNull(50) { events.receive() } ?: continue
                when (ev.method) {
                    "Fetch.requestPaused" -> handlePaused(cdp, sid, ev.params, url)
                    "Network.requestWillBeSent" -> { ev.params.str("requestId")?.let(inflight::add); lastActivity = System.currentTimeMillis() }
                    "Network.loadingFinished", "Network.loadingFailed" -> { ev.params.str("requestId")?.let(inflight::remove); lastActivity = System.currentTimeMillis() }
                    "Page.loadEventFired" -> { loaded = true; lastActivity = System.currentTimeMillis() }
                }
            }
            val r = cdp.call("Runtime.evaluate", buildJsonObject {
                put("expression", "document.documentElement.outerHTML")
                put("returnByValue", true)
            }, sid)
            return r["result"]?.jsonObject?.get("value")?.jsonPrimitive?.content
                ?: throw CdpException("could not read the rendered page")
        } finally {
            nav?.cancel()
            cdp.release(sid)
            withContext(NonCancellable) {
                runCatching { cdp.call("Target.closeTarget", buildJsonObject { put("targetId", targetId) }, timeoutMs = 5_000) }
            }
        }
    }

    private fun handlePaused(cdp: Cdp, sid: String, p: JsonObject, pageUrl: String) {
        val requestId = p.str("requestId") ?: return
        val reqUrl = p["request"]?.jsonObject?.str("url") ?: ""
        val type = p.str("resourceType") ?: "Other"
        scope.launch {
            val allow = when (InterceptRules.classify(type, reqUrl, pageUrl)) {
                Intercept.CONTINUE -> true
                Intercept.BLOCK -> false
                Intercept.CHECK_ROBOTS -> runCatching { fetcher.isAllowed(reqUrl) }.getOrDefault(false)
            }
            runCatching {
                if (allow) cdp.call("Fetch.continueRequest", buildJsonObject { put("requestId", requestId) }, sid, 5_000)
                else cdp.call("Fetch.failRequest", buildJsonObject { put("requestId", requestId); put("errorReason", "BlockedByClient") }, sid, 5_000)
            }
        }
    }

    private fun JsonObject.str(k: String): String? = (this[k] as? JsonPrimitive)?.contentOrNull

    private fun shutdown() {
        val b = browser ?: return
        browser = null
        runCatching { b.cdp.cancel() }
        runCatching { b.http.close() }
        runCatching {
            b.process.destroy()
            if (!b.process.waitFor(3, TimeUnit.SECONDS)) b.process.destroyForcibly()
        }
        runCatching { b.profile.toFile().deleteRecursively() }
    }

    override fun close() {
        shutdown()
        scope.cancel()
    }

}
