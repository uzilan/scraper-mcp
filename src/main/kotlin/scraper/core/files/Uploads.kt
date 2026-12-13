package scraper.core.files

import java.nio.file.InvalidPathException
import java.nio.file.Path

object Uploads {
    /** Sanitizes [name] to its last path component and resolves it under [nsDir]; null if invalid (document-upload: Upload storage). */
    fun resolve(nsDir: Path, name: String): Path? {
        val last = try {
            Path.of(name.trim()).fileName?.toString()
        } catch (_: InvalidPathException) {
            null
        } ?: return null
        if (last.isEmpty() || last == "." || last == "..") return null
        val base = nsDir.toAbsolutePath().normalize()
        val target = base.resolve(last).normalize()
        if (target.parent != base) return null
        return target
    }

    fun sourceUrl(ns: String, filename: String) = "file://$ns/$filename"
}
