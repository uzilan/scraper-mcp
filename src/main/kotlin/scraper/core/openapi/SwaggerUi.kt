package scraper.core.openapi

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.jsoup.Jsoup
import scraper.core.fetch.FetchResult
import scraper.core.fetch.Fetcher
import scraper.core.parse.Links
import java.net.URI

/** Swagger UI discovery (§4.6.3). */
object SwaggerUi {
    private val INDEX_HTML = Regex("/swagger/index\\.html$")
    private val INITIALIZER_URL = Regex("""url:\s*["']([^"']+)["']""")
    private val INDEX_JS = Regex("""JSON\.parse\('(.+?)'\)""")

    fun findLinks(html: String, baseUrl: String): List<String> =
        Jsoup.parse(html, baseUrl).select("a[href]")
            .map { Links.stripFragment(it.absUrl("href")) }
            .filter { it.isNotEmpty() && INDEX_HTML.containsMatchIn(it) }
            .distinct()

    /** Resolves the spec URLs referenced by a Swagger UI index.html link. */
    suspend fun resolveSpecUrls(fetcher: Fetcher, link: String): List<String> {
        val uri = runCatching { URI(link) }.getOrNull() ?: return emptyList()
        val base = link.substringBeforeLast('/')
        val apiBase = Fetcher.originOf(uri)
        val apiBaseUri = URI("$apiBase/")
        (fetcher.fetch("$base/swagger-initializer.js") as? FetchResult.Ok)?.let { ok ->
            INITIALIZER_URL.find(ok.page.bodyText)?.groupValues?.get(1)?.let { m ->
                if (!m.contains("petstore")) return listOf(apiBaseUri.resolve(m).toString())
            }
        }
        val js = (fetcher.fetch("$base/index.js") as? FetchResult.Ok)?.page?.bodyText ?: return emptyList()
        val raw = INDEX_JS.find(js)?.groupValues?.get(1) ?: return emptyList()
        val cfg = runCatching { Json.parseToJsonElement(raw) }.getOrNull() as? JsonObject ?: return emptyList()
        return (cfg["urls"] as? JsonArray).orEmpty().mapNotNull { u ->
            ((u as? JsonObject)?.get("url") as? JsonPrimitive)?.content?.let { apiBaseUri.resolve(it).toString() }
        }
    }
}
