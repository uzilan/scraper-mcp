package scraper.core.parse

import org.jsoup.Jsoup
import java.net.URI

/** Link extraction (page-indexing: Link extraction). */
object Links {
    private val MD_LINK = Regex("""\[[^\]]*\]\((https?://[^)]+)\)""")

    /** Same-host (and port) http(s) links, fragment stripped, deduplicated in order. */
    fun fromHtml(html: String, baseUrl: String): List<String> {
        val base = runCatching { URI(baseUrl) }.getOrNull() ?: return emptyList()
        val doc = Jsoup.parse(html, baseUrl)
        doc.select("footer, header").remove()
        val out = LinkedHashSet<String>()
        for (a in doc.select("a[href]")) {
            val abs = stripFragment(a.absUrl("href")).ifEmpty { continue }
            val u = runCatching { URI(abs) }.getOrNull() ?: continue
            if (u.scheme != "http" && u.scheme != "https") continue
            if (!u.host.equals(base.host, ignoreCase = true) || effectivePort(u) != effectivePort(base)) continue
            out += abs
        }
        return out.toList()
    }

    /** Markdown links to any domain; these are leaves (not followed). */
    fun fromMarkdown(text: String): List<String> =
        MD_LINK.findAll(text).map { stripFragment(it.groupValues[1]) }.filter { it.isNotEmpty() }.distinct().toList()

    fun stripFragment(url: String): String = url.substringBefore('#')

    private fun effectivePort(u: URI): Int = when {
        u.port != -1 -> u.port
        u.scheme == "https" -> 443
        else -> 80
    }
}
