package scraper.core.fetch

import io.github.oshai.kotlinlogging.KotlinLogging
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.readRawBytes
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.delay
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import scraper.BuildInfo
import java.net.URI
import java.nio.charset.Charset
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.cancellation.CancellationException

private val log = KotlinLogging.logger {}

class FetchedPage(val url: String, val contentType: String, val bodyBytes: ByteArray, val bodyText: String)

sealed interface FetchResult {
    data class Ok(val page: FetchedPage) : FetchResult
    data object Blocked : FetchResult
    data object Failed : FetchResult
}

/** HTTP fetching with robots.txt checks, per-origin rate limiting and manual redirects (fetching: HTTP fetch, robots.txt applies to every request). */
class Fetcher(
    private val client: HttpClient = defaultClient(),
    val rateLimiter: RateLimiter = RateLimiter(),
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private class CachedRobots(val rules: RobotsRules, val expiresAt: Long)

    private val robotsCache = ConcurrentHashMap<String, CachedRobots>()

    suspend fun fetch(url: String): FetchResult {
        var current = url
        var hops = 0
        while (true) {
            val uri = parse(current) ?: return FetchResult.Failed
            if (!isAllowed(uri)) return FetchResult.Blocked
            val resp = rawGet(current) ?: return FetchResult.Failed
            val status = resp.status.value
            if (status in 300..399) {
                val location = resp.headers[HttpHeaders.Location] ?: return FetchResult.Failed
                if (++hops > MAX_REDIRECTS) return FetchResult.Failed
                current = runCatching { uri.resolve(location.trim()).toString() }.getOrNull() ?: return FetchResult.Failed
                continue
            }
            if (status !in 200..299) return FetchResult.Failed
            return try {
                FetchResult.Ok(toPage(current, resp))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log.debug(e) { "reading body of $current failed" }
                FetchResult.Failed
            }
        }
    }

    /** True if robots.txt allows fetching [url]. Fetches robots.txt if needed. */
    suspend fun isAllowed(url: String): Boolean = parse(url)?.let { isAllowed(it) } ?: false

    private suspend fun isAllowed(uri: URI): Boolean {
        val pathAndQuery = (uri.rawPath?.ifEmpty { "/" } ?: "/") + (uri.rawQuery?.let { "?$it" } ?: "")
        if (pathAndQuery == "/robots.txt") return true
        return robotsFor(originOf(uri)).isAllowed(pathAndQuery)
    }

    private suspend fun robotsFor(origin: String): RobotsRules {
        val now = clock()
        robotsCache[origin]?.takeIf { it.expiresAt > now }?.let { return it.rules }
        val (rules, ttl) = loadRobots(origin)
        robotsCache[origin] = CachedRobots(rules, clock() + ttl)
        rateLimiter.setCrawlDelay(origin, rules.crawlDelaySeconds)
        return rules
    }

    private suspend fun loadRobots(origin: String): Pair<RobotsRules, Long> {
        var current = "$origin/robots.txt"
        repeat(MAX_ROBOTS_REDIRECTS + 1) {
            val resp = rawGet(current) ?: return RobotsRules.DISALLOW_ALL to FAILURE_TTL_MS
            val status = resp.status.value
            when {
                status in 300..399 -> {
                    val loc = resp.headers[HttpHeaders.Location] ?: return RobotsRules.ALLOW_ALL to ROBOTS_TTL_MS
                    current = URI(current).resolve(loc.trim()).toString()
                }
                status in 200..299 -> {
                    val bytes = try { resp.readRawBytes() } catch (e: CancellationException) { throw e } catch (_: Exception) {
                        return RobotsRules.DISALLOW_ALL to FAILURE_TTL_MS
                    }
                    val text = String(bytes, 0, minOf(bytes.size, Robots.MAX_BYTES), Charsets.UTF_8)
                    return Robots.parse(text) to ROBOTS_TTL_MS
                }
                status in 400..499 -> return RobotsRules.ALLOW_ALL to ROBOTS_TTL_MS
                else -> return RobotsRules.DISALLOW_ALL to FAILURE_TTL_MS
            }
        }
        return RobotsRules.ALLOW_ALL to ROBOTS_TTL_MS
    }

    /** One rate-limited GET; retries once on 429/503 with Retry-After. Null on network error. */
    private suspend fun rawGet(url: String, retried: Boolean = false): HttpResponse? {
        val uri = parse(url) ?: return null
        rateLimiter.acquire(originOf(uri))
        val resp = try {
            client.get(url) { header(HttpHeaders.UserAgent, USER_AGENT) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.debug { "GET $url failed: ${e.message}" }
            return null
        }
        if (!retried && (resp.status == HttpStatusCode.TooManyRequests || resp.status == HttpStatusCode.ServiceUnavailable)) {
            val wait = resp.headers[HttpHeaders.RetryAfter]?.let { parseRetryAfter(it) } ?: return resp
            delay(wait.coerceIn(0, MAX_RETRY_AFTER_MS))
            return rawGet(url, retried = true)
        }
        return resp
    }

    private fun parseRetryAfter(v: String): Long? {
        v.trim().toLongOrNull()?.let { return it * 1000 }
        return runCatching {
            ZonedDateTime.parse(v.trim(), DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli() - clock()
        }.getOrNull()
    }

    private suspend fun toPage(url: String, resp: HttpResponse): FetchedPage {
        val bytes = resp.readRawBytes()
        val ct = resp.headers[HttpHeaders.ContentType] ?: ""
        val charset = Regex("charset=\"?([^;\"]+)", RegexOption.IGNORE_CASE).find(ct)?.groupValues?.get(1)
            ?.let { runCatching { Charset.forName(it.trim()) }.getOrNull() } ?: Charsets.UTF_8
        return FetchedPage(url, ct, bytes, String(bytes, charset))
    }

    fun close() = client.close()

    companion object {
        const val MAX_REDIRECTS = 10
        const val MAX_ROBOTS_REDIRECTS = 5
        const val ROBOTS_TTL_MS = 24 * 3600 * 1000L
        const val FAILURE_TTL_MS = 5 * 60 * 1000L
        const val MAX_RETRY_AFTER_MS = 60_000L
        val USER_AGENT = "scraper-mcp/${BuildInfo.VERSION} (+robots.txt-aware documentation indexer)"

        fun defaultClient() = HttpClient(CIO) {
            followRedirects = false
            expectSuccess = false
            install(HttpTimeout) { requestTimeoutMillis = 15_000 }
        }

        fun parse(url: String): URI? = runCatching { URI(url) }.getOrNull()
            ?.takeIf { (it.scheme == "http" || it.scheme == "https") && !it.host.isNullOrEmpty() }

        fun originOf(uri: URI): String = "${uri.scheme}://${uri.host}" + (if (uri.port != -1) ":${uri.port}" else "")
    }
}

/** Content-type predicates (fetching: Content-type classification). */
object ContentTypes {
    private val json = Json { ignoreUnknownKeys = true }

    /** The OpenAPI spec in [page] (JSON, or YAML by content type / `.yaml` / `.yml` path), or null (fetching: Content-type classification). */
    fun parseSpec(page: FetchedPage): JsonObject? {
        val ct = page.contentType.lowercase()
        val path = runCatching { URI(page.url).path }.getOrNull()?.lowercase().orEmpty()
        val el = when {
            "json" in ct -> runCatching { json.parseToJsonElement(page.bodyText) }.getOrNull()
            "yaml" in ct || path.endsWith(".yaml") || path.endsWith(".yml") ->
                runCatching { scraper.core.openapi.OpenApi.yamlToJson(page.bodyText) }.getOrNull()
            else -> null
        }
        return (el as? JsonObject)?.takeIf { isOpenapiSpec(it) }
    }

    fun isOpenapi(page: FetchedPage): Boolean = parseSpec(page) != null

    fun isOpenapiSpec(obj: JsonObject) = "paths" in obj && ("openapi" in obj || "swagger" in obj)

    fun isPlainText(page: FetchedPage) = page.contentType.lowercase().let { "text/plain" in it || "text/markdown" in it }

    fun isHtml(page: FetchedPage) = page.contentType.isBlank() || page.contentType.contains("text/html", ignoreCase = true)
}
