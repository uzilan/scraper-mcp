package scraper.core.embed

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.launch
import kotlin.coroutines.cancellation.CancellationException

private val log = KotlinLogging.logger {}

/**
 * Shared, at-most-once-at-a-time warm-up. A failed attempt is forgotten so the next caller retries.
 */
class WarmUp(private val scope: CoroutineScope, private val work: suspend () -> Unit) {
    private var current: Deferred<Unit>? = null

    @Synchronized
    fun start(): Deferred<Unit> {
        current?.let { d ->
            if (!d.isCompleted || !d.isCancelledOrFailed()) return d
        }
        val d = CompletableDeferred<Unit>()
        current = d
        scope.launch {
            try {
                work()
                d.complete(Unit)
            } catch (e: CancellationException) {
                d.cancel(e)
                throw e
            } catch (e: Throwable) {
                log.warn(e) { "embedding model warm-up failed" }
                d.completeExceptionally(e)
            }
        }
        return d
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private fun Deferred<Unit>.isCancelledOrFailed(): Boolean = isCancelled || getCompletionExceptionOrNull() != null
}
