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

    @Test fun `div-based sidebars, asides and buttons are dropped`() {
        val html = """
            <html><body class="g-body has-sidebar">
              <div class="g-sidebar flex flex-col"><ul class="g-sidebar-item-list">
                <li><a href="/welcome">Welcome</a></li><li><a href="/changelog">Changelog</a></li>
              </ul></div>
              <div class="_sidebarTreeWrapper_34w54_46"><a href="/x">Tree link</a></div>
              <div id="toc"><a href="#a">On this page</a></div>
              <div class="breadcrumbs">Home / API</div>
              <aside>Related pages</aside>
              <div role="navigation">Role nav</div>
              <button>Copy Page</button>
              <div class="content"><h1>Delete Race</h1><p>Deletes a race.</p></div>
            </body></html>
        """
        val md = HtmlToMarkdown.convert(html, "https://docs.example.com/delete-race")
        assertTrue(md.contains("# Delete Race"))
        assertTrue(md.contains("Deletes a race."))
        for (gone in listOf("Welcome", "Changelog", "Tree link", "On this page", "Home / API", "Related pages", "Role nav", "Copy Page")) {
            assertFalse(md.contains(gone), gone)
        }
        // links are still extracted from the full page for crawling
        assertTrue("https://docs.example.com/welcome" in Links.fromHtml(html, "https://docs.example.com/delete-race"))
    }

    @Test fun `element ids are not appended to headings`() {
        val md = HtmlToMarkdown.convert("<html><body><div id='root'><h2 id='install'>Install</h2><p>Run it.</p></div></body></html>", "https://d.com/")
        assertTrue(md.contains("## Install"), md)
        assertFalse(md.contains("{#"), md)
    }

    @Test fun `wrapper named like a sidebar that holds the content is kept`() {
        val html = """<html><body><div class="layout-with-sidebar"><article><h1>Guide</h1><p>Body text.</p></article></div></body></html>"""
        val md = HtmlToMarkdown.convert(html, "https://docs.example.com/")
        assertTrue(md.contains("Body text."))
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
