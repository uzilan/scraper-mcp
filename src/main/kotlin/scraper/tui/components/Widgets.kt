package scraper.tui.components

import com.googlecode.lanterna.TerminalPosition
import com.googlecode.lanterna.TerminalSize
import com.googlecode.lanterna.gui2.AbstractComponent
import com.googlecode.lanterna.gui2.AbstractInteractableComponent
import com.googlecode.lanterna.gui2.ComponentRenderer
import com.googlecode.lanterna.gui2.Interactable
import com.googlecode.lanterna.gui2.InteractableRenderer
import com.googlecode.lanterna.gui2.TextBox
import com.googlecode.lanterna.gui2.TextGUIGraphics
import com.googlecode.lanterna.input.KeyStroke
import com.googlecode.lanterna.input.KeyType
import com.googlecode.lanterna.input.MouseAction
import com.googlecode.lanterna.input.MouseActionType
import scraper.tui.Draw
import scraper.tui.Line
import scraper.tui.Palette
import scraper.tui.Seg

/** Static styled lines (header, status bar, hints). Height follows the number of lines. */
class LinesView(private val palette: () -> Palette, var fixedRows: Int? = null) : AbstractComponent<LinesView>() {
    var lines: List<Line> = emptyList()
        set(v) { field = v; invalidate() }
    /** When set, lines are computed at draw time (status bar, header). */
    var provider: ((width: Int) -> List<Line>)? = null
    var rowBg: (Palette) -> com.googlecode.lanterna.TextColor? = { null }

    override fun createDefaultRenderer(): ComponentRenderer<LinesView> = object : ComponentRenderer<LinesView> {
        override fun getPreferredSize(c: LinesView) = TerminalSize(20, fixedRows ?: maxOf(1, (provider?.invoke(80) ?: lines).size))
        override fun drawComponent(g: TextGUIGraphics, c: LinesView) {
            val p = palette()
            Draw.fill(g, p)
            (provider?.invoke(g.size.columns) ?: lines).forEachIndexed { i, l -> if (i < g.size.rows) Draw.line(g, i, l, p, rowBg(p)) }
        }
    }
}

/** Append-only, auto-scrolling, per-line colored log model (rendered inside history entries). */
class LogView(val maxRows: Int = 10) {
    private val all = mutableListOf<Line>()
    @Synchronized fun append(l: Line) { all += l }
    @Synchronized fun visible(): List<Line> = all.takeLast(maxRows)
    @Synchronized fun size() = all.size
}

/** Tool selection tab bar. */
class TabBar(
    private val palette: () -> Palette,
    private val labels: List<String>,
    private val colors: (Palette, Int) -> com.googlecode.lanterna.TextColor?,
) : AbstractInteractableComponent<TabBar>() {
    var selected = 0
        private set
    var onChange: (Int) -> Unit = {}

    fun select(i: Int) {
        if (i !in labels.indices) return
        val changed = i != selected
        selected = i; invalidate()
        if (changed) onChange(i)
    }

    override fun handleKeyStroke(k: KeyStroke): Interactable.Result {
        if (k is MouseAction && k.actionType == MouseActionType.CLICK_DOWN) {
            var col = (globalPosition?.column ?: 0) + 1
            for ((i, l) in labels.withIndex()) {
                val w = l.length + 2
                if (k.position.column in col until col + w) select(i)
                col += w + 1
            }
            return Interactable.Result.HANDLED
        }
        return when (k.keyType) {
            KeyType.ArrowLeft -> { select(Math.floorMod(selected - 1, labels.size)); Interactable.Result.HANDLED }
            KeyType.ArrowRight -> { select(Math.floorMod(selected + 1, labels.size)); Interactable.Result.HANDLED }
            else -> super.handleKeyStroke(k)
        }
    }

    override fun createDefaultRenderer(): InteractableRenderer<TabBar> = object : InteractableRenderer<TabBar> {
        override fun getCursorLocation(c: TabBar): TerminalPosition? = null
        override fun getPreferredSize(c: TabBar) = TerminalSize(labels.sumOf { it.length + 3 } + 1, 1)
        override fun drawComponent(g: TextGUIGraphics, c: TabBar) {
            val p = palette()
            Draw.fill(g, p)
            val segs = mutableListOf(Seg(" "))
            labels.forEachIndexed { i, l ->
                segs += if (i == selected) {
                    Seg("[$l]", fg = colors(p, i), bold = true, reverse = p.mono || isFocused, bg = if (isFocused && !p.mono) p.focusSelectionBg else null)
                } else Seg(" $l ", fg = p.dim)
                segs += Seg(" ")
            }
            Draw.line(g, 0, segs, p)
        }
    }
}

/** Single-line text box with placeholder, history and submit hooks. */
class InputBox(private val palette: () -> Palette, width: Int) : TextBox(TerminalSize(width, 1)) {
    var placeholder: String = ""
    var onSubmit: (String) -> Unit = {}
    var history: () -> List<String> = { emptyList() }
    private var historyIndex = -1
    var digitsOnly = false

    init {
        renderer = object : DefaultTextBoxRenderer() {
            override fun drawComponent(g: TextGUIGraphics, c: TextBox) {
                super.drawComponent(g, c)
                if (text.isEmpty() && !isFocused && placeholder.isNotEmpty()) {
                    val p = palette()
                    Draw.line(g, 0, listOf(Seg(placeholder, fg = p.dim, bg = null)), p, p.bg.takeIf { false })
                }
            }
        }
    }

    override fun handleKeyStroke(k: KeyStroke): Interactable.Result {
        when (k.keyType) {
            KeyType.Enter -> { if (!isReadOnly) onSubmit(text); return Interactable.Result.HANDLED }
            KeyType.ArrowUp -> {
                val h = history()
                if (h.isEmpty() || digitsOnly) return super.handleKeyStroke(k)
                historyIndex = minOf(historyIndex + 1, h.size - 1)
                text = h[h.size - 1 - historyIndex]; setCaretPosition(text.length)
                return Interactable.Result.HANDLED
            }
            KeyType.ArrowDown -> {
                val h = history()
                if (h.isEmpty() || digitsOnly) return super.handleKeyStroke(k)
                historyIndex -= 1
                text = if (historyIndex < 0) { historyIndex = -1; "" } else h[h.size - 1 - historyIndex]
                setCaretPosition(text.length)
                return Interactable.Result.HANDLED
            }
            KeyType.Character -> if (digitsOnly && !k.character.isDigit() && !k.isCtrlDown) return Interactable.Result.HANDLED
            else -> {}
        }
        historyIndex = -1
        return super.handleKeyStroke(k)
    }
}
