package scraper.tui

import com.googlecode.lanterna.TerminalSize
import com.googlecode.lanterna.gui2.ActionListBox
import com.googlecode.lanterna.gui2.Button
import com.googlecode.lanterna.gui2.Direction
import com.googlecode.lanterna.gui2.EmptySpace
import com.googlecode.lanterna.gui2.Label
import com.googlecode.lanterna.gui2.LinearLayout
import com.googlecode.lanterna.gui2.Panel
import com.googlecode.lanterna.gui2.TextBox
import com.googlecode.lanterna.gui2.Window
import com.googlecode.lanterna.gui2.WindowBasedTextGUI
import com.googlecode.lanterna.gui2.dialogs.DialogWindow
import com.googlecode.lanterna.gui2.dialogs.FileDialogBuilder
import com.googlecode.lanterna.input.KeyStroke
import com.googlecode.lanterna.input.KeyType
import scraper.core.files.FileText
import java.io.File
import java.nio.file.Path

/** Yes/No confirmation; `No` has default focus, escape = No. */
class ConfirmDialog(title: String, text: String) : DialogWindow(title) {
    private var result = false

    init {
        val panel = Panel(LinearLayout(Direction.VERTICAL))
        text.lines().forEach { panel.addComponent(Label(it)) }
        panel.addComponent(EmptySpace(TerminalSize(1, 1)))
        val buttons = Panel(LinearLayout(Direction.HORIZONTAL))
        val no = Button("No") { result = false; close() }
        buttons.addComponent(no)
        buttons.addComponent(Button("Yes") { result = true; close() })
        panel.addComponent(buttons)
        component = panel
        setHints(listOf(Window.Hint.MODAL, Window.Hint.CENTERED))
        focusedInteractable = no
    }

    override fun handleInput(key: KeyStroke): Boolean {
        if (key.keyType == KeyType.Escape) { result = false; close(); return true }
        return super.handleInput(key)
    }

    fun show(gui: WindowBasedTextGUI): Boolean { showDialog(gui); return result }
}

/** Single-line input; enter submits, escape cancels; validator errors shown inline and block OK. */
class InputDialog(
    title: String,
    description: String,
    initial: String,
    private val validate: (String) -> String?,
) : DialogWindow(title) {
    private val box = TextBox(TerminalSize(44, 1), initial)
    private val error = Label("")
    private var result: String? = null

    init {
        val p = Panel(LinearLayout(Direction.VERTICAL))
        p.addComponent(Label(description))
        p.addComponent(box)
        p.addComponent(error)
        val buttons = Panel(LinearLayout(Direction.HORIZONTAL))
        buttons.addComponent(Button("OK") { ok() })
        buttons.addComponent(Button("Cancel") { close() })
        p.addComponent(buttons)
        component = p
        setHints(listOf(Window.Hint.MODAL, Window.Hint.CENTERED))
        focusedInteractable = box
    }

    private fun ok() {
        val msg = validate(box.text)
        if (msg != null) {
            error.text = msg
            error.foregroundColor = com.googlecode.lanterna.TextColor.ANSI.RED_BRIGHT
            return
        }
        result = box.text
        close()
    }

    override fun handleInput(key: KeyStroke): Boolean {
        if (key.keyType == KeyType.Escape) { close(); return true }
        if (key.keyType == KeyType.Enter && focusedInteractable === box) { ok(); return true }
        return super.handleInput(key)
    }

    fun show(gui: WindowBasedTextGUI): String? { showDialog(gui); return result }
}

object Dialogs {
    fun confirm(gui: WindowBasedTextGUI, title: String, text: String) = ConfirmDialog(title, text).show(gui)

    fun input(gui: WindowBasedTextGUI, title: String, description: String, initial: String = "", validate: (String) -> String? = { null }): String? =
        InputDialog(title, description, initial, validate).show(gui)

    fun message(gui: WindowBasedTextGUI, title: String, text: String) {
        val w = object : DialogWindow(title) {
            init {
                val p = Panel(LinearLayout(Direction.VERTICAL))
                text.lines().forEach { p.addComponent(Label(it)) }
                p.addComponent(EmptySpace(TerminalSize(1, 1)))
                p.addComponent(Button("Close") { close() })
                component = p
                setHints(listOf(Window.Hint.MODAL, Window.Hint.CENTERED))
            }

            override fun handleInput(key: KeyStroke): Boolean {
                if (key.keyType == KeyType.Escape) { close(); return true }
                return super.handleInput(key)
            }
        }
        w.showDialog(gui)
    }
}

/** Parses pasted/typed paths: one per line, `~` expanded, quotes and backslash escapes removed. */
object PathInput {
    fun parse(text: String): List<Path> = text.lines().map { it.trim() }.filter { it.isNotEmpty() }.flatMap { line ->
        splitLine(line).map { expand(it) }
    }

