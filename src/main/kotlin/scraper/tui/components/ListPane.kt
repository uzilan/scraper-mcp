package scraper.tui.components

import com.googlecode.lanterna.TerminalPosition
import com.googlecode.lanterna.TerminalSize
import com.googlecode.lanterna.gui2.AbstractInteractableComponent
import com.googlecode.lanterna.gui2.Interactable
import com.googlecode.lanterna.gui2.InteractableRenderer
import com.googlecode.lanterna.gui2.TextGUIGraphics
import com.googlecode.lanterna.input.KeyStroke
import com.googlecode.lanterna.input.KeyType
import com.googlecode.lanterna.input.MouseAction
import com.googlecode.lanterna.input.MouseActionType
import scraper.tui.Draw
import scraper.tui.Line
import scraper.tui.Palette
import scraper.tui.Seg

/** Titled, scrollable, selectable list used by the sidebar panes. */
class ListPane<T>(
    private val palette: () -> Palette,
    var title: () -> String,
    private val maxRows: Int?,
    var render: (item: T, width: Int) -> Line,
) : AbstractInteractableComponent<ListPane<T>>() {
    var items: List<T> = emptyList()
        set(v) { field = v; selected = selected.coerceIn(0, maxOf(0, v.size - 1)); invalidate() }
    var selected = 0
        private set
    private var offset = 0
    var emptyText: String = ""
        set(v) { field = v; invalidate() }
    var footer: Line = emptyList()
    var preferredWidth = 32
    /** Body rows chosen by the user (drag); overrides sizing to content. */
    var pinnedRows: Int? = null
        set(v) { field = v; invalidate() }
    val footerHeight: Int get() = footerRows()
    val keys = mutableMapOf<Char, (T?) -> Unit>()
    var onEnter: (T) -> Unit = {}

    val selectedItem: T? get() = items.getOrNull(selected)

    fun select(index: Int) { selected = index.coerceIn(0, maxOf(0, items.size - 1)); invalidate() }
    fun selectWhere(pred: (T) -> Boolean) { items.indexOfFirst(pred).takeIf { it >= 0 }?.let { select(it) } }

    /** Empty-state text word-wrapped to the pane width (never truncated). */
    private fun emptyLines(width: Int): List<scraper.tui.Line> =
        if (items.isNotEmpty() || emptyText.isEmpty()) emptyList()
        else Draw.wrap(listOf(Seg(emptyText, fg = palette().dim)), maxOf(8, width - 1), listOf(Seg(" ")), listOf(Seg(" ")))

    private fun contentRows(width: Int): Int = maxOf(1, items.size, emptyLines(width).size)

    private fun bodyRows(): Int = when {
        maxRows == null -> maxOf(1, size.rows - 1 - footerRows())
        pinnedRows != null -> pinnedRows!!
        else -> minOf(maxRows, contentRows(size.columns))
    }
    private fun footerRows() = if (footer.isEmpty()) 0 else 1

    override fun handleKeyStroke(k: KeyStroke): Interactable.Result {
        if (k is MouseAction) {
            if (k.actionType == MouseActionType.CLICK_DOWN) {
                val row = k.position.row - (globalPosition?.row ?: 0) - 1
                if (row >= 0 && offset + row < items.size) select(offset + row)
            }
            return Interactable.Result.HANDLED
        }
        when (k.keyType) {
            KeyType.ArrowUp -> { if (selected > 0) select(selected - 1); return Interactable.Result.HANDLED }
            KeyType.ArrowDown -> { if (selected < items.size - 1) select(selected + 1); return Interactable.Result.HANDLED }
            KeyType.PageUp -> { select(selected - bodyRows()); return Interactable.Result.HANDLED }
            KeyType.PageDown -> { select(selected + bodyRows()); return Interactable.Result.HANDLED }
            KeyType.Home -> { select(0); return Interactable.Result.HANDLED }
            KeyType.End -> { select(items.size - 1); return Interactable.Result.HANDLED }
            KeyType.Enter -> { selectedItem?.let(onEnter); return Interactable.Result.HANDLED }
            KeyType.Character -> if (!k.isCtrlDown && !k.isAltDown) {
                when (k.character) {
                    'k' -> { if (selected > 0) select(selected - 1); return Interactable.Result.HANDLED }
                    'j' -> { if (selected < items.size - 1) select(selected + 1); return Interactable.Result.HANDLED }
                }
                keys[k.character]?.let { it(selectedItem); return Interactable.Result.HANDLED }
            }
            else -> {}
        }
        return super.handleKeyStroke(k)
    }

    override fun createDefaultRenderer(): InteractableRenderer<ListPane<T>> = object : InteractableRenderer<ListPane<T>> {
        override fun getCursorLocation(c: ListPane<T>): TerminalPosition? = null

        override fun getPreferredSize(c: ListPane<T>): TerminalSize {
            val body = pinnedRows ?: maxRows?.let { minOf(it, contentRows(preferredWidth)) } ?: 3
            val rows = 1 + body + footerRows()
            return TerminalSize(preferredWidth, rows)
        }

        override fun drawComponent(g: TextGUIGraphics, c: ListPane<T>) {
            val p = palette()
            Draw.fill(g, p)
            Draw.title(g, 0, title(), p, isFocused)
            val rows = bodyRows()
            if (selected < offset) offset = selected
            if (selected >= offset + rows) offset = selected - rows + 1
            offset = offset.coerceIn(0, maxOf(0, items.size - rows))
            if (items.isEmpty()) {
                emptyLines(g.size.columns).take(rows).forEachIndexed { i, l -> Draw.line(g, 1 + i, l, p) }
            }
            for (r in 0 until rows) {
                val i = offset + r
                if (i >= items.size) break
                val sel = i == selected
                val bg = when {
                    sel && isFocused -> p.focusSelectionBg
                    sel -> p.selectionBg
                    else -> null
                }
                val l = render(items[i], g.size.columns)
                Draw.line(g, 1 + r, if (p.mono && sel) l.map { it.copy(reverse = true) } else l, p, bg)
            }
            if (footer.isNotEmpty()) Draw.line(g, g.size.rows - 1, footer, p)
        }
    }
}
