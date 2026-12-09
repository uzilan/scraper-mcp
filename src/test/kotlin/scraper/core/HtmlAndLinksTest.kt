package scraper.core

import scraper.core.parse.HtmlToMarkdown
import scraper.core.parse.Links
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class HtmlAndLinksTest {
    private val page = """
        <html><body>
          <header>HEADER TEXT</header><nav>NAV TEXT</nav>
          <h1>Title</h1><h2>Section</h2>
          <p>See <a href="/guide">the guide</a>.</p>
          <pre><code>val x = 1</code></pre>
          <script>alert(1)</script><style>p{}</style>
          <footer>FOOTER TEXT <a href="/footer-link">f</a></footer>
        </body></html>
    """.trimIndent()

    @Test fun `markdown keeps structure and drops chrome`() {
        val md = HtmlToMarkdown.convert(page, "https://docs.example.com/x")
        assertTrue(md.contains("# Title"))
        assertTrue(md.contains("## Section"))
        assertTrue(md.contains("[the guide](https://docs.example.com/guide)"))
        assertTrue(md.contains("val x = 1"))
        assertTrue(md.contains("```") || md.contains("    val x"))
        for (gone in listOf("HEADER TEXT", "NAV TEXT", "FOOTER TEXT", "alert", "p{}")) assertFalse(md.contains(gone), gone)
    }

    @Test fun `html links same host fragment stripped deduped`() {
        val html = """
            <a href="/a#x">a</a><a href="/a">a2</a><a href="https://other.com/b">o</a>
            <a href="https://docs.example.com:8443/c">port</a><a href="mailto:x@y.z">m</a>
            <a href="b">rel</a><footer><a href="/f">f</a></footer>
        """
        assertEquals(
            listOf("https://docs.example.com/a", "https://docs.example.com/dir/b"),
            Links.fromHtml(html, "https://docs.example.com/dir/page"),
        )
    }

    @Test fun `markdown links any domain`() {
        val md = "- [A](https://a.com/x#frag)\n- [B](http://b.org/y)\n- [rel](/z)\n- [A again](https://a.com/x)"
        assertEquals(listOf("https://a.com/x", "http://b.org/y"), Links.fromMarkdown(md))
    }
}
