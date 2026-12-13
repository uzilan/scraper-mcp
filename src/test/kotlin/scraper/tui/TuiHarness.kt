package scraper.tui

import com.googlecode.lanterna.TerminalSize
import com.googlecode.lanterna.input.KeyStroke
import com.googlecode.lanterna.input.KeyType
import com.googlecode.lanterna.terminal.virtual.DefaultVirtualTerminal
import scraper.TestSession
import java.nio.file.Path
import kotlin.concurrent.thread
import kotlin.test.fail

class RecordingTerminal(size: TerminalSize) : DefaultVirtualTerminal(size) {
    @Volatile var exitedPrivateMode = false
    override fun exitPrivateMode() { exitedPrivateMode = true; super.exitPrivateMode() }
}

/** Drives the real TUI on a virtual terminal. */
class TuiHarness(dir: Path, cols: Int = 120, rows: Int = 40, val t: TestSession = TestSession(dir)) : AutoCloseable {
    val vt = RecordingTerminal(TerminalSize(cols, rows))
    val app = TuiApp(t.session, TuiOptions(noState = true), { vt })
    @Volatile var exitCode: Int? = null
    private val runner = thread(name = "tui-test") { exitCode = app.run() }
    val screen: MainScreen get() = app.screen!!

    init {
        if (!app.awaitStarted()) fail("TUI did not start")
        idle()
    }

    fun text(): String {
        val size = vt.terminalSize
        return (0 until size.rows).joinToString("\n") { r ->
            (0 until size.columns).joinToString("") { c -> vt.getBufferCharacter(c, r).characterString }
        }
    }

    fun key(type: KeyType, ctrl: Boolean = false, alt: Boolean = false, shift: Boolean = false) {
        vt.addInput(KeyStroke(type, ctrl, alt, shift)); idle()
    }

    fun ch(c: Char, ctrl: Boolean = false, alt: Boolean = false) { vt.addInput(KeyStroke(c, ctrl, alt)); idle() }
    fun type(s: String) { s.forEach { vt.addInput(KeyStroke(it, false, false)) }; idle() }
    fun enter() = key(KeyType.Enter)
    fun esc() = key(KeyType.Escape)

    /** Lets the GUI thread drain input and repaint. */
    fun idle(ms: Long = 120) = Thread.sleep(ms)

    /** Generous default: the first TUI start in a fresh JVM can take several seconds on a slow CI runner. */
    fun waitFor(timeoutMs: Long = 15_000, cond: (String) -> Boolean): String {
        val end = System.currentTimeMillis() + timeoutMs
        var last = ""
        while (System.currentTimeMillis() < end) {
            last = text()
            if (cond(last)) return last
            Thread.sleep(50)
        }
        fail("condition not met; screen:\n$last")
    }

    fun waitForText(s: String, timeoutMs: Long = 15_000) = waitFor(timeoutMs) { it.contains(s) }

    fun <T> gui(block: MainScreen.() -> T): T = app.onGui { screen.block() }

    fun focus(sel: MainScreen.() -> com.googlecode.lanterna.gui2.Interactable) { gui { window.focusedInteractable = sel() }; idle() }

    override fun close() {
        if (runner.isAlive) {
            runCatching { gui { if (!isOperationRunning) quit() else { window.close() } } }
            runner.join(5000)
        }
    }
}
