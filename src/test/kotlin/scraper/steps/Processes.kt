package scraper.steps

import java.io.File
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** Runs other processes for the cli and mcp-server features. */
object Processes {
    val java: String = Path.of(System.getProperty("java.home"), "bin", "java").toString()
    val classpath: String = System.getProperty("java.class.path")
    val jvmFlags: List<String> = System.getProperty("scraper.jvmFlags").orEmpty().split(" ").filter { it.isNotBlank() }
    val startScript: String = System.getProperty("scraper.startScript") ?: error("scraper.startScript not set (run through Gradle)")

    class Run(val exitCode: Int, val stdout: String, val stderr: String)

    /** A JVM running [mainClass] from the test classpath with the launcher's flags. */
    fun jvm(mainClass: String, vararg args: String): List<String> = listOf(java) + jvmFlags + listOf("-cp", classpath, mainClass) + args

    fun run(command: List<String>, dir: Path? = null, env: Map<String, String>? = null, timeoutS: Long = 60): Run {
        val pb = ProcessBuilder(command).redirectInput(ProcessBuilder.Redirect.from(File("/dev/null")))
        dir?.let { pb.directory(it.toFile()) }
        env?.let { pb.environment().clear(); pb.environment().putAll(it) }
        val p = pb.start()
        val out = StringBuilder(); val err = StringBuilder()
        val t1 = thread { out.append(p.inputStream.bufferedReader().readText()) }
        val t2 = thread { err.append(p.errorStream.bufferedReader().readText()) }
        if (!p.waitFor(timeoutS, TimeUnit.SECONDS)) { p.destroyForcibly(); error("process timed out: $command") }
        t1.join(); t2.join()
        return Run(p.exitValue(), out.toString(), err.toString())
    }
}
