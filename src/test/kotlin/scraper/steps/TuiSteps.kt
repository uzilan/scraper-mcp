package scraper.steps

import com.googlecode.lanterna.TerminalSize
import com.googlecode.lanterna.input.KeyType
import com.googlecode.lanterna.TextColor
import io.cucumber.java.After
import io.cucumber.java.en.Given
import io.cucumber.java.en.Then
import io.cucumber.java.en.When
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import scraper.Route
import scraper.html
import scraper.tui.Palette
import scraper.tui.TuiHarness
import scraper.tui.TuiState
import scraper.tui.TuiStateStore
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Steps for features/tui.feature, driving the real TUI on a virtual terminal. */
class TuiSteps(private val w: World) {
    private var harness: TuiHarness? = null
    private val h get() = harness ?: error("the TUI is not running")

    @After(order = 20_000)
    fun closeTui() {
        harness?.let { t ->
            runCatching { repeat(3) { t.esc() } } // dismiss dialogs and cancel a running operation
            t.close()
        }
    }

    @Given("the TUI is running")
    fun start() { harness = TuiHarness(w.dataDir, t = w.t) }

    @Then("the screen shows {string}")
    fun shows(text: String) { h.waitForText(text) }

    @Then("the screen does not show {string}")
    fun doesNotShow(text: String) { h.waitFor { text !in it } }

    @Then("the screen shows a score bar")
    fun scoreBar() { h.waitFor { "█" in it } }

    @When("I create namespace {string} in the TUI")
    fun createInTui(name: String) {
        h.focus { nsPane }
        h.ch('n'); h.waitForText("New namespace")
        h.type(name); h.enter()
    }

    @When("the terminal is resized to {int}×{int}")
    fun resize(cols: Int, rows: Int) = h.vt.setTerminalSize(TerminalSize(cols, rows))

    @When("a GUI handler throws {string}")
    fun handlerThrows(message: String) {
        h.app.gui!!.guiThread.invokeLater { throw IllegalStateException(message) }
        h.waitForText(message)
    }

    @When("the TUI is closed")
    fun closeNow() = h.close()

    @Then("the terminal was restored")
    fun restored() {
        assertTrue(h.vt.exitedPrivateMode)
        assertEquals(0, h.exitCode)
    }

    @Given("a slow site at {string} with {int} pages")
    fun slowSite(root: String, n: Int) {
        val origin = root.trimEnd('/')
        w.routes.html(root, html("<p>root</p>" + (1..n).joinToString("") { "<a href='/p$it'>p$it</a>" }))
        (1..n).forEach { w.routes["$origin/p$it"] = Route(body = html("<p>page $it</p>"), delayMs = 300) }
    }

    @When("I run tool {int} with {string}")
    fun runTool(n: Int, q: String) {
        h.waitFor { !h.gui { isOperationRunning } }
        h.ch('0' + n, alt = true)
        h.type(q); h.enter()
    }

    private fun awaitRunning() = h.waitFor { h.gui { isOperationRunning } }

    @When("I press ctrl+q while it runs")
    fun ctrlQ() { awaitRunning(); h.ch('q', ctrl = true) }

    @When("I type {string} into the search input")
    fun typeIntoSearch(text: String) {
        h.ch('1', alt = true)
        h.focus { input }
        h.type(text)
    }

    @Then("the search input contains {string}")
    fun inputContains(text: String) = assertEquals(text, h.gui { input.text })

    @Then("the TUI is still running with no dialog open")
    fun stillRunning() {
        assertEquals(null, h.exitCode)
        assertEquals(1, h.app.gui!!.windows.size)
    }

    @When("I press escape once {string} is shown")
    fun escWhenShown(text: String) { h.waitForText(text); h.esc() }

    @Then("{int} or more pages are indexed")
    fun atLeastPages(n: Int) = runBlocking { assertTrue(w.t.session.indexer.listIndexedPages().size >= n) }

    @When("the JS selector is set to {string}")
    fun setJs(mode: String) {
        h.gui { jsBox.selectedIndex = scraper.core.render.RenderMode.entries.indexOfFirst { it.id == mode } }
        h.idle()
    }

    @Then("the browser rendered {string}")
    fun rendered(url: String) = assertTrue(url in w.renderer.calls, w.renderer.calls.toString())

    @Then("the history is empty")
    fun historyEmpty() = assertTrue(h.gui { history.all.isEmpty() })

