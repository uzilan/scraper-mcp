package scraper.tui.components

import com.googlecode.lanterna.TerminalPosition
import com.googlecode.lanterna.TerminalSize
import com.googlecode.lanterna.TextColor
import com.googlecode.lanterna.gui2.AbstractInteractableComponent
import com.googlecode.lanterna.gui2.Interactable
import com.googlecode.lanterna.gui2.InteractableRenderer
import com.googlecode.lanterna.gui2.TextGUIGraphics
import com.googlecode.lanterna.input.KeyStroke
import com.googlecode.lanterna.input.KeyType
import scraper.core.Messages
import scraper.core.Result
import scraper.core.search.SearchResponse
import scraper.tui.Draw
import scraper.tui.Line
import scraper.tui.Palette
import scraper.tui.Seg
import scraper.tui.Spinner
import scraper.tui.text
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

enum class EntryKind(val label: String) {
    SEARCH("SEARCH"), INDEX_PAGE("INDEX PAGE"), INDEX_TREE("INDEX TREE"), DISCOVER("DISCOVER"), REINDEX("RE-INDEX");

    fun color(p: Palette): TextColor? = when (this) {
        SEARCH -> p.search
        INDEX_PAGE -> p.indexPage
        INDEX_TREE -> p.indexTree
        DISCOVER -> p.discover
        REINDEX -> p.reindex
    }
}

enum class EntryState { RUNNING, DONE, ERROR, CANCELLED }

/** In-memory model of one history entry; written from core callbacks, read by the GUI. */
class HistoryEntry(val kind: EntryKind, val subject: String, val depth: Int? = null) {
    @Volatile var state = EntryState.RUNNING
    @Volatile var error: String? = null
    @Volatile var resultText: String? = null
    @Volatile var resultIsError = false
    @Volatile var search: SearchResponse? = null
    val log = LogView(10)
    val indexed = AtomicInteger(); val skipped = AtomicInteger(); val failed = AtomicInteger(); val blocked = AtomicInteger()
    val links = CopyOnWriteArrayList<String>()
    val reindexLines = CopyOnWriteArrayList<Result<String>>()
    @Volatile var reindexOk = 0
    @Volatile var reindexTotal = 0
    var collapsed = false
    var expandedText = false

    fun progress(line: String) {
        when {
            line.startsWith(Messages.PREFIX_INDEXED) -> indexed.incrementAndGet()
            line.startsWith(Messages.PREFIX_SKIPPED) -> skipped.incrementAndGet()
            line.startsWith(Messages.PREFIX_FAILED) -> failed.incrementAndGet()
            line.startsWith(Messages.PREFIX_BLOCKED) -> blocked.incrementAndGet()
        }
        log.append(listOf(Seg(line)))
    }

    fun urls(): List<String> = when (kind) {
        EntryKind.SEARCH -> search?.let { s -> (s.results.map { it.source_url } + s.references).distinct() }.orEmpty()
        EntryKind.DISCOVER -> links.toList()
        EntryKind.INDEX_TREE -> log.visible().map { it.text().substringAfter("] ") }
        else -> listOf(subject).filter { it.startsWith("http") }
    }

    fun summary(p: Palette): Seg = when (state) {
        EntryState.RUNNING -> when (kind) {
            EntryKind.INDEX_TREE -> Seg("${Spinner.frame()} ${indexed.get()}/${skipped.get()}/${failed.get()}/${blocked.get()}", fg = p.accent)
            EntryKind.DISCOVER -> Seg("${Spinner.frame()} ${links.size} links", fg = p.accent)
            else -> Seg(Spinner.frame(), fg = p.accent)
        }
        EntryState.ERROR -> Seg("✗ error", fg = p.error)
        EntryState.CANCELLED -> Seg("⊘ cancelled", fg = p.warn)
        EntryState.DONE -> when (kind) {
            EntryKind.SEARCH -> Seg("${search?.results?.size ?: 0} results")
            EntryKind.INDEX_PAGE, EntryKind.INDEX_TREE -> if (resultIsError) Seg("✗ error", fg = p.error) else Seg("✓ done", fg = p.ok)
            EntryKind.DISCOVER -> Seg("${links.size} links")
            EntryKind.REINDEX -> Seg("$reindexOk/$reindexTotal re-indexed", fg = if (reindexOk < reindexTotal) p.error else p.ok)
        }
    }
}

