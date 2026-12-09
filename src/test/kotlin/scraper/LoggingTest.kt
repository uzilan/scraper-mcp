package scraper

import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.util.logging.Logger
import kotlin.test.Test
import kotlin.test.assertEquals

class LoggingTest {
    @Test fun `java util logging does not write to stderr once bridged`() {
        val captured = ByteArrayOutputStream()
        val original = System.err
        System.setErr(PrintStream(captured, true))
        try {
            // JUL's default ConsoleHandler binds System.err when created; re-create the root handlers now.
            java.util.logging.LogManager.getLogManager().readConfiguration()
            bridgeJulToSlf4j()
            Logger.getLogger("org.apache.lucene.test").info("Java vector incubator API enabled")
        } finally {
            System.setErr(original)
        }
        assertEquals("", captured.toString())
    }
}
