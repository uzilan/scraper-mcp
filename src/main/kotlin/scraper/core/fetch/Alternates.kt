package scraper.core.fetch

import org.jsoup.Jsoup
import scraper.core.parse.Links
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Finds machine-readable Markdown versions of HTML pages via `<link rel=alternate>` and `llms.txt` (fetching: Markdown alternate lookup, llms.txt caching). */
class Alternates(
    private val fetcher: Fetcher,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private class Entry(val map: Map<String, String>, val expiresAt: Long)

    private val cache = ConcurrentHashMap<String, Entry>()
    private val locks = ConcurrentHashMap<String, Mutex>()

    /** The alternate's URL for a page fetched from [requestedUrl] (final URL [page].url), or null. */
    suspend fun find(page: FetchedPage, requestedUrl: String = page.url): String? {
        val uri = Fetcher.parse(page.url) ?: return null
        val origin = Fetcher.originOf(uri)
        fromLinkTag(page, origin)?.let { return it }
        val map = llms(origin)
        return map[normalize(page.url)] ?: map[normalize(requestedUrl)]
    }

    private fun fromLinkTag(page: FetchedPage, origin: String): String? =
        Jsoup.parse(page.bodyText, page.url).select("head link[rel][href][type]")
            .firstOrNull { el ->
                el.attr("rel").split(' ').any { it.equals("alternate", ignoreCase = true) } &&
                    el.attr("type").lowercase().startsWith("text/markdown")
            }
            ?.absUrl("href")
            ?.takeIf { href -> Fetcher.parse(href)?.let { Fetcher.originOf(it) } == origin }

    private suspend fun llms(origin: String): Map<String, String> {
        cache[origin]?.takeIf { it.expiresAt > clock() }?.let { return it.map }
        return locks.computeIfAbsent(origin) { Mutex() }.withLock {
            cache[origin]?.takeIf { it.expiresAt > clock() }?.let { return@withLock it.map }
            val (map, ttl) = when (val r = fetcher.fetch("$origin/llms.txt")) {
                is FetchResult.Ok ->
                    if (ContentTypes.isPlainText(r.page)) parse(r.page.bodyText.take(MAX_CHARS), origin) to TTL_MS
                    else emptyMap<String, String>() to TTL_MS
                FetchResult.Blocked -> emptyMap<String, String>() to TTL_MS
                FetchResult.Failed -> emptyMap<String, String>() to FAILURE_TTL_MS
            }
            cache[origin] = Entry(map, clock() + ttl)
            map
        }
    }

    companion object {
        const val TTL_MS = 24 * 3600 * 1000L
        const val FAILURE_TTL_MS = 5 * 60 * 1000L
        const val MAX_CHARS = 2 * 1024 * 1024

        fun normalize(url: String): String = Links.stripFragment(url).trimEnd('/')

        /** Page URL (normalized, `.md` removed) → Markdown URL, for same-origin `.md` links. */
        fun parse(text: String, origin: String): Map<String, String> =
            Links.fromMarkdown(text)
                .filter { u -> Fetcher.parse(u)?.let { Fetcher.originOf(it) } == origin && u.substringBefore('?').endsWith(".md") }
                .associateBy { normalize(it.substringBefore('?').removeSuffix(".md")) }
    }
}
