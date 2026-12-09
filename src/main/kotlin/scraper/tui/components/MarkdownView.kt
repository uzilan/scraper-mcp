package scraper.tui.components

import com.googlecode.lanterna.TerminalPosition
import com.googlecode.lanterna.TerminalSize
import com.googlecode.lanterna.gui2.AbstractInteractableComponent
import com.googlecode.lanterna.gui2.Interactable
import com.googlecode.lanterna.gui2.InteractableRenderer
import com.googlecode.lanterna.gui2.TextGUIGraphics
import com.googlecode.lanterna.input.KeyStroke
import com.googlecode.lanterna.input.KeyType
import com.vladsch.flexmark.ast.BlockQuote
import com.vladsch.flexmark.ast.BulletList
import com.vladsch.flexmark.ast.Code
import com.vladsch.flexmark.ast.Emphasis
import com.vladsch.flexmark.ast.FencedCodeBlock
import com.vladsch.flexmark.ast.HardLineBreak
import com.vladsch.flexmark.ast.Heading
import com.vladsch.flexmark.ast.IndentedCodeBlock
import com.vladsch.flexmark.ast.Link
import com.vladsch.flexmark.ast.ListItem
import com.vladsch.flexmark.ast.OrderedList
import com.vladsch.flexmark.ast.OrderedListItem
import com.vladsch.flexmark.ast.Paragraph
import com.vladsch.flexmark.ast.SoftLineBreak
import com.vladsch.flexmark.ast.StrongEmphasis
import com.vladsch.flexmark.ast.Text
import com.vladsch.flexmark.ast.ThematicBreak
import com.vladsch.flexmark.parser.Parser
import com.vladsch.flexmark.util.ast.Node
import scraper.tui.Draw
import scraper.tui.Line
import scraper.tui.Palette
import scraper.tui.Seg
import scraper.tui.text

/** Markdown → styled, word-wrapped lines; collects link URLs. */
class MarkdownRenderer(private val p: Palette) {
    private val parser = Parser.builder().build()
    val links = mutableListOf<String>()

    fun render(md: String, width: Int): List<Line> {
        links.clear()
        val out = mutableListOf<Line>()
        renderBlocks(parser.parse(md), width, emptyList(), out)
        while (out.isNotEmpty() && out.last().text().isBlank()) out.removeAt(out.size - 1)
        return out
    }

    private fun renderBlocks(parent: Node, width: Int, prefix: Line, out: MutableList<Line>) {
        var child = parent.firstChild
        while (child != null) {
            renderBlock(child, width, prefix, out)
            child = child.next
        }
    }

    private fun blank(out: MutableList<Line>, prefix: Line) {
        if (out.isNotEmpty() && out.last().text().isNotBlank()) out += prefix
    }

    private fun renderBlock(n: Node, width: Int, prefix: Line, out: MutableList<Line>) {
        when (n) {
            is Heading -> {
                blank(out, prefix)
                val segs = inline(n).map { it.copy(bold = true, fg = p.accent ?: it.fg) }
                out += Draw.wrap(segs, width, prefix, prefix)
                out += prefix
            }
            is Paragraph -> {
                out += Draw.wrap(inline(n), width, prefix, prefix)
                if (n.parent !is ListItem) out += prefix
            }
            is FencedCodeBlock, is IndentedCodeBlock -> {
                val code = (if (n is FencedCodeBlock) n.contentChars else (n as IndentedCodeBlock).contentChars).toString()
                for (l in code.trimEnd('\n').lines()) {
                    out += prefix + Seg(" " + l.replace("\t", "    ") + " ", bg = p.codeBg, fg = if (p.mono) null else p.fg)
                }
                out += prefix
            }
            is BulletList, is OrderedList -> {
                var i = (n as? OrderedList)?.startNumber ?: 1
                var item = n.firstChild
                while (item != null) {
                    val bullet = if (item is OrderedListItem) "${i++}. " else "• "
                    val first = prefix + Seg(bullet, fg = p.accent)
                    val indent = prefix + Seg(" ".repeat(bullet.length))
                    val itemOut = mutableListOf<Line>()
                    renderBlocks(item, width, indent, itemOut)
                    if (itemOut.isNotEmpty()) itemOut[0] = first + itemOut[0].drop(indent.size)
                    out += itemOut
                    item = item.next
                }
                if (n.parent !is ListItem) out += prefix
            }
            is BlockQuote -> renderBlocks(n, width, prefix + Seg("│ ", fg = p.dim), out)
            is ThematicBreak -> { out += prefix + Seg("─".repeat(maxOf(3, width - 2)), fg = p.dim); out += prefix }
            else -> {
                val t = n.chars.toString().trim()
                if (t.isNotEmpty()) { out += Draw.wrap(listOf(Seg(t)), width, prefix, prefix); out += prefix }
            }
        }
    }

