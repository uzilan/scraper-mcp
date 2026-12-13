package scraper.tui

import com.googlecode.lanterna.gui2.BasicWindow
import com.googlecode.lanterna.gui2.BorderLayout
import com.googlecode.lanterna.gui2.Panel
import com.googlecode.lanterna.gui2.Window
import com.googlecode.lanterna.input.KeyStroke
import com.googlecode.lanterna.input.KeyType
import scraper.core.store.Record
import scraper.tui.components.LinesView
import scraper.tui.components.ListPane
import scraper.tui.components.MarkdownView
import java.time.Instant

/** Full-screen modal viewer for stored content (tui: Viewer). */
class Viewer(
    private val palette: () -> Palette,
    private val url: String,
    records: List<Record>,
    private val isBinaryUpload: Boolean,
    private val onOpen: (String) -> Unit,
    private val onCopy: (String) -> Unit,
) : BasicWindow() {
    val view = MarkdownView(palette)
    private val header = LinesView(palette)
    private val openapi = records.any { it.isOpenapi }
    /** Operations sorted by path then method; a "Page text" entry first if the source also has text (tui: Viewer). */
    private val ops: List<Record> = run {
        val sorted = records.filter { it.isOpenapi }.sortedWith(compareBy({ it.apiPath }, { it.apiMethod }))
        val text = records.filter { !it.isOpenapi }.sortedBy { it.chunkIndex }
        if (text.isEmpty()) sorted
        else listOf(Record("$url::page-text", url, 0, text.joinToString("\n\n") { it.text }, null, apiPath = PAGE_TEXT)) + sorted
    }
    val opList = ListPane<Record>(palette, { "Operations (${ops.count { it.isOpenapi }})" }, null) { r, _ ->
        val p = palette()
        listOf(Seg((r.apiMethod ?: "").uppercase().padEnd(7), fg = methodColor(p, r.apiMethod), bold = true), Seg(r.apiPath ?: ""))
    }
    private var opFilter: String? = null

    init {
        setHints(listOf(Window.Hint.FULL_SCREEN, Window.Hint.NO_DECORATIONS, Window.Hint.MODAL))
        val p = palette()
        val at = records.maxOfOrNull { it.indexedAt }?.takeIf { it > 0 }?.let { Instant.ofEpochMilli(it).toString() } ?: "—"
        val opCount = records.count { it.isOpenapi }
        val chunkCount = records.size - opCount
        val kind = listOfNotNull(
            opCount.takeIf { it > 0 }?.let { "$it operations" },
            chunkCount.takeIf { it > 0 || opCount == 0 }?.let { "$it chunks" },
        ).joinToString(" · ")
        val hints = buildString {
            append("esc close · o open original · y copy URL · / find · n/N next/prev · PgUp/PgDn/g/G scroll")
            if (openapi) append(" · tab switch pane")
        }
        header.lines = listOf(
            listOf(Seg(" $url", bold = true, fg = p.accent), Seg("  $kind · indexed $at", fg = p.dim)),
            listOf(Seg(" $hints", fg = p.dim)) + (if (isBinaryUpload) listOf(Seg("  o open original", fg = p.warn)) else emptyList()),
        )
        val root = Panel(BorderLayout())
        root.addComponent(header, BorderLayout.Location.TOP)
        view.onFind = { find() }
        view.onOpen = { onOpen(url) }
        view.onCopy = { onCopy(url) }
        if (openapi) {
            opList.items = ops
            opList.preferredWidth = 40
            opList.keys['/'] = { filterOps() }
            opList.onEnter = { focusedInteractable = view }
            opList.keys['o'] = { onOpen(url) }
            opList.keys['y'] = { onCopy(url) }
            root.addComponent(opList, BorderLayout.Location.LEFT)
            showSelectedOp()
        } else {
            view.markdown = records.sortedBy { it.chunkIndex }.joinToString("\n\n") { it.text }
        }
        root.addComponent(view, BorderLayout.Location.CENTER)
        component = root
        focusedInteractable = if (openapi) opList else view
    }

    private fun methodColor(p: Palette, m: String?) = when (m) {
        "get" -> p.ok; "post" -> p.accent; "put", "patch" -> p.warn; "delete" -> p.error; else -> p.fg
    }

    private var lastShown: Record? = null
    private fun showSelectedOp() {
        val r = opList.selectedItem ?: run { view.markdown = ""; return }
        if (r != lastShown) { lastShown = r; view.markdown = r.text }
    }

    private fun filterOps() {
        val gui = textGUI ?: return
        val q = Dialogs.input(gui, "Filter operations", "Substring of method or path:", opFilter ?: "") ?: return
        opFilter = q.ifBlank { null }
        opList.items = ops.filter { r -> opFilter?.let { "${r.apiMethod} ${r.apiPath}".contains(it, ignoreCase = true) } ?: true }
        showSelectedOp()
    }

    private fun find() {
        val gui = textGUI ?: return
        val q = Dialogs.input(gui, "Find", "Text to find (n / N for next / previous):", view.query ?: "") ?: return
        view.find(q)
    }

    override fun handleInput(key: KeyStroke): Boolean {
        if (key.keyType == KeyType.Escape) { close(); return true }
        val handled = super.handleInput(key)
        if (openapi) showSelectedOp()
        return handled
    }

    companion object {
        const val PAGE_TEXT = "Page text"
    }
}