/** Collapsible history entries, newest on top (tui: History entries). */
class HistoryList(private val palette: () -> Palette) : AbstractInteractableComponent<HistoryList>() {
    private val entries = mutableListOf<HistoryEntry>()
    var selected = 0
        private set
    private var urlCursor = -1
    private var scroll = 0
    var onOpen: (String) -> Unit = {}
    var onCopy: (String) -> Unit = {}
    var onView: (String) -> Unit = {}

    val all: List<HistoryEntry> get() = entries.toList()
    val selectedEntry: HistoryEntry? get() = entries.getOrNull(selected)
    val selectedUrl: String? get() = selectedEntry?.urls()?.getOrNull(urlCursor)

    fun add(e: HistoryEntry) {
        entries.forEach { it.collapsed = true }
        entries.add(0, e)
        selected = 0; urlCursor = -1; scroll = 0
        invalidate()
    }

    fun clear() { entries.clear(); selected = 0; urlCursor = -1; invalidate() }

    private fun removeSelected() {
        if (entries.isEmpty()) return
        entries.removeAt(selected)
        selected = selected.coerceIn(0, maxOf(0, entries.size - 1)); urlCursor = -1
        invalidate()
    }

    override fun handleKeyStroke(k: KeyStroke): Interactable.Result {
        val e = selectedEntry
        val ch = if (k.keyType == KeyType.Character && !k.isCtrlDown && !k.isAltDown) k.character else null
        when {
            k.keyType == KeyType.ArrowUp -> { if (selected > 0) { selected--; urlCursor = -1 } }
            k.keyType == KeyType.ArrowDown -> { if (selected < entries.size - 1) { selected++; urlCursor = -1 } }
            k.keyType == KeyType.PageUp -> scroll = maxOf(0, scroll - maxOf(1, size.rows - 2))
            k.keyType == KeyType.PageDown -> scroll += maxOf(1, size.rows - 2)
            ch == ' ' -> e?.let { it.collapsed = !it.collapsed }
            k.keyType == KeyType.Enter -> e?.let { if (it.collapsed) it.collapsed = false else if (it.kind == EntryKind.SEARCH && !it.expandedText) it.expandedText = true else it.collapsed = true }
            k.keyType == KeyType.Tab && e != null && !e.collapsed && urlCursor < e.urls().size - 1 -> urlCursor++
            k.keyType == KeyType.ReverseTab && urlCursor >= 0 -> urlCursor--
            ch == 'o' -> selectedUrl?.let(onOpen)
            ch == 'y' -> selectedUrl?.let(onCopy)
            ch == 'v' -> selectedUrl?.let(onView)
            ch == 'x' -> removeSelected()
            else -> return super.handleKeyStroke(k)
        }
        invalidate()
        return Interactable.Result.HANDLED
    }

    private fun headerLine(e: HistoryEntry, idx: Int, p: Palette, width: Int): Line {
        val dim = idx != 0 && idx != selected
        val marker = if (e.collapsed) "▸ " else "▾ "
        val label = Seg(e.kind.label.padEnd(11), fg = if (dim) p.dim else e.kind.color(p), bold = !dim)
        val sum = e.summary(p)
        val depth = e.depth?.let { " · depth $it" } ?: ""
        val room = width - 2 - 11 - Draw.width(sum.text) - 2 - Draw.width(depth)
        val subj = Draw.fit(e.subject, maxOf(5, room))
        val pad = maxOf(1, width - 2 - 11 - Draw.width(subj) - Draw.width(depth) - Draw.width(sum.text) - 1)
        return listOf(Seg(marker, fg = p.dim), label, Seg(subj, dim = dim), Seg(depth, fg = p.dim), Seg(" ".repeat(pad)), sum.let { if (dim) it.copy(fg = p.dim) else it })
    }