    private fun inline(n: Node, bold: Boolean = false, italic: Boolean = false): Line {
        val out = mutableListOf<Seg>()
        var c = n.firstChild
        while (c != null) {
            when (c) {
                is Text -> out += Seg(c.chars.toString(), bold = bold, italic = italic)
                is StrongEmphasis -> out += inline(c, true, italic)
                is Emphasis -> out += inline(c, bold, true)
                is Code -> out += Seg(c.text.toString(), bg = p.codeBg, bold = bold)
                is Link -> {
                    links += c.url.toString()
                    out += inline(c, bold, italic).map { it.copy(underline = true, fg = p.accent) }
                }
                is SoftLineBreak -> out += Seg(" ")
                is HardLineBreak -> out += Seg(" ")
                else -> if (c.hasChildren()) out += inline(c, bold, italic) else out += Seg(c.chars.toString(), bold = bold)
            }
            c = c.next
        }
        return out
    }
}

/** Read-only, scrollable, word-wrapped Markdown view with find. */
class MarkdownView(private val palette: () -> Palette) : AbstractInteractableComponent<MarkdownView>() {
    var markdown: String = ""
        set(v) { field = v; cacheWidth = -1; offset = 0; invalidate() }
    private var cache: List<Line> = emptyList()
    private var cacheWidth = -1
    var links: List<String> = emptyList()
        private set
    private var offset = 0
    var query: String? = null
    private var matchRows: List<Int> = emptyList()
    private var matchIndex = -1
    var onOpen: (String?) -> Unit = {}
    var onCopy: (String?) -> Unit = {}
    var onFind: () -> Unit = {}

    fun lines(width: Int): List<Line> {
        if (width != cacheWidth) {
            val r = MarkdownRenderer(palette())
            cache = r.render(markdown, maxOf(10, width - 1))
            links = r.links.toList()
            cacheWidth = width
            query?.let { computeMatches(it) }
        }
        return cache
    }

    private fun computeMatches(q: String) {
        matchRows = cache.indices.filter { cache[it].text().contains(q, ignoreCase = true) }
    }

    fun find(q: String) {
        query = q.ifEmpty { null }
        if (q.isEmpty()) { matchRows = emptyList(); invalidate(); return }
        lines(if (cacheWidth > 0) cacheWidth else size.columns)
        computeMatches(q)
        matchIndex = -1
        next(1)
    }

    fun next(dir: Int) {
        if (matchRows.isEmpty()) return
        matchIndex = Math.floorMod(matchIndex + dir, matchRows.size)
        offset = matchRows[matchIndex]
        invalidate()
    }

    private fun scroll(by: Int) { offset += by; invalidate() }

    override fun handleKeyStroke(k: KeyStroke): Interactable.Result {
        val page = maxOf(1, size.rows - 1)
        val ch = if (k.keyType == KeyType.Character && !k.isCtrlDown && !k.isAltDown) k.character else null
        when {
            k.keyType == KeyType.ArrowUp || ch == 'k' -> scroll(-1)
            k.keyType == KeyType.ArrowDown || ch == 'j' -> scroll(1)
            k.keyType == KeyType.PageUp -> scroll(-page)
            k.keyType == KeyType.PageDown || ch == ' ' -> scroll(page)
            ch == 'g' || k.keyType == KeyType.Home -> { offset = 0; invalidate() }
            ch == 'G' || k.keyType == KeyType.End -> { offset = Int.MAX_VALUE; invalidate() }
            ch == '/' -> onFind()
            ch == 'n' -> next(1)
            ch == 'N' -> next(-1)
            ch == 'o' -> onOpen(links.firstOrNull())
            ch == 'y' -> onCopy(links.firstOrNull())
            else -> return super.handleKeyStroke(k)
        }
        return Interactable.Result.HANDLED
    }

    override fun createDefaultRenderer(): InteractableRenderer<MarkdownView> = object : InteractableRenderer<MarkdownView> {
        override fun getCursorLocation(c: MarkdownView): TerminalPosition? = null
        override fun getPreferredSize(c: MarkdownView) = TerminalSize(40, 10)
        override fun drawComponent(g: TextGUIGraphics, c: MarkdownView) {
            val p = palette()
            Draw.fill(g, p)
            val ls = lines(g.size.columns)
            offset = offset.coerceIn(0, maxOf(0, ls.size - g.size.rows))
            for (r in 0 until g.size.rows) {
                val l = ls.getOrNull(offset + r) ?: break
                val q = query
                val hl = q != null && l.text().contains(q, ignoreCase = true)
                Draw.line(g, r, l, p, if (hl) p.selectionBg else null)
            }
            if (ls.size > g.size.rows) {
                val pct = if (ls.size <= g.size.rows) 100 else (offset + g.size.rows) * 100 / ls.size
                val tag = " ${minOf(100, pct)}% "
                Draw.line(g, g.size.rows - 1, listOf(Seg(tag, fg = p.dim, reverse = true)), p, col0 = g.size.columns - tag.length)
            }
        }
    }
}
