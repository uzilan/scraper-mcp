package scraper.core.files

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import scraper.core.Messages
import scraper.core.Result
import scraper.core.Session
import scraper.core.UserError
import scraper.core.catching
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64
import kotlin.coroutines.cancellation.CancellationException
import kotlin.io.path.exists
import kotlin.io.path.fileSize
import kotlin.io.path.isRegularFile
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name

@Serializable
data class DocumentInfo(
    val name: String,
    val size: Long,
    @SerialName("content_type") val contentType: String,
    val indexed: Boolean,
)

/** One line per file plus summary, for the TUI. */
data class ReindexReport(val lines: List<Result<String>>, val ok: Int, val total: Int, val text: String)

/** Upload storage, file indexing, list/delete, re-index (document-upload spec). */
class Documents(private val session: Session) {
    private val store get() = session.store

    private fun dir(ns: String): Path = session.dirs.uploads(ns)

    suspend fun uploadBase64(filename: String, contentB64: String): Result<String> {
        val bytes = try {
            Base64.getDecoder().decode(contentB64.filterNot { it.isWhitespace() })
        } catch (_: IllegalArgumentException) {
            return Result.Err(Messages.INVALID_BASE64)
        }
        return upload(filename, bytes)
    }

    suspend fun upload(filename: String, bytes: ByteArray): Result<String> = catching {
        val ns = session.requireNamespace()
        val target = Uploads.resolve(dir(ns), filename) ?: throw UserError(Messages.invalidFilename(filename))
        withContext(Dispatchers.IO) {
            Files.createDirectories(target.parent)
            Files.write(target, bytes)
        }
        when (val r = indexFile(ns, target)) {
            is Result.Ok -> r.value
            is Result.Err -> {
                withContext(Dispatchers.IO) { Files.deleteIfExists(target) }
                throw UserError(r.message)
            }
        }
    }

    /** Copies a local file into uploads and indexes it (TUI upload dialog). */
    suspend fun uploadPath(source: Path): Result<String> {
        if (!source.isRegularFile()) return Result.Err(Messages.fileNotFound(source.toString()))
        val bytes = withContext(Dispatchers.IO) { Files.readAllBytes(source) }
        return upload(source.name, bytes)
    }

    /** Indexes a stored file. Never deletes it. */
    private suspend fun indexFile(ns: String, file: Path): Result<String> {
        val name = file.name
        val url = Uploads.sourceUrl(ns, name)
        val extracted = try {
            withContext(Dispatchers.IO) { FileText.extract(file) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return Result.Err(Messages.failedToRead(name, e.message ?: e.javaClass.simpleName))
        }
        val indexer = session.indexer
        return when (extracted) {
            is Extracted.Rejected -> Result.Err(extracted.message)
            is Extracted.Spec -> {
                val recs = indexer.specRecords(url, extracted.spec)
                if (store.replaceSource(ns, url, recs)) Result.Ok(Messages.indexedOperations(recs.size, name))
                else Result.Err(Messages.noContent(name))
            }
            is Extracted.Text -> {
                val c = indexer.contentRecords(url, extracted.text)
                if (store.replaceSource(ns, url, c.records)) Result.Ok(Messages.indexed(c.operations, c.chunks, name))
                else Result.Err(Messages.noContent(name))
            }
        }
    }

    suspend fun list(): List<DocumentInfo> {
        val ns = session.namespace?.takeIf { store.exists(it) } ?: return emptyList()
        val d = dir(ns)
        if (!d.exists()) return emptyList()
        val indexedUrls = store.sources(ns).map { it.url }.toSet()
        return withContext(Dispatchers.IO) {
            d.listDirectoryEntries().filter { it.isRegularFile() && !it.name.startsWith(".") }.sortedBy { it.name }.map {
                DocumentInfo(it.name, it.fileSize(), FileText.contentType(it.name), Uploads.sourceUrl(ns, it.name) in indexedUrls)
            }
        }
    }

    fun storedFile(name: String): Path? {
        val ns = session.namespace ?: return null
        return Uploads.resolve(dir(ns), name)?.takeIf { it.isRegularFile() }
    }

    suspend fun delete(filename: String): Result<String> = catching {
        val ns = session.requireNamespace()
        val target = Uploads.resolve(dir(ns), filename) ?: throw UserError(Messages.fileNotFound(filename))
        val url = Uploads.sourceUrl(ns, target.name)
        val fileExists = target.isRegularFile()
        val hadRecords = store.hasSource(ns, url)
        if (!fileExists && !hadRecords) throw UserError(Messages.fileNotFound(filename))
        if (hadRecords) store.deleteSource(ns, url)
        withContext(Dispatchers.IO) { Files.deleteIfExists(target) }
        Messages.deletedFile(target.name)
    }

    suspend fun reindex(
        filename: String? = null,
        onStart: suspend (total: Int) -> Unit = {},
        onLine: suspend (Result<String>) -> Unit = {},
    ): Result<ReindexReport> =
        catching {
            val ns = session.requireNamespace()
            if (filename != null) {
                val target = Uploads.resolve(dir(ns), filename)?.takeIf { it.isRegularFile() }
                    ?: throw UserError(Messages.fileNotFound(filename))
                onStart(1)
                val r = indexFile(ns, target)
                onLine(r)
                val text = when (r) { is Result.Ok -> r.value; is Result.Err -> r.message }
                return@catching ReindexReport(listOf(r), if (r is Result.Ok) 1 else 0, 1, text)
            }
            val d = dir(ns)
            val files = if (d.exists()) withContext(Dispatchers.IO) {
                d.listDirectoryEntries().filter { it.isRegularFile() && !it.name.startsWith(".") }.sortedBy { it.name }
            } else emptyList()
            if (files.isEmpty()) return@catching ReindexReport(emptyList(), 0, 0, Messages.NO_DOCUMENTS_TO_REINDEX)
            onStart(files.size)
            val lines = mutableListOf<Result<String>>()
            for (f in files) {
                currentCoroutineContext().ensureActive()
                val r = indexFile(ns, f)
                lines += r
                onLine(r)
            }
            val ok = lines.count { it is Result.Ok }
            val text = (lines.map { when (it) { is Result.Ok -> it.value; is Result.Err -> it.message } } +
                Messages.reindexSummary(ok, files.size)).joinToString("\n")
            ReindexReport(lines, ok, files.size, text)
        }
}
