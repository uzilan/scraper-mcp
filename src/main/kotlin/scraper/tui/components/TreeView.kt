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
import scraper.tui.Draw
import scraper.tui.Line
import scraper.tui.Palette
import scraper.tui.Seg

/** Tree node with lazily built children. */
class TreeNode<T>(
    val label: String,
    val value: T? = null,
    val suffix: Line = emptyList(),
    private val childrenProvider: (() -> List<TreeNode<T>>)? = null,
) {
    var expanded = false
    val isLeaf get() = childrenProvider == null
    val children: List<TreeNode<T>> by lazy { childrenProvider?.invoke().orEmpty() }
}

/** Expandable tree with lazy children, selection and key handling (Pages pane). */
class TreeView<T>(
    private val palette: () -> Palette,
    var title: () -> String,
) : AbstractInteractableComponent<TreeView<T>>() {
    private data class Row<T>(val node: TreeNode<T>, val depth: Int, val parent: Int)

    var roots: List<TreeNode<T>> = emptyList()
        set(v) { field = v; rebuild(); selected = selected.coerceIn(0, maxOf(0, rows.size - 1)); invalidate() }
    var emptyText = ""
        set(v) { field = v; invalidate() }
    var footer: Line = emptyList()
    var preferredWidth = 32
    private var rows: List<Row<T>> = emptyList()
    private var selected = 0
    private var offset = 0
    val keys = mutableMapOf<Char, (TreeNode<T>?) -> Unit>()
    var onActivate: (TreeNode<T>) -> Unit = {}

    val selectedNode: TreeNode<T>? get() = rows.getOrNull(selected)?.node
    fun visibleLabels(): List<String> = rows.map { "  ".repeat(it.depth) + it.node.label }

    private fun rebuild() {
        val out = mutableListOf<Row<T>>()
        fun walk(n: TreeNode<T>, depth: Int, parent: Int) {
            val idx = out.size
            out += Row(n, depth, parent)
            if (n.expanded) n.children.forEach { walk(it, depth + 1, idx) }
        }
        roots.forEach { walk(it, 0, -1) }
        rows = out
    }

    fun expandAll() {
        fun walk(n: TreeNode<T>) { if (!n.isLeaf) { n.expanded = true; n.children.forEach(::walk) } }
        roots.forEach(::walk); rebuild(); invalidate()
    }

    private fun select(i: Int) { selected = i.coerceIn(0, maxOf(0, rows.size - 1)); invalidate() }

    override fun handleKeyStroke(k: KeyStroke): Interactable.Result {
        if (k is MouseAction) return Interactable.Result.HANDLED
        val row = rows.getOrNull(selected)
        val ch = if (k.keyType == KeyType.Character && !k.isCtrlDown && !k.isAltDown) k.character else null
        when {
            k.keyType == KeyType.ArrowUp || ch == 'k' -> select(selected - 1)
            k.keyType == KeyType.ArrowDown || ch == 'j' -> select(selected + 1)
            k.keyType == KeyType.PageUp -> select(selected - maxOf(1, size.rows - 2))
            k.keyType == KeyType.PageDown -> select(selected + maxOf(1, size.rows - 2))
            k.keyType == KeyType.ArrowRight || ch == 'l' -> row?.node?.let { n ->
                if (!n.isLeaf) { if (!n.expanded) { n.expanded = true; rebuild() } else if (n.children.isNotEmpty()) select(selected + 1) }
                invalidate()
            }
            k.keyType == KeyType.ArrowLeft || ch == 'h' -> row?.let { r ->
                if (!r.node.isLeaf && r.node.expanded) { r.node.expanded = false; rebuild() }
                else if (r.parent >= 0) select(r.parent)
                invalidate()
            }
            k.keyType == KeyType.Enter -> row?.node?.let { n ->
                if (n.isLeaf) onActivate(n) else { n.expanded = !n.expanded; rebuild(); invalidate() }
            }
            ch != null && keys.containsKey(ch) -> keys.getValue(ch)(row?.node)
            else -> return super.handleKeyStroke(k)
        }
        return Interactable.Result.HANDLED
    }

    override fun createDefaultRenderer(): InteractableRenderer<TreeView<T>> = object : InteractableRenderer<TreeView<T>> {
        override fun getCursorLocation(c: TreeView<T>): TerminalPosition? = null
        override fun getPreferredSize(c: TreeView<T>) = TerminalSize(preferredWidth, 4 + if (footer.isEmpty()) 0 else 1)

        override fun drawComponent(g: TextGUIGraphics, c: TreeView<T>) {
            val p = palette()
            Draw.fill(g, p)
            Draw.title(g, 0, title(), p, isFocused)
            val body = maxOf(1, g.size.rows - 1 - if (footer.isEmpty()) 0 else 1)
            if (selected < offset) offset = selected
            if (selected >= offset + body) offset = selected - body + 1
            if (rows.isEmpty()) {
                Draw.wrap(listOf(Seg(emptyText, fg = p.dim)), maxOf(8, g.size.columns - 1), listOf(Seg(" ")), listOf(Seg(" ")))
                    .take(body).forEachIndexed { i, l -> Draw.line(g, 1 + i, l, p) }
            }
            for (r in 0 until body) {
                val i = offset + r
                val row = rows.getOrNull(i) ?: break
                val n = row.node
                val marker = when {
                    n.isLeaf -> "  "
                    n.expanded -> "▾ "
                    else -> "▸ "
                }
                val l = listOf(Seg("  ".repeat(row.depth) + marker + n.label)) + n.suffix
                val bg = if (i == selected) (if (isFocused) p.focusSelectionBg else p.selectionBg) else null
                Draw.line(g, 1 + r, if (p.mono && i == selected) l.map { it.copy(reverse = true) } else l, p, bg)
            }
            if (footer.isNotEmpty()) Draw.line(g, g.size.rows - 1, footer, p)
        }
    }
}
