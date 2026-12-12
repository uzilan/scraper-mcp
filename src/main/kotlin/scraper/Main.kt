package scraper

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.core.main
import com.github.ajalt.clikt.core.subcommands
import com.github.ajalt.clikt.parameters.groups.OptionGroup
import com.github.ajalt.clikt.parameters.groups.provideDelegate
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.options.versionOption
import com.github.ajalt.clikt.parameters.types.choice
import com.github.ajalt.clikt.parameters.types.long
import kotlinx.coroutines.flow.MutableStateFlow
import scraper.core.render.BrowserLocator
import scraper.core.render.ChromeRenderer
import scraper.core.render.RenderMode
import scraper.core.render.RendererStatus
import kotlinx.coroutines.runBlocking
import scraper.core.DataDirs
import scraper.core.Session
import scraper.core.embed.OnnxMiniLmEmbedder
import scraper.core.fetch.Fetcher
import scraper.core.fetch.RateLimiter
import scraper.core.store.LuceneVectorStore
import scraper.mcp.runStdio
import scraper.tui.TuiApp
import scraper.tui.TuiOptions
import java.io.PrintStream
import java.nio.file.Files

class CommonOptions : OptionGroup() {
    val dataDir by option("--data-dir", help = "Data directory (index, uploads, models, logs, state)")
    val requestIntervalMs by option("--request-interval-ms", help = "Minimum ms between requests per origin (default 1000, min 100)").long()
    val render by option("--render", help = "Default JavaScript rendering: never, auto or always (default never)")
        .choice("never", "auto", "always")
    val chrome by option("--chrome", help = "Browser executable used for rendering")
}

class TuiFlags : OptionGroup() {
    val namespace by option("--namespace", help = "Activate this namespace on start")
    val emoji by option("--emoji", help = "Use emoji icons").flag()
    val noState by option("--no-state", help = "Neither read nor write tui_state.json").flag()
}

fun buildSession(dirs: DataDirs, common: CommonOptions): Session {
    val store = LuceneVectorStore(dirs.index)
    val fetcher = Fetcher(rateLimiter = RateLimiter.fromEnv(common.requestIntervalMs))
    val renderStatus = MutableStateFlow<RendererStatus>(RendererStatus.Idle)
    val renderer = ChromeRenderer(BrowserLocator(dirs.browsers, common.chrome, renderStatus), fetcher, renderStatus)
    return Session(dirs, store, OnnxMiniLmEmbedder(dirs.models), fetcher, renderer, RenderMode.fromEnv(common.render))
}

private fun prepareLogging(dirs: DataDirs, mcp: Boolean) {
    Files.createDirectories(dirs.logs)
    System.setProperty("scraper.logDir", dirs.logs.toString())
    if (mcp) System.setProperty("logback.configurationFile", "logback-mcp.xml")
    bridgeJulToSlf4j()
}

/**
 * Lucene (and other JDK-logging users) write to stderr through java.util.logging by default,
 * which draws over the TUI and pollutes MCP stderr. Route it through SLF4J/logback instead.
 */
fun bridgeJulToSlf4j() {
    org.slf4j.bridge.SLF4JBridgeHandler.removeHandlersForRootLogger()
    org.slf4j.bridge.SLF4JBridgeHandler.install()
}

private fun runTui(common: CommonOptions, flags: TuiFlags) {
    val dirs = DataDirs.resolve(common.dataDir)
    prepareLogging(dirs, mcp = false)
    val session = buildSession(dirs, common)
    val code = TuiApp(session, TuiOptions(flags.namespace, flags.emoji, flags.noState)).run()
    if (code != 0) throw ProgramResult(code)
}

class Root : CliktCommand(name = "scraper") {
    private val common by CommonOptions()
    private val flags by TuiFlags()
    override val invokeWithoutSubcommand = true
    override fun help(context: Context) = "Scraper MCP: index documentation sites and files for semantic search."

    init {
        versionOption(BuildInfo.VERSION, names = setOf("--version"))
    }

    override fun run() {
        if (currentContext.invokedSubcommand == null) runTui(common, flags)
    }
}

class Tui : CliktCommand(name = "tui") {
    private val common by CommonOptions()
    private val flags by TuiFlags()
    override fun help(context: Context) = "Run the terminal user interface (default)."
    override fun run() = runTui(common, flags)
}

class Mcp : CliktCommand(name = "mcp") {
    private val common by CommonOptions()
    override fun help(context: Context) = "Run the MCP stdio server."
    override fun run() {
        // Only the MCP transport may write to stdout.
        val protocolOut = System.out
        System.setOut(PrintStream(System.err, true))
        val dirs = DataDirs.resolve(common.dataDir)
        prepareLogging(dirs, mcp = true)
        val session = buildSession(dirs, common)
        Runtime.getRuntime().addShutdownHook(Thread { session.close() })
        runBlocking { runStdio(session, protocolOut) }
    }
}

fun main(args: Array<String>) {
    // kotlin-logging prints a banner to stdout on first use; in the TUI that line scrolls the screen.
    io.github.oshai.kotlinlogging.KotlinLoggingConfiguration.logStartupMessage = false
    Root().subcommands(Tui(), Mcp()).main(args)
}