    private var localDir: Path? = null

    @Given("a local file {string} containing {string}")
    fun localFile(name: String, text: String) {
        localDir = w.dataDir.resolve("local").createDirectories()
        localDir!!.resolve(name).writeText(text)
    }

    @When("I paste the path of {string} with escaped spaces into the upload dialog and upload")
    fun pasteUpload(name: String) {
        h.focus { docPane }
        h.ch('u'); h.waitForText("Upload documents")
        h.type(localDir!!.resolve(name).toString().replace(" ", "\\ "))
        h.key(KeyType.Tab); h.key(KeyType.Tab); h.idle()
        h.enter()
    }

    @When("I close the dialog")
    fun closeDialog() = h.esc()

    @When("I clear the index from the Pages pane")
    fun clearFromPages() {
        h.focus { pagesTree }
        h.ch('C'); h.waitForText("Clear all indexed content")
        h.key(KeyType.ArrowRight); h.enter()
        h.waitForText("not indexed")
    }

    @When("I press R in the Documents pane and confirm")
    fun reindexAll() {
        h.focus { docPane }
        h.ch('R'); h.waitForText("Re-index all")
        h.key(KeyType.ArrowRight); h.enter()
    }

    @When("I filter the Pages pane by {string}")
    fun filterPages(text: String) {
        h.focus { pagesTree }
        h.ch('f'); h.type(text); h.enter()
    }

    @Then("the Pages pane shows {string}")
    fun pagesShow(csv: String) {
        val expected = csv.split(", ")
        h.waitFor { h.gui { pagesTree.visibleLabels() }.map { it.trim() } == expected }
    }

    @When("I open {string} in the viewer")
    fun openViewer(url: String) { h.gui { openViewer(url) }; h.waitForText("Operations (") }

    @Then("the viewer lists operations in the order {string}")
    fun viewerOrder(csv: String) {
        val screen = h.text()
        val rows = csv.split(", ").map { op ->
            val (method, path) = op.split(" ")
            screen.lines().indexOfFirst { Regex("\\b$method\\s+${Regex.escape(path)}\\b").containsMatchIn(it) }
        }
        assertTrue(rows.all { it >= 0 } && rows.zipWithNext().all { (a, b) -> a < b }, "rows $rows in:\n$screen")
    }

    @When("I move focus to the Namespaces pane while it runs")
    fun focusWhileRunning() {
        awaitRunning()
        repeat(6) { if (!h.gui { window.focusedInteractable == nsPane }) h.key(KeyType.Tab) }
    }

    @Then("the Namespaces pane has focus")
    fun nsFocused() = assertTrue(h.gui { window.focusedInteractable == nsPane })

    @Then("the operation is still running")
    fun stillBusy() = assertTrue(h.gui { isOperationRunning })

    // ---------- state and palette (no running TUI needed) ----------

    private val statePath get() = w.t.dirs.tuiState
    private var loaded: TuiState? = null

    @Given("tui_state.json contains {string}")
    fun stateContains(text: String) {
        Files.createDirectories(statePath.parent)
        statePath.writeText(text)
    }

    @When("the TUI state is loaded")
    fun loadState() { loaded = TuiStateStore(statePath, true, CoroutineScope(Dispatchers.Default)).load() }

    @Then("the state has default values")
    fun defaults() = assertEquals(TuiState(), loaded)

    @Then("tui_state.json was renamed to tui_state.json.bak")
    fun renamed() {
        assertTrue(Files.exists(statePath.resolveSibling("tui_state.json.bak")))
        assertTrue(!Files.exists(statePath))
    }

    private var palette: Palette? = null

    @When("the palette is chosen with NO_COLOR set")
    fun choosePalette() { palette = Palette.choose({ if (it == "NO_COLOR") "1" else null }, "dark") }

    @Then("the monochrome palette is used")
    fun mono() = assertEquals(Palette.MONO, palette)

    @Then("it has no colors and marks emphasis with reverse video")
    fun noColors() {
        val p = palette!!
        assertTrue(p.mono)
        assertEquals(TextColor.ANSI.DEFAULT, p.fg)
        assertEquals(TextColor.ANSI.DEFAULT, p.bg)
        assertTrue(listOf(p.dim, p.accent, p.error, p.warn, p.ok, p.search).all { it == null })
    }
}
