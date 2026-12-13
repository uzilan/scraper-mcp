package scraper.steps

import scraper.FakeRenderer
import scraper.Routes
import scraper.TestSession
import scraper.core.Result
import scraper.core.files.ReindexReport
import java.nio.file.Files
import java.nio.file.Path

/**
 * Per-scenario state shared by all step classes (injected by cucumber-picocontainer).
 * The session is created on first use, so Given steps can configure routes, the renderer
 * or on-disk storage before it exists.
 */
class World {
    val dataDir: Path = Files.createTempDirectory("scraper-cucumber")
    val routes = Routes()
    val renderer = FakeRenderer()
    var inMemory = false

    private var session: TestSession? = null
    val t: TestSession get() = session ?: TestSession(dataDir, routes, inMemory = inMemory, renderer = renderer).also { session = it }

    /** Other sessions on the same data directory, standing in for other processes. */
    val others = mutableListOf<TestSession>()

    fun otherProcess(): TestSession = TestSession(dataDir, Routes(), inMemory = false).also { others += it }

    /** Text of the last operation's result (value or error message). */
    var result: String? = null

    fun record(r: Result<*>) {
        result = when (r) {
            is Result.Ok -> when (val v = r.value) {
                is ReindexReport -> v.text
                else -> v.toString()
            }
            is Result.Err -> r.message
        }
    }

    val ns: String get() = t.session.namespace ?: error("no active namespace")

    /** A paragraph of about 120 cl100k tokens, so each one becomes its own 200-token chunk. */
    fun paragraph(topic: String, i: Int): String {
        val words = mutableListOf("part$i")
        while (scraper.core.parse.Chunker.countTokens(words.joinToString(" ")) < 120) words += topic.split(" ")
        return words.joinToString(" ")
    }

    fun paragraphs(n: Int, topic: String) = (1..n).joinToString("\n\n") { paragraph(topic, it) }

    fun close() {
        others.forEach { it.session.close() }
        session?.session?.close()
        dataDir.toFile().deleteRecursively()
    }
}
