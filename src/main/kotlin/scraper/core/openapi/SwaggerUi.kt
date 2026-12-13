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

/** API viewer discovery: Redoc, RapiDoc, Scalar, Stoplight Elements and Swagger UI (openapi-indexing: API viewer discovery, Swagger UI resolution). */
object SwaggerUi {
    private val INDEX_HTML = Regex("/swagger/index\\.html$")
    private val INITIALIZER_URL = Regex("""url:\s*["']([^"']+)["']""")
    private val INDEX_JS = Regex("""JSON\.parse\('(.+?)'\)""")
    private val REDOC_INIT = Regex("""Redoc\.init\(\s*["']([^"']+)["']""")

    /** All spec URLs referenced by API viewers on the page, deduplicated in order. */
    suspend fun specUrls(fetcher: Fetcher, html: String, pageUrl: String): List<String> {
        val out = LinkedHashSet<String>()
        out += viewerSpecUrls(html, pageUrl)
        for (link in findLinks(html, pageUrl)) out += resolveSpecUrls(fetcher, link)
        return out.toList()
    }

    /** Spec URLs declared by Redoc, RapiDoc, Scalar and Stoplight Elements (no requests). */
    fun viewerSpecUrls(html: String, pageUrl: String): List<String> {
        val doc = Jsoup.parse(html, pageUrl)
        val base = runCatching { URI(pageUrl) }.getOrNull() ?: return emptyList()
        fun abs(v: String) = runCatching { base.resolve(v.trim()).toString() }.getOrNull()
        val out = mutableListOf<String>()
        doc.select("redoc[spec-url]").forEach { abs(it.attr("spec-url"))?.let(out::add) }
        doc.select("script").forEach { s -> REDOC_INIT.findAll(s.data()).forEach { m -> abs(m.groupValues[1])?.let(out::add) } }
        doc.select("rapi-doc[spec-url]").forEach { abs(it.attr("spec-url"))?.let(out::add) }
        doc.select("script#api-reference[data-url]").forEach { abs(it.attr("data-url"))?.let(out::add) }
        doc.select("elements-api[apidescriptionurl]").forEach { abs(it.attr("apidescriptionurl"))?.let(out::add) }
        return out.filter { it.startsWith("http://") || it.startsWith("https://") }.distinct()
    }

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

    /** Well-known spec paths probed at the start of index_tree (openapi-indexing: Well-known spec paths). */
    val WELL_KNOWN_PATHS = listOf("/openapi.json", "/openapi.yaml", "/swagger.json", "/v3/api-docs", "/swagger/v1/swagger.json")
}