    private fun bodyLines(e: HistoryEntry, p: Palette, width: Int, isSel: Boolean): List<Line> {
        val out = mutableListOf<Line>()
        val ind = listOf(Seg("   "))
        val cursorUrl = if (isSel) e.urls().getOrNull(urlCursor) else null
        fun urlSeg(u: String) = Seg(u, fg = p.accent, underline = true, reverse = u == cursorUrl)
        e.error?.let { out += Draw.wrap(listOf(Seg(it, fg = p.error)), width, ind, ind); return out }
        when (e.kind) {
            EntryKind.SEARCH -> {
                val s = e.search ?: return out
                s.results.forEachIndexed { i, r ->
                    val filled = (r.relevance_score * 10).toInt().coerceIn(0, 10)
                    out += ind + listOf(
                        Seg("#${i + 1} ", bold = true),
                        Seg("█".repeat(filled), fg = p.ok), Seg("░".repeat(10 - filled), fg = p.dim),
                        Seg(" %.2f  ".format(r.relevance_score)), urlSeg(r.source_url),
                    )
                    val md = MarkdownRenderer(p).render(r.text, maxOf(20, width - 5)).map { listOf(Seg("     ")) + it }
                    out += if (e.expandedText) md else md.take(8)
                    if (!e.expandedText && md.size > 8) out += listOf(Seg("     … enter to expand", fg = p.dim))
                }
                if (s.references.isNotEmpty()) {
                    out += ind + Seg("References:", bold = true)
                    s.references.forEach { out += ind + Seg("- ") + urlSeg(it) }
                }
            }
            EntryKind.INDEX_PAGE -> e.resultText?.lines()?.forEach {
                out += Draw.wrap(listOf(Seg(it, fg = if (e.resultIsError) p.error else null)), width, ind, ind)
            }
            EntryKind.INDEX_TREE -> {
                e.resultText?.let { out += Draw.wrap(listOf(Seg(it, bold = true, fg = if (e.resultIsError) p.error else null)), width, ind, ind) }
                for (l in e.log.visible()) {
                    val t = l.text()
                    val fg = when {
                        t.startsWith(Messages.PREFIX_FAILED) -> p.error
                        t.startsWith(Messages.PREFIX_BLOCKED) -> p.warn
                        t.startsWith(Messages.PREFIX_SKIPPED) -> p.dim
                        else -> null
                    }
                    val url = t.substringAfter("] ")
                    out += ind + Seg(t.substringBefore("] ") + "] ", fg = fg) + (if (url == cursorUrl) urlSeg(url) else Seg(url, fg = fg))
                }
            }
            EntryKind.DISCOVER -> {
                if (e.state == EntryState.DONE) out += ind + Seg("${e.links.size} links", bold = true)
                e.links.forEach { out += ind + (if (it == cursorUrl) urlSeg(it) else Seg(it)) }
            }
            EntryKind.REINDEX -> {
                e.reindexLines.forEach { r ->
                    out += when (r) {
                        is Result.Ok -> ind + Seg(r.value)
                        is Result.Err -> ind + Seg(r.message, fg = p.error)
                    }
                }
                e.resultText?.let { out += ind + Seg(it, bold = true) }
            }
        }
        return out
    }

    override fun createDefaultRenderer(): InteractableRenderer<HistoryList> = object : InteractableRenderer<HistoryList> {
        override fun getCursorLocation(c: HistoryList): TerminalPosition? = null
        override fun getPreferredSize(c: HistoryList) = TerminalSize(40, 5)
        override fun drawComponent(g: TextGUIGraphics, c: HistoryList) {
            val p = palette()
            Draw.fill(g, p)
            val w = g.size.columns
            val lines = mutableListOf<Pair<Line, Boolean>>()
            var selStart = 0
            entries.forEachIndexed { i, e ->
                if (i == selected) selStart = lines.size
                lines += headerLine(e, i, p, w) to (i == selected)
                if (!e.collapsed) bodyLines(e, p, w, i == selected).forEach { lines += it to false }
            }
            if (selStart < scroll) scroll = selStart
            if (selStart >= scroll + g.size.rows) scroll = selStart
            scroll = scroll.coerceIn(0, maxOf(0, lines.size - 1))
            if (entries.isEmpty()) Draw.line(g, 0, listOf(Seg(" No history yet.", fg = p.dim)), p)
            for (r in 0 until g.size.rows) {
                val (l, sel) = lines.getOrNull(scroll + r) ?: break
                Draw.line(g, r, l, p, if (sel && isFocused) p.focusSelectionBg else if (sel) p.selectionBg else null)
            }
        }
    }
}
