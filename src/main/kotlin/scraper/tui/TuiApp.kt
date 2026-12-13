package scraper.tui

import com.googlecode.lanterna.TerminalSize
import com.googlecode.lanterna.gui2.MultiWindowTextGUI
import com.googlecode.lanterna.gui2.SeparateTextGUIThread
import com.googlecode.lanterna.gui2.TextGUIThread
import com.googlecode.lanterna.screen.Screen
import com.googlecode.lanterna.screen.TerminalScreen
import com.googlecode.lanterna.terminal.DefaultTerminalFactory
import com.googlecode.lanterna.terminal.MouseCaptureMode
import com.googlecode.lanterna.terminal.Terminal
import com.googlecode.lanterna.terminal.ansi.UnixLikeTerminal
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import scraper.core.Result
import scraper.core.Session

private val log = KotlinLogging.logger {}

data class TuiOptions(val namespace: String? = null, val emoji: Boolean = false, val noState: Boolean = false)

/** Lanterna application lifecycle (tui: Terminal requirements). */
class TuiApp(
    private val session: Session,
    private val options: TuiOptions,
    private val terminalFactory: (() -> Terminal)? = null,
) {
    @Volatile var screen: MainScreen? = null
        private set
    @Volatile var gui: MultiWindowTextGUI? = null
        private set
    @Volatile private var lanternaScreen: Screen? = null
    private val started = java.util.concurrent.CountDownLatch(1)

    fun awaitStarted(timeoutMs: Long = 10_000) = started.await(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)

    private fun createTerminal(): Terminal = terminalFactory?.invoke() ?: DefaultTerminalFactory()
        .setForceTextTerminal(true)
        .setMouseCaptureMode(MouseCaptureMode.CLICK_RELEASE_DRAG)
        .setUnixTerminalCtrlCBehaviour(UnixLikeTerminal.CtrlCBehaviour.TRAP)
        .createTerminal()

    /** Runs until the user quits. Returns the process exit code. */
    fun run(): Int {
        if (terminalFactory == null && System.console()?.isTerminal != true) {
            System.err.println("scraper tui requires an interactive terminal")
            return 1
        }
        val scope = CoroutineScope(
            SupervisorJob() + Dispatchers.Default + CoroutineExceptionHandler { _, e -> log.error(e) { "uncaught" } },
        )
        val stateStore = TuiStateStore(session.dirs.tuiState, !options.noState, scope)
        val saved = stateStore.load()

        options.namespace?.let { n ->
            when (val r = session.namespaces.use(n)) {
                is Result.Err -> { System.err.println(r.message); scope.cancel(); session.close(); return 2 }
                is Result.Ok -> stateStore.update { it.copy(lastNamespace = session.namespace) }
            }
        } ?: saved.lastNamespace?.let { if (session.store.exists(it)) session.namespaces.use(it) }

        // Anything printed to stdout/stderr would draw over the screen (and a newline on the last row
        // scrolls it, leaving duplicated rows). Send stray output to a log file instead. The terminal
        // keeps the real stdout it captured when it was created.
        val originalErr = System.err
        val originalOut = System.out
        val strayLog = if (terminalFactory == null) openStrayOutputLog() else null
        strayLog?.let { System.setErr(it) }
        val terminal = createTerminal()
        strayLog?.let { System.setOut(it) }
        val lScreen = TerminalScreen(terminal)
        lanternaScreen = lScreen
        val restore = Thread { runCatching { lScreen.stopScreen() } }
        if (terminalFactory == null) Runtime.getRuntime().addShutdownHook(restore)
        try {
            lScreen.startScreen()
            val textGui = MultiWindowTextGUI(SeparateTextGUIThread.Factory(), lScreen)
            gui = textGui
            val dispatcher = GuiDispatcher(textGui)
            GuiContext.dispatcher = dispatcher
            val main = MainScreen(session, textGui, scope, dispatcher, stateStore, options.emoji)
            screen = main
            textGui.guiThread.setExceptionHandler(object : TextGUIThread.ExceptionHandler {
                override fun onIOException(e: java.io.IOException): Boolean { log.error(e) { "GUI IO error" }; return true }
                override fun onRuntimeException(e: RuntimeException): Boolean {
                    log.error(e) { "unexpected error in handler" }
                    runCatching { main.flash(e.message ?: e.javaClass.simpleName, true) }
                    return false
                }
            })
            textGui.addWindow(main.window)
            main.checkSize(lScreen.terminalSize ?: TerminalSize(80, 24))
            main.refreshAll()
            (textGui.guiThread as SeparateTextGUIThread).start()
            textGui.guiThread.invokeLater { main.window.focusedInteractable = main.input }
            started.countDown()
            main.window.waitUntilClosed()
            (textGui.guiThread as SeparateTextGUIThread).stop()
            return 0
        } finally {
            stateStore.flush()
            scope.cancel()
            runCatching { lScreen.stopScreen() }
            if (terminalFactory == null) runCatching { Runtime.getRuntime().removeShutdownHook(restore) }
            session.close()
            if (strayLog != null) { System.setOut(originalOut); System.setErr(originalErr); strayLog.close() }
            started.countDown()
        }
    }

    private fun openStrayOutputLog(): java.io.PrintStream? = try {
        java.nio.file.Files.createDirectories(session.dirs.logs)
        java.io.PrintStream(
            java.io.FileOutputStream(session.dirs.logs.resolve("tui-output.log").toFile(), true), true, Charsets.UTF_8,
        )
    } catch (e: Exception) {
        log.warn(e) { "could not open stray output log" }
        null
    }

    /** Runs [block] on the GUI thread and waits for it (tests). */
    fun <T> onGui(block: () -> T): T {
        val g = gui ?: error("not started")
        var result: Result<T>? = null
        val latch = java.util.concurrent.CountDownLatch(1)
        var err: Throwable? = null
        g.guiThread.invokeLater {
            try { result = Result.Ok(block()) } catch (e: Throwable) { err = e } finally { latch.countDown() }
        }
        latch.await(5, java.util.concurrent.TimeUnit.SECONDS)
        err?.let { throw it }
        return (result as Result.Ok<T>).value
    }
}
