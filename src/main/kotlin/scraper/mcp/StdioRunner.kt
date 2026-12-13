package scraper.mcp

import io.github.oshai.kotlinlogging.KotlinLogging
import io.modelcontextprotocol.kotlin.sdk.server.StdioServerTransport
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.io.asSink
import kotlinx.io.asSource
import kotlinx.io.buffered
import scraper.core.Session
import java.io.InputStream
import java.io.PrintStream

private val log = KotlinLogging.logger {}

/** Runs the MCP server over stdio until stdin closes (mcp-server: Server identity and transport, Shutdown). */
suspend fun runStdio(session: Session, protocolOut: PrintStream, input: InputStream = System.`in`) {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val server = McpServer(session).build()
    val transport = StdioServerTransport(input.asSource().buffered(), protocolOut.asSink().buffered())
    val closed = CompletableDeferred<Unit>()
    server.onClose { closed.complete(Unit) }
    val serverSession = server.createSession(transport)
    serverSession.onClose { closed.complete(Unit) }
    scope.launch {
        try {
            session.embedder.warmUp().await()
            log.info { "embedding model ready" }
        } catch (e: Exception) {
            log.warn { "model warm-up failed: ${e.message}" }
        }
    }
    try {
        closed.await()
    } finally {
        scope.cancel()
        session.close()
    }
}