    private fun splitLine(line: String): List<String> {
        val out = mutableListOf<String>()
        val cur = StringBuilder()
        var quote: Char? = null
        var i = 0
        while (i < line.length) {
            val c = line[i]
            when {
                quote != null && c == quote -> quote = null
                quote == null && (c == '\'' || c == '"') -> quote = c
                quote != '\'' && c == '\\' && i + 1 < line.length -> { cur.append(line[i + 1]); i++ }
                quote == null && c == ' ' -> { if (cur.isNotEmpty()) { out += cur.toString(); cur.clear() } }
                else -> cur.append(c)
            }
            i++
        }
        if (cur.isNotEmpty()) out += cur.toString()
        // A line without quotes/escapes that contains spaces is most likely one path typed by hand.
        if (out.size > 1 && '\\' !in line && '\'' !in line && '"' !in line && File(line).exists()) return listOf(line)
        return out
    }

    private fun expand(p: String): Path =
        Path.of(if (p == "~" || p.startsWith("~/")) System.getProperty("user.home") + p.drop(1) else p)
}

/** Upload dialog (tui: Documents pane). [upload] is invoked off the GUI thread by the caller. */
class UploadDialog(
    private val palette: () -> Palette,
    private val onUpload: (List<Path>, (Int, String, Boolean?) -> Unit) -> Unit,
) : DialogWindow("Upload documents") {
    val paths = TextBox(TerminalSize(70, 5), TextBox.Style.MULTI_LINE)
    private val status = Panel(LinearLayout(Direction.VERTICAL))
    private val statusLabels = mutableListOf<Label>()

    init {
        val p = Panel(LinearLayout(Direction.VERTICAL))
        p.addComponent(Label("Paths, one per line (type, paste, or drag & drop files):"))
        p.addComponent(paths)
        p.addComponent(Label("Supported: " + FileText.SUPPORTED.joinToString(" ") { ".$it" }))
        val buttons = Panel(LinearLayout(Direction.HORIZONTAL))
        buttons.addComponent(Button("Browse…") { browse() })
        buttons.addComponent(Button("Upload") { startUpload() })
        buttons.addComponent(Button("Close") { close() })
        p.addComponent(buttons)
        p.addComponent(status)
        component = p
        setHints(listOf(Window.Hint.MODAL, Window.Hint.CENTERED))
    }

    private fun browse() {
        val gui = textGUI ?: return
        val f = FileDialogBuilder().setTitle("Add file").setActionLabel("Add").build().showDialog(gui) ?: return
        val ext = f.extension.lowercase()
        if (ext !in FileText.SUPPORTED) setStatus(-1, "Not a supported type: ${f.name}", false)
        paths.text = (paths.text.trimEnd() + "\n" + f.absolutePath).trim()
    }

    private fun startUpload() {
        val files = PathInput.parse(paths.text)
        if (files.isEmpty()) return
        status.removeAllComponents(); statusLabels.clear()
        files.forEach { f ->
            val l = Label("… indexing ${f.fileName}")
            statusLabels += l; status.addComponent(l)
        }
        onUpload(files) { i, text, ok -> setStatus(i, text, ok) }
    }

    /** Updates status line [i] (or appends when -1). ok: true = success, false = error, null = in progress. */
    fun setStatus(i: Int, text: String, ok: Boolean?) {
        val p = palette()
        val label = statusLabels.getOrNull(i) ?: Label("").also { statusLabels += it; status.addComponent(it) }
        label.text = when (ok) { true -> "✓ $text"; false -> text; null -> "… $text" }
        label.foregroundColor = when (ok) { false -> p.error ?: p.fg; else -> p.fg }
    }

    override fun handleInput(key: KeyStroke): Boolean {
        if (key.keyType == KeyType.Escape) { close(); return true }
        return super.handleInput(key)
    }
}

/** Fuzzy-filtered action list (ctrl+p). */
class CommandPalette(private val actions: List<Pair<String, () -> Unit>>) : DialogWindow("Command palette") {
    private val filter = TextBox(TerminalSize(50, 1))
    private val list = ActionListBox(TerminalSize(50, 12))
    private var visible: List<Pair<String, () -> Unit>> = actions

    init {
        val p = Panel(LinearLayout(Direction.VERTICAL))
        p.addComponent(filter)
        p.addComponent(list)
        component = p
        setHints(listOf(Window.Hint.MODAL, Window.Hint.CENTERED))
        filter.setTextChangeListener { text, _ -> refill(text) }
        refill("")
    }

    private fun refill(q: String) {
        visible = actions.filter { fuzzy(q, it.first) }
        list.clearItems()
        visible.forEach { (label, action) -> list.addItem(label) { close(); action() } }
    }

    override fun handleInput(key: KeyStroke): Boolean {
        if (key.keyType == KeyType.Escape) { close(); return true }
        if (key.keyType == KeyType.Enter && focusedInteractable == filter) {
            visible.firstOrNull()?.let { close(); it.second() }
            return true
        }
        return super.handleInput(key)
    }

    companion object {
        fun fuzzy(q: String, s: String): Boolean {
            var i = 0
            val ql = q.lowercase(); val sl = s.lowercase()
            for (c in sl) if (i < ql.length && ql[i] == c) i++
            return i == ql.length
        }
    }
}
