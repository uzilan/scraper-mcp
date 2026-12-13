package scraper.tui

import java.awt.Desktop
import java.io.File
import java.net.URI

/** Opening URLs/files externally and copying to the clipboard (tui: Indexed Pages pane, Viewer). */
object SystemOps {
    private val os = System.getProperty("os.name").lowercase()
    private val isMac = "mac" in os

    private fun has(cmd: String): Boolean =
        System.getenv("PATH").orEmpty().split(File.pathSeparator).any { File(it, cmd).canExecute() }

    /** Opens a URL or file path; returns an error message or null. */
    fun open(target: String): String? = try {
        val cmd = when {
            isMac -> listOf("open", target)
            has("xdg-open") -> listOf("xdg-open", target)
            else -> null
        }
        if (cmd != null) {
            ProcessBuilder(cmd).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start()
            null
        } else if (Desktop.isDesktopSupported()) {
            if (target.startsWith("http")) Desktop.getDesktop().browse(URI(target)) else Desktop.getDesktop().open(File(target))
            null
        } else "No way to open $target"
    } catch (e: Exception) {
        "Could not open $target: ${e.message}"
    }

    /** Copies text to the clipboard; returns a status message. */
    fun copy(text: String): String {
        val cmd = when {
            isMac && has("pbcopy") -> listOf("pbcopy")
            has("wl-copy") -> listOf("wl-copy")
            has("xclip") -> listOf("xclip", "-selection", "clipboard")
            else -> return "No clipboard tool found"
        }
        return try {
            val p = ProcessBuilder(cmd).redirectOutput(ProcessBuilder.Redirect.DISCARD).start()
            p.outputStream.use { it.write(text.toByteArray()) }
            p.waitFor()
            "Copied $text"
        } catch (e: Exception) {
            "No clipboard tool found"
        }
    }
}
