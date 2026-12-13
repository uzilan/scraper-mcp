package scraper.tui

import com.googlecode.lanterna.SGR
import com.googlecode.lanterna.TerminalTextUtils
import com.googlecode.lanterna.TextColor
import com.googlecode.lanterna.graphics.SimpleTheme
import com.googlecode.lanterna.graphics.Theme
import com.googlecode.lanterna.gui2.TextGUIGraphics

/** A styled run of text. */
data class Seg(
    val text: String,
    val fg: TextColor? = null,
    val bg: TextColor? = null,
    val bold: Boolean = false,
    val dim: Boolean = false,
    val underline: Boolean = false,
    val reverse: Boolean = false,
    val italic: Boolean = false,
)

typealias Line = List<Seg>

fun line(vararg segs: Seg): Line = segs.toList()
fun plain(text: String): Line = listOf(Seg(text))
fun Line.text(): String = joinToString("") { it.text }

/** Theme palette used by the custom components (tui: Display options). */
data class Palette(
    val name: String,
    val fg: TextColor,
    val bg: TextColor,
    val dim: TextColor?,
    val accent: TextColor?,
    val error: TextColor?,
    val warn: TextColor?,
    val ok: TextColor?,
    val selectionFg: TextColor,
    val selectionBg: TextColor,
    val focusSelectionBg: TextColor,
    val codeBg: TextColor?,
    val search: TextColor?,
    val indexPage: TextColor?,
    val indexTree: TextColor?,
    val discover: TextColor?,
    val reindex: TextColor?,
    val mono: Boolean = false,
) {
    val theme: Theme by lazy {
        SimpleTheme.makeTheme(true, fg, bg, fg, if (mono) bg else editableBg(), selectionFg, focusSelectionBg, bg)
    }

    private fun editableBg(): TextColor = if (name == "light") TextColor.RGB(230, 230, 230) else TextColor.RGB(40, 44, 52)

    companion object {
        val DARK = Palette(
            "dark", TextColor.ANSI.WHITE, TextColor.RGB(24, 26, 32), TextColor.RGB(120, 124, 135),
            TextColor.ANSI.CYAN_BRIGHT, TextColor.ANSI.RED_BRIGHT, TextColor.ANSI.YELLOW_BRIGHT, TextColor.ANSI.GREEN_BRIGHT,
            TextColor.ANSI.WHITE_BRIGHT, TextColor.RGB(60, 64, 76), TextColor.RGB(38, 79, 120), TextColor.RGB(45, 48, 58),
            TextColor.ANSI.CYAN_BRIGHT, TextColor.ANSI.GREEN_BRIGHT, TextColor.RGB(255, 170, 60), TextColor.ANSI.MAGENTA_BRIGHT,
            TextColor.ANSI.BLUE_BRIGHT,
        )
        val LIGHT = Palette(
            "light", TextColor.ANSI.BLACK, TextColor.RGB(250, 250, 248), TextColor.RGB(130, 130, 130),
            TextColor.RGB(0, 110, 160), TextColor.RGB(190, 20, 20), TextColor.RGB(160, 110, 0), TextColor.RGB(20, 130, 40),
            TextColor.ANSI.BLACK, TextColor.RGB(215, 220, 230), TextColor.RGB(170, 205, 240), TextColor.RGB(235, 235, 235),
            TextColor.RGB(0, 120, 170), TextColor.RGB(20, 130, 40), TextColor.RGB(200, 110, 0), TextColor.RGB(150, 30, 150),
            TextColor.RGB(30, 80, 200),
        )
        val MONO = Palette(
            "mono", TextColor.ANSI.DEFAULT, TextColor.ANSI.DEFAULT, null, null, null, null, null,
            TextColor.ANSI.DEFAULT, TextColor.ANSI.DEFAULT, TextColor.ANSI.DEFAULT, null, null, null, null, null, null, mono = true,
        )

        /** MONO when NO_COLOR is set (any value), else the saved theme. */
        fun choose(env: (String) -> String?, theme: String?): Palette = when {
            env("NO_COLOR") != null -> MONO
            theme == "light" -> LIGHT
            else -> DARK
        }
    }
}

/** Draws styled lines into Lanterna graphics. */
object Draw {
    fun width(s: String): Int = TerminalTextUtils.getColumnWidth(s)

    fun fit(s: String, w: Int): String {
        if (w <= 0) return ""
        if (width(s) <= w) return s
        if (w == 1) return "…"
        return TerminalTextUtils.fitString(s, w - 1) + "…"
    }

