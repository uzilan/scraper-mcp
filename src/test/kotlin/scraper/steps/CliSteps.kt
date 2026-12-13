package scraper.steps

import com.googlecode.lanterna.TerminalSize
import com.googlecode.lanterna.terminal.virtual.DefaultVirtualTerminal
import io.cucumber.java.en.Given
import io.cucumber.java.en.Then
import io.cucumber.java.en.When
import scraper.core.fetch.RateLimiter
import scraper.tui.TuiApp
import scraper.tui.TuiOptions
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Steps for features/cli.feature. */
class CliSteps(private val w: World) {
    private var run: Processes.Run? = null
    private var tuiExit: Int? = null
    private var stderr = ""
    private var env: MutableMap<String, String> = mutableMapOf("PATH" to System.getenv("PATH").orEmpty(), "HOME" to w.dataDir.toString())
    private var javaHome: Path? = null

    @When("{string} is run with no arguments and no terminal")
    fun runNoArgs(@Suppress("UNUSED_PARAMETER") name: String) {
        val cwd = w.dataDir.resolve("cwd").createDirectories()
        run = Processes.run(Processes.jvm("scraper.MainKt"), dir = cwd).also { stderr = it.stderr }
    }

    @When("the TUI is started with --namespace {string}")
    fun tuiWithNamespace(ns: String) {
        val captured = ByteArrayOutputStream()
        val original = System.err
        System.setErr(PrintStream(captured, true))
        try {
            tuiExit = TuiApp(w.t.session, TuiOptions(namespace = ns, noState = true), { DefaultVirtualTerminal(TerminalSize(120, 40)) }).run()
        } finally {
            System.setErr(original)
        }
        stderr = captured.toString()
    }

    @Then("the TUI exits with code {int}")
    fun tuiExits(code: Int) = assertEquals(code, tuiExit)

    @Then("it exits with code {int}")
    fun exits(code: Int) = assertEquals(code, run!!.exitCode, "stderr: ${run!!.stderr}")

    @Then("it prints {string} to stderr")
    fun printsToStderr(message: String) {
        val expected = message.replace("{JAVA_HOME}", javaHome?.toString().orEmpty())
        assertTrue(expected in stderr, "stderr was <$stderr>")
    }

    @Then("it prints nothing to stdout")
    fun nothingOnStdout() = assertEquals("", run!!.stdout)

    private var interval = 0L

    @When("the request interval is set to {int} ms")
    fun setInterval(ms: Int) { interval = RateLimiter.fromEnv(ms.toLong()).intervalMs }

    @Then("the effective request interval is {int} ms")
    fun effectiveInterval(ms: Int) = assertEquals(ms.toLong(), interval)

    // ---------- launcher ----------

    /** A PATH with every system command except java, so the launcher finds no Java (macOS ships a /usr/bin/java stub). */
    @Given("JAVA_HOME is unset and no java is on PATH")
    fun noJava() {
        val bin = w.dataDir.resolve("bin-without-java").createDirectories()
        for (dir in listOf("/bin", "/usr/bin", "/usr/sbin", "/sbin")) {
            File(dir).listFiles().orEmpty()
                .filter { it.canExecute() && !it.name.startsWith("java") && !Files.exists(bin.resolve(it.name)) }
                .forEach { Files.createSymbolicLink(bin.resolve(it.name), it.toPath()) }
        }
        env["PATH"] = bin.toString()
    }

    @Given("JAVA_HOME points to a directory without bin\\/java")
    fun badJavaHome() {
        javaHome = w.dataDir.resolve("empty-jdk").createDirectories()
        env["JAVA_HOME"] = javaHome.toString()
    }

    @Given("JAVA_HOME points to a Java {int}")
    fun oldJava(major: Int) {
        javaHome = w.dataDir.resolve("jdk$major")
        val java = javaHome!!.resolve("bin").createDirectories().resolve("java")
        java.writeText("#!/bin/sh\necho 'openjdk version \"$major.0.2\" 2024-01-16' >&2\n")
        java.toFile().setExecutable(true)
        env["JAVA_HOME"] = javaHome.toString()
    }

    @When("the launcher is run with {string}")
    fun runLauncher(arg: String) {
        run = Processes.run(listOf("/bin/sh", Processes.startScript, arg), env = env).also { stderr = it.stderr }
    }

    // ---------- JVM flags ----------

    @When("a JVM with the launcher's flags loads ONNX Runtime and runs a Lucene vector search")
    fun probe() {
        assertTrue(Processes.jvmFlags.isNotEmpty(), "launcher flags not passed to the tests")
        run = Processes.run(Processes.jvm("scraper.steps.JvmWarningsProbeKt")).also { stderr = it.stderr }
        assertEquals(0, run!!.exitCode, run!!.stderr)
        assertTrue("probe ok" in run!!.stdout)
    }

    @Then("it prints no native-access warning")
    fun noNativeAccessWarning() {
        assertFalse("restricted method" in stderr, stderr)
        assertFalse("enable-native-access" in stderr, stderr)
    }

    @Then("it prints no Lucene vector-module warning")
    fun noVectorWarning() = assertFalse("vector incubator module is not readable" in stderr, stderr)
}
