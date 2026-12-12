package scraper.core.render

import io.ktor.client.plugins.websocket.DefaultClientWebSocketSession
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/** A Chrome DevTools Protocol event, scoped to a target session. */
data class CdpEvent(val method: String, val params: JsonObject)

class CdpException(message: String) : RuntimeException(message)

/** Minimal CDP client over one browser WebSocket (flattened target sessions). */
class Cdp(private val ws: DefaultClientWebSocketSession, scope: CoroutineScope) {
    private val nextId = AtomicInteger(1)
    private val pending = ConcurrentHashMap<Int, CompletableDeferred<JsonObject>>()
    private val sessions = ConcurrentHashMap<String, Channel<CdpEvent>>()
    private val json = Json { ignoreUnknownKeys = true }
    @Volatile var closed = false
        private set

    private val reader: Job = scope.launch {
        try {
            for (frame in ws.incoming) {
                if (frame !is Frame.Text) continue
                val msg = json.parseToJsonElement(frame.readText()).jsonObject
                val id = msg["id"]?.jsonPrimitive?.int
                if (id != null) {
                    val d = pending.remove(id) ?: continue
                    val err = msg["error"]?.jsonObject
                    if (err != null) d.completeExceptionally(CdpException(err["message"]?.jsonPrimitive?.content ?: err.toString()))
                    else d.complete(msg["result"]?.jsonObject ?: JsonObject(emptyMap()))
                } else {
                    val sid = msg["sessionId"]?.jsonPrimitive?.content ?: continue
                    val method = msg["method"]?.jsonPrimitive?.content ?: continue
                    sessions[sid]?.trySend(CdpEvent(method, msg["params"]?.jsonObject ?: JsonObject(emptyMap())))
                }
            }
        } finally {
            closed = true
            pending.values.forEach { it.completeExceptionally(CdpException("browser connection closed")) }
            sessions.values.forEach { it.close() }
        }
    }

    suspend fun call(method: String, params: JsonObject = JsonObject(emptyMap()), sessionId: String? = null, timeoutMs: Long = 15_000): JsonObject {
        if (closed) throw CdpException("browser connection closed")
        val id = nextId.getAndIncrement()
        val d = CompletableDeferred<JsonObject>()
        pending[id] = d
        val msg = buildJsonObject {
            put("id", id)
            put("method", method)
            put("params", params)
            sessionId?.let { put("sessionId", it) }
        }
        ws.send(Frame.Text(msg.toString()))
        return try {
            // A timeout must not look like coroutine cancellation to callers.
            withTimeoutOrNull(timeoutMs) { d.await() } ?: throw CdpException("$method timed out after $timeoutMs ms")
        } finally {
            pending.remove(id)
        }
    }

    /** Events for [sessionId]; register before enabling domains on that session. */
    fun events(sessionId: String): Channel<CdpEvent> =
        Channel<CdpEvent>(Channel.UNLIMITED).also { sessions[sessionId] = it }

    fun release(sessionId: String) { sessions.remove(sessionId)?.close() }

    fun cancel() { reader.cancel() }
}
