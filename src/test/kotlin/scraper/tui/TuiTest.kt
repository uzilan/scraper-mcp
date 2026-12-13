package scraper.tui

import com.googlecode.lanterna.TerminalPosition
import com.googlecode.lanterna.TerminalSize
import com.googlecode.lanterna.input.MouseAction
import com.googlecode.lanterna.input.MouseActionType
import com.googlecode.lanterna.input.KeyType
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.io.TempDir
import scraper.Route
import scraper.TestSession
import scraper.html
import java.nio.file.Path
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TuiTest {
    @TempDir lateinit var dir: Path

    private fun withNs(): TestSession = TestSession(dir.resolve("data")).withNamespace("docs")

    @Test fun `create namespace from empty state`() = TuiHarness(dir).use { h ->
        val screen = h.waitForText("No namespaces yet")
        val sidebar = screen.lines().map { it.take(32).trim() }
        assertTrue(sidebar.joinToString(" ").contains("No namespaces yet"), screen)
        assertTrue(sidebar.none { it.endsWith("…") }, screen)
        h.waitForText("ns: no namespace")
        h.focus { nsPane }
        h.ch('n')
        h.waitForText("New namespace")
        h.type("my-docs"); h.enter()
        h.waitForText("ns: my-docs")
        h.waitForText("● my-docs")
    }

    @Test fun `invalid name is blocked with exact message`() = TuiHarness(dir).use { h ->
        h.focus { nsPane }
        h.ch('n')
        h.type("x"); h.enter()
        h.waitForText("Invalid name 'x'. Use 3-63 chars, alphanumeric + hyphens/underscores only.")
        assertEquals(emptyList(), h.t.session.namespaces.list())
    }

    @Test fun `switch and delete namespace`() {
        val t = TestSession(dir.resolve("data"))
        t.session.namespaces.create("alpha"); t.session.namespaces.create("beta")
        t.session.namespace = null
        TuiHarness(dir, t = t).use { h ->
            h.waitForText("alpha")
            h.focus { nsPane }
            h.enter()
            h.waitForText("ns: alpha")
            h.ch('d')
            h.waitForText("Delete namespace \"alpha\"? This removes all indexed data and uploaded files.")
            h.enter() // No has default focus
            h.idle(300)
            assertEquals(listOf("alpha", "beta"), t.session.namespaces.list())
            h.ch('d')
            h.waitForText("Delete namespace \"alpha\"?")
            h.key(KeyType.ArrowRight); h.enter()
            h.waitFor { !it.contains("alpha") }
            assertEquals(listOf("beta"), t.session.namespaces.list())
            h.waitForText("ns: no namespace")
        }
    }

    @Test fun `tools needing a namespace show the hint`() = TuiHarness(dir).use { h ->
        h.waitForText("Select a namespace (sidebar, enter) to use Search.")
        h.type("hello"); h.enter()
        h.waitForText("Select a namespace")
        assertTrue(h.gui { history.all.isEmpty() })
    }

    @Test fun `search, index page, index tree and discover`() {
        val t = withNs()
        t.routes.html("https://d.com/", html("<h1>Home</h1><p>refund overview</p><a href='/a'>a</a><a href='/x'>x</a>"))
        t.routes.html("https://d.com/a", html("<p>Refunds are issued via POST refunds</p>"))
        TuiHarness(dir, t = t).use { h ->
            h.selectToolAndSubmit(2, "https://d.com/a")
            h.waitForText("Indexed 1 chunks from https://d.com/a")
            h.waitForText("✓ done")

            h.selectToolAndSubmit(1, "refunds issued")
            h.waitForText("1 results")
            h.waitForText("#1 ")
            h.waitForText("References:")
            assertTrue(h.text().contains("█"))

            h.selectToolAndSubmit(3, "https://d.com/")
            h.waitForText("Indexed 1 pages (1 skipped, 1 failed, 0 blocked by robots.txt)")
            h.waitForText("[failed] https://d.com/x")
            h.waitForText("Indexed Pages (2)")

            h.selectToolAndSubmit(4, "https://d.com/")
            h.waitForText("3 links")
        }
    }

    @Test fun `js selector value is passed to the indexing tools`() {
        val t = withNs()
        t.routes.html("https://d.com/app", "<html><body><div id='root'></div></body></html>")
        t.renderer.pages = mapOf("https://d.com/app" to html("<h1>Rendered app</h1><p>" + "words ".repeat(60) + "</p>"))
        TuiHarness(dir, t = t).use { h ->
            h.selectToolAndSubmit(2, "https://d.com/app")
            h.waitForText("No content extracted from https://d.com/app")
            h.gui { jsBox.selectedIndex = 1 } // auto
            h.selectToolAndSubmit(2, "https://d.com/app")
            h.waitForText("Indexed 1 chunks from https://d.com/app (rendered)")
            h.ch('4', alt = true)
            h.waitForText(" JS ")
            assertEquals(listOf("https://d.com/app"), t.renderer.calls.toList())
        }
    }

    @Test fun `escape cancels a running index tree`() {
        val t = withNs()
        val links = (1..30).joinToString("") { "<a href='/p$it'>p$it</a>" }
        t.routes.html("https://d.com/", html("<p>root</p>$links"))
        (1..30).forEach { t.routes["https://d.com/p$it"] = Route(body = html("<p>page $it</p>"), delayMs = 300) }
        TuiHarness(dir, t = t).use { h ->
            h.selectToolAndSubmit(3, "https://d.com/")
            h.waitForText("[indexed] https://d.com/")
            h.esc()
            h.waitForText("⊘ cancelled")
            assertFalse(h.gui { isOperationRunning })
        }
    }

    @Test fun `upload dialog with pasted path and unsupported file`() {
        val t = withNs()
        val md = dir.resolve("my notes.md").also { it.writeText("# Notes\n\nSome text") }
        val exe = dir.resolve("tool.exe").also { it.writeText("x") }
        TuiHarness(dir, t = t).use { h ->
            h.focus { docPane }
            h.ch('u')
            h.waitForText("Upload documents")
            h.type(md.toString().replace(" ", "\\ ")); h.key(KeyType.Enter)
            h.type("'$exe'")
            h.key(KeyType.Tab); h.key(KeyType.Tab); h.idle() // Browse… → Upload
            h.enter()
            h.waitForText("✓ Indexed 1 chunks from my notes.md")
            h.waitForText("Unsupported file type: .exe")
            h.esc()
            h.waitForText("my notes.md")
            h.waitForText("Documents (1)")
        }
    }

    @Test fun `clear then re-index all and one`() {
        val t = withNs()
        runBlocking {
            t.session.documents.upload("a.md", "alpha".toByteArray())
            t.session.documents.upload("b.txt", "beta".toByteArray())
        }
        TuiHarness(dir, t = t).use { h ->
            h.waitForText("Documents (2)")
            h.focus { pagesTree }
            h.ch('C')
            h.waitForText("Clear all indexed content in \"docs\"? Uploaded files stay on disk; press R in Documents to re-index them.")
            h.key(KeyType.ArrowRight); h.enter()
            h.waitForText("2 not indexed")
            h.focus { docPane }
            h.ch('r')
            h.waitForText("1/1 re-indexed")
            h.waitForText("1 not indexed")
            h.ch('R')
            h.waitForText("Re-index all 2 documents in \"docs\"?")
            h.key(KeyType.ArrowRight); h.enter()
            h.waitForText("2/2 re-indexed")
            h.waitFor { !it.contains("not indexed") }
        }
    }

    @Test fun `pages tree grouping, API tag and filter`() {
        val t = withNs()
        t.routes.html("https://d.com/guides/intro", html("<p>intro</p>"))
        t.routes.html("https://d.com/", html("<p>home</p>"))
        t.routes.json("https://api.d.com:8443/openapi.json", """{"openapi":"3.0.0","info":{"title":"T"},"paths":{"/x":{"get":{}}}}""")
        runBlocking {
            for (u in listOf("https://d.com/guides/intro", "https://d.com/", "https://api.d.com:8443/openapi.json")) t.session.indexer.indexPage(u)
            t.session.documents.upload("n.md", "note".toByteArray())
        }
        TuiHarness(dir, t = t).use { h ->
            h.waitForText("Indexed Pages (4)")
            val labels = h.gui { pagesTree.visibleLabels() }
            assertEquals(listOf("api.d.com:8443", "d.com", "Uploaded files"), labels)
            h.focus { pagesTree }
            h.key(KeyType.ArrowRight) // expand api host
            h.waitForText("openapi.json")
            h.waitForText("API")
            h.ch('f')
            h.type("intro"); h.enter()
            h.waitFor { h.gui { pagesTree.visibleLabels() } == listOf("d.com", "  guides/", "    intro") }
        }
    }

    @Test fun `viewer shows chunks and openapi operations`() {
        val t = withNs()
        val long = (1..60).joinToString("\n\n") { "Paragraph $it with words words words words words words words words." }
        t.routes.text("https://d.com/long.md", long, "text/markdown")
        t.routes.json("https://d.com/openapi.json", """{"openapi":"3.0.0","info":{"title":"T"},"paths":{"/b":{"get":{}},"/a":{"post":{},"get":{}}}}""")
        runBlocking { t.session.indexer.indexPage("https://d.com/long.md"); t.session.indexer.indexPage("https://d.com/openapi.json") }
        TuiHarness(dir, t = t).use { h ->
            h.gui { openViewer("https://d.com/long.md") }
            h.waitForText("Paragraph 1 with")
            h.waitForText("chunks · indexed")
            h.ch('G')
            h.waitForText("Paragraph 60 with")
            h.esc()
            h.gui { openViewer("https://d.com/openapi.json") }
            h.waitForText("Operations (3)")
            val screen = h.waitForText("API: T")
            val rows = screen.lines()
            val a1 = rows.indexOfFirst { it.contains("GET    /a") }
            val a2 = rows.indexOfFirst { it.contains("POST   /a") }
            val b = rows.indexOfFirst { it.contains("GET    /b") }
            assertTrue(a1 in 0 until a2 && a2 < b, screen)
            h.key(KeyType.ArrowDown)
            h.waitForText("POST /a")
            h.esc()
        }
    }

    @Test fun `dragging dividers resizes sidebar and panes`() {
        val t = TestSession(dir.resolve("data"))
        listOf("alpha", "beta", "gamma").forEach { t.session.namespaces.create(it) }
        TuiHarness(dir, t = t).use { h ->
            h.waitForText("gamma")
            fun mouse(type: MouseActionType, col: Int, row: Int) {
                h.vt.addInput(MouseAction(type, 1, TerminalPosition(col, row))); h.idle(60)
            }
            fun drag(from: TerminalPosition, to: TerminalPosition) {
                mouse(MouseActionType.CLICK_DOWN, from.column, from.row)
                mouse(MouseActionType.DRAG, to.column, to.row)
                mouse(MouseActionType.CLICK_RELEASE, to.column, to.row)
            }
            // sidebar width: drag the vertical separator
            val sepCol = h.gui { nsPane.size.columns }
            drag(TerminalPosition(sepCol + 1, 10), TerminalPosition(46, 10))
            assertEquals(45, h.gui { nsPane.size.columns })
            drag(TerminalPosition(46, 10), TerminalPosition(5, 10))
            assertEquals(24, h.gui { nsPane.size.columns }) // clamped to minimum

            // one blank row between panes
            assertEquals(h.gui { nsPane.globalPosition.row + nsPane.size.rows + 1 }, h.gui { docPane.globalPosition.row })
            assertEquals(h.gui { docPane.globalPosition.row + docPane.size.rows + 1 }, h.gui { pagesTree.globalPosition.row })

            // namespaces height: drag the Documents title row down
            val docTitle = h.gui { docPane.globalPosition.row }
            val nsBefore = h.gui { nsPane.size.rows }
            drag(TerminalPosition(3, docTitle), TerminalPosition(3, docTitle + 5))
            assertEquals(nsBefore + 5, h.gui { nsPane.size.rows })
            assertEquals(docTitle + 5, h.gui { docPane.globalPosition.row })

            // documents height: drag the Indexed Pages title row
            val pagesTitle = h.gui { pagesTree.globalPosition.row }
            val docBefore = h.gui { docPane.size.rows }
            drag(TerminalPosition(3, pagesTitle), TerminalPosition(3, pagesTitle + 4))
            assertEquals(docBefore + 4, h.gui { docPane.size.rows })
            // cannot squeeze the pages tree away
            drag(TerminalPosition(3, pagesTitle + 4), TerminalPosition(3, 39))
            assertTrue(h.gui { pagesTree.size.rows } >= 4)

            // clicks elsewhere still reach components
            h.waitForText("gamma")
        }
    }

    @Test fun `viewer lists page text before embedded operations`() {
        val t = withNs()
        val md = "# Races\n\nIntro about races.\n\n```yaml\nopenapi: 3.0.0\ninfo:\n  title: R\npaths:\n  /races:\n    get:\n      summary: List\n    post:\n      summary: Create\n```\n"
        t.routes.text("https://d.com/races.md", md, "text/markdown")
        runBlocking { t.session.indexer.indexPage("https://d.com/races.md") }
        TuiHarness(dir, t = t).use { h ->
            h.gui { openViewer("https://d.com/races.md") }
            h.waitForText("Operations (2)")
            val screen = h.waitForText("Intro about races.")
            val rows = screen.lines()
            val text = rows.indexOfFirst { it.contains("Page text") }
            val get = rows.indexOfFirst { it.contains("GET    /races") }
            assertTrue(text in 0 until get, screen)
            h.waitForText("2 operations · 1 chunks")
            h.esc()
        }
    }

    @Test fun `resize below minimum shows notice`() = TuiHarness(dir).use { h ->
        h.waitForText("Namespaces")
        h.vt.setTerminalSize(TerminalSize(70, 20))
        h.waitForText("Terminal too small (need 80×24)")
        h.vt.setTerminalSize(TerminalSize(120, 40))
        h.waitForText("Namespaces")
    }

    @Test fun `exception in handler is reported and terminal restored on exit`() {
        val h = TuiHarness(dir)
        h.app.gui!!.guiThread.invokeLater { throw IllegalStateException("boom in handler") }
        h.waitForText("boom in handler")
        h.close()
        assertTrue(h.vt.exitedPrivateMode)
        assertEquals(0, h.exitCode)
    }

    private fun TuiHarness.selectToolAndSubmit(n: Int, q: String) {
        waitFor { !gui { isOperationRunning } }
        ch(('0' + n), alt = true)
        type(q); enter()
    }
}
