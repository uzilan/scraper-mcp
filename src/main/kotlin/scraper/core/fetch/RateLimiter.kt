package scraper.core.fetch

import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentHashMap

/**
 * Per-origin minimum interval between request starts (fetching: Rate limiting).
 * [clock] is injectable so tests can run on virtual time.
 */
class RateLimiter(
    intervalMs: Long = DEFAULT_INTERVAL_MS,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    val intervalMs: Long = intervalMs.coerceAtLeast(MIN_INTERVAL_MS)

    private class Slot {
        val mutex = Mutex()
        var last: Long? = null
        @Volatile var crawlDelayMs: Long = 0
    }

    private val slots = ConcurrentHashMap<String, Slot>()
    private fun slot(origin: String) = slots.computeIfAbsent(origin) { Slot() }

    fun setCrawlDelay(origin: String, seconds: Double?) {
        val ms = ((seconds ?: 0.0) * 1000).toLong().coerceIn(0, MAX_CRAWL_DELAY_MS)
        slot(origin).crawlDelayMs = ms
    }

    fun effectiveInterval(origin: String): Long = maxOf(intervalMs, slot(origin).crawlDelayMs)

    /** Suspends until a request to [origin] may start, then records the start. */
    suspend fun acquire(origin: String) {
        val s = slot(origin)
        s.mutex.withLock {
            s.last?.let { last ->
                val wait = last + effectiveInterval(origin) - clock()
                if (wait > 0) delay(wait)
            }
            s.last = clock()
        }
    }

    companion object {
        const val DEFAULT_INTERVAL_MS = 1000L
        const val MIN_INTERVAL_MS = 100L
        const val MAX_CRAWL_DELAY_MS = 30_000L

        fun fromEnv(cli: Long?): RateLimiter {
            val v = cli ?: System.getenv("SCRAPER_REQUEST_INTERVAL_MS")?.toLongOrNull() ?: DEFAULT_INTERVAL_MS
            return RateLimiter(v)
        }
    }
}