    fun line(g: TextGUIGraphics, row: Int, l: Line, p: Palette, rowBg: TextColor? = null, col0: Int = 0, maxW: Int = g.size.columns) {
        var col = col0
        g.setBackgroundColor(rowBg ?: p.bg)
        g.setForegroundColor(p.fg)
        g.clearModifiers()
        if (rowBg != null || p.mono) {
            g.putString(col0, row, " ".repeat(maxOf(0, maxW - col0)))
        }
        for (s in l) {
            val avail = maxW - col
            if (avail <= 0) break
            val t = if (width(s.text) > avail) fit(s.text, avail) else s.text
            g.clearModifiers()
            g.setForegroundColor(s.fg ?: (if (s.dim) p.dim else null) ?: p.fg)
            g.setBackgroundColor(s.bg ?: rowBg ?: p.bg)
            val mods = mutableListOf<SGR>()
            if (s.bold) mods += SGR.BOLD
            if (s.underline) mods += SGR.UNDERLINE
            if (s.italic) mods += SGR.ITALIC
            if (s.reverse || (p.mono && s.bg != null)) mods += SGR.REVERSE
            if (mods.isNotEmpty()) g.enableModifiers(*mods.toTypedArray())
            g.putString(col, row, t)
            col += width(t)
        }
        g.clearModifiers()
    }

    fun title(g: TextGUIGraphics, row: Int, title: String, p: Palette, focused: Boolean) {
        val w = g.size.columns
        val head = "─ $title "
        val l = listOf(
            Seg(head, fg = if (focused) p.accent else p.dim, bold = focused),
            Seg("─".repeat(maxOf(0, w - width(head))), fg = p.dim),
        )
        line(g, row, l, p)
    }

    fun fill(g: TextGUIGraphics, p: Palette) {
        g.setBackgroundColor(p.bg)
        g.setForegroundColor(p.fg)
        g.fill(' ')
    }

    /** Word-wraps styled segments to [width] columns. */
    fun wrap(segs: Line, width: Int, indent: Line = emptyList(), firstPrefix: Line = emptyList()): List<Line> {
        if (width <= 4) return listOf(firstPrefix + segs)
        val out = mutableListOf<Line>()
        var cur = firstPrefix.toMutableList()
        var curW = firstPrefix.sumOf { width(it.text) }
        val indentW = indent.sumOf { width(it.text) }
        fun newLine() { out += cur; cur = indent.toMutableList(); curW = indentW }
        for (s in segs) {
            for (part in s.text.split(Regex("(?<= )"))) {
                if (part.isEmpty()) continue
                var word = part
                val ww = width(word)
                if (curW + ww > width && curW > indentW) {
                    newLine()
                    word = word.trimStart()
                }
                while (width(word) > width - curW && width - curW > 0) {
                    val take = TerminalTextUtils.fitString(word, width - curW)
                    cur += s.copy(text = take); newLine()
                    word = word.substring(take.length)
                }
                if (word.isNotEmpty()) { cur += s.copy(text = word); curW += width(word) }
            }
        }
        if (cur.isNotEmpty() || out.isEmpty()) out += cur
        return out
    }
}

object Spinner {
    private val FRAMES = listOf("⠋", "⠙", "⠹", "⠸", "⠼", "⠴", "⠦", "⠧", "⠇", "⠏")
    fun frame(nowMs: Long = System.currentTimeMillis()): String = FRAMES[((nowMs / 100) % FRAMES.size).toInt()]
}

object Icons {
    fun forFile(name: String, emoji: Boolean, isApi: Boolean = false): String {
        val ext = name.substringAfterLast('.', "").lowercase()
        if (isApi) return if (emoji) "🔌" else "[api]"
        return when (ext) {
            "pdf" -> if (emoji) "📕" else "[pdf]"
            "docx", "doc" -> if (emoji) "📘" else "[doc]"
            "xlsx" -> if (emoji) "📗" else "[xls]"
            "json", "yaml", "yml" -> if (emoji) "🧩" else "[api]"
            else -> if (emoji) "📄" else "[txt]"
        }
    }
}

fun humanSize(bytes: Long): String = when {
    bytes < 1024 -> "${bytes}B"
    bytes < 1024 * 1024 -> "${(bytes + 512) / 1024}KB"
    else -> "%.1fMB".format(bytes / 1024.0 / 1024.0)
}
