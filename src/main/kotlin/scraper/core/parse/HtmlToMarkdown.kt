package scraper.core.parse

import com.vladsch.flexmark.html2md.converter.FlexmarkHtmlConverter
import com.vladsch.flexmark.util.data.MutableDataSet
import org.jsoup.Jsoup
import org.jsoup.nodes.Element

/** HTML cleanup → Markdown (page-indexing: HTML cleanup, Layout chrome removal, Markdown conversion). */
object HtmlToMarkdown {
    private val converter: FlexmarkHtmlConverter = FlexmarkHtmlConverter.builder(
        MutableDataSet().apply {
            set(FlexmarkHtmlConverter.SETEXT_HEADINGS, false)
            set(FlexmarkHtmlConverter.OUTPUT_UNKNOWN_TAGS, false)
            // Fenced code: indented code blocks would lose their indentation when the chunker trims paragraphs.
            set(FlexmarkHtmlConverter.SKIP_FENCED_CODE, false)
            set(FlexmarkHtmlConverter.EXTRACT_AUTO_LINKS, true)
            // Element ids would otherwise be appended to headings as `{#id}`.
            set(FlexmarkHtmlConverter.OUTPUT_ATTRIBUTES_ID, false)
        },
    ).build()

    /** Elements that are never page content. */
    private const val CHROME_SELECTOR =
        "nav, footer, script, style, header, aside, noscript, template, button, " +
            "[role=navigation], [role=banner], [role=contentinfo], [role=complementary], [role=search]"

    /** Class/id words (split on `-`, `_`, `:`, `/`) that mark navigation chrome; prefixes match too. */
    private val CHROME_WORD_PREFIXES = listOf("sidebar", "sidenav", "breadcrumb", "navbar")
    private val CHROME_WORDS = setOf("toc")
    private val WORD_SPLIT = Regex("[-_:/]+")

    /**
     * True for elements whose class or id names them as navigation chrome (e.g. a doc site's
     * sidebar built from plain divs). Elements that contain the main content are never chrome,
     * so wrappers like `<body class="has-sidebar">` are kept.
     */
    private fun isChrome(el: Element): Boolean {
        if (el.tagName() in setOf("html", "body", "main", "article")) return false
        val words = (el.classNames() + el.id()).flatMap { it.lowercase().split(WORD_SPLIT) }
        val named = words.any { w -> w in CHROME_WORDS || CHROME_WORD_PREFIXES.any { w.startsWith(it) } }
        return named && el.selectFirst("main, article, [role=main], h1") == null
    }

    /** Parses [html] and removes page chrome (page-indexing: HTML cleanup, Layout chrome removal). */
    fun clean(html: String, baseUrl: String): org.jsoup.nodes.Document {
        val doc = Jsoup.parse(html, baseUrl)
        doc.select(CHROME_SELECTOR).remove()
        doc.body().select("[class], [id]").filter(::isChrome).forEach { it.remove() }
        return doc
    }

    /** True if the page's visible text, after chrome removal, has fewer than 200 non-whitespace chars (fetching: JavaScript rendering mode). */
    fun isThin(html: String, baseUrl: String): Boolean =
        clean(html, baseUrl).body().text().count { !it.isWhitespace() } < THIN_CHARS

    const val THIN_CHARS = 200

    fun convert(html: String, baseUrl: String): String {
        val doc = clean(html, baseUrl)
        // Make links absolute so the Markdown keeps usable URLs.
        doc.select("a[href]").forEach { it.attr("href", it.absUrl("href").ifEmpty { it.attr("href") }) }
        // flexmark fences <pre> and <pre><code class="language-x">, but indents a plain <pre><code>.
        doc.select("pre > code").filter { c -> c.classNames().none { it.startsWith("language-") || it.startsWith("lang-") } }
            .forEach { it.unwrap() }
        return converter.convert(doc.body().outerHtml()).trim()
    }
}
