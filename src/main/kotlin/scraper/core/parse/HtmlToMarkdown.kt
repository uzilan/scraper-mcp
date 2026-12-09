package scraper.core.parse

import com.vladsch.flexmark.html2md.converter.FlexmarkHtmlConverter
import com.vladsch.flexmark.util.data.MutableDataSet
import org.jsoup.Jsoup

/** HTML cleanup → Markdown (§4.3). */
object HtmlToMarkdown {
    private val converter: FlexmarkHtmlConverter = FlexmarkHtmlConverter.builder(
        MutableDataSet().apply {
            set(FlexmarkHtmlConverter.SETEXT_HEADINGS, false)
            set(FlexmarkHtmlConverter.OUTPUT_UNKNOWN_TAGS, false)
            set(FlexmarkHtmlConverter.EXTRACT_AUTO_LINKS, true)
        },
    ).build()

    fun convert(html: String, baseUrl: String): String {
        val doc = Jsoup.parse(html, baseUrl)
        doc.select("nav, footer, script, style, header").remove()
        // Make links absolute so the Markdown keeps usable URLs.
        doc.select("a[href]").forEach { it.attr("href", it.absUrl("href").ifEmpty { it.attr("href") }) }
        return converter.convert(doc.body().outerHtml()).trim()
    }
}
