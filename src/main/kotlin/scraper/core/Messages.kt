package scraper.core

/** All user-facing result strings. Single source of truth for MCP, TUI and tests. */
object Messages {
    const val NO_NAMESPACE = "No namespace selected. Call use_namespace(name) first."
    const val NO_NAMESPACE_CURRENT = "No namespace selected."
    const val NAMESPACE_EMPTY = "Namespace is empty. Call index_page(url) first."
    const val INDEX_ALREADY_EMPTY = "Index already empty."
    const val INVALID_BASE64 = "Invalid base64 content"
    const val NO_DOCUMENTS_TO_REINDEX = "No documents to re-index."
    const val DOC_NOT_SUPPORTED = ".doc is not supported — convert to .docx first."
    const val MODEL_LOADING = "Search model is still loading. Try again in a moment."
    const val SELECT_NAMESPACE = "Select a namespace"

    fun namespaceCreated(name: String) = "Namespace '$name' created and is now active."
    fun invalidName(name: String) =
        "Invalid name '$name'. Use 3-63 chars, alphanumeric + hyphens/underscores only."
    fun usingNamespace(name: String) = "Using namespace '$name'."
    fun namespaceMissingUse(name: String) =
        "Namespace '$name' does not exist. Call create_namespace('$name') first."
    fun namespaceDeleted(name: String) = "Namespace '$name' deleted."
    fun namespaceMissing(name: String) = "Namespace '$name' does not exist."
    fun namespaceBusy(ns: String) = "Namespace '$ns' is busy: another scraper process is writing to it."
    fun namespaceIncompatible(ns: String) =
        "Namespace '$ns' was built with a different embedding model. Clear and re-index it."

    fun indexedChunks(n: Int, src: String) = "Indexed $n chunks from $src"
    fun indexedOperations(n: Int, src: String) = "Indexed $n operations from $src"
    fun indexedMixed(ops: Int, chunks: Int, src: String) = "Indexed $ops operations and $chunks chunks from $src"

    /** Result line for a source with [ops] operation records and [chunks] text chunks. */
    fun indexed(ops: Int, chunks: Int, src: String) = when {
        ops > 0 && chunks > 0 -> indexedMixed(ops, chunks, src)
        ops > 0 -> indexedOperations(ops, src)
        else -> indexedChunks(chunks, src)
    }
    fun specOperations(n: Int, specUrl: String) = "\n  + $n operations from $specUrl"
    fun failedToFetch(url: String) = "Failed to fetch $url"
    fun blockedByRobots(url: String) = "Blocked by robots.txt: $url"
    fun noContent(src: String) = "No content extracted from $src"
    fun treeSummary(indexed: Int, skipped: Int, failed: Int, blocked: Int, url: String) =
        "Indexed $indexed pages ($skipped skipped, $failed failed, $blocked blocked by robots.txt) starting from $url"

    fun failedToRead(name: String, message: String?) = "Failed to read $name: $message"
    fun unsupportedType(suffix: String) = "Unsupported file type: $suffix"
    fun fileNotFound(name: String) = "File $name not found"
    fun deletedFile(name: String) = "Deleted $name"
    fun invalidFilename(name: String) = "Invalid filename '$name'"
    fun deletedDocuments(n: Int) = "Deleted $n documents from index."
    fun reindexSummary(ok: Int, total: Int) = "Re-indexed $ok of $total documents."

    fun invalidRenderMode(value: String) = "Invalid render mode '$value'. Use never, auto or always."
    fun viaMarkdown(altUrl: String) = " (Markdown version: $altUrl)"
    const val RENDERED = " (rendered)"
    fun renderUnavailableNote(reason: String) = "\n  (JavaScript rendering unavailable: $reason)"
    fun renderUnavailableLine(reason: String) = "[failed] JavaScript rendering unavailable: $reason"
    fun browserDownloadFailed(reason: String?) = "Failed to download browser: $reason"

    fun modelDownloadFailed(reason: String?) = "Failed to download embedding model: $reason"
    fun modelDownloading(percent: Int, totalMb: Long) =
        "Search model is still downloading ($percent% of $totalMb MB). Try again in a moment."

    const val PREFIX_INDEXED = "[indexed] "
    const val PREFIX_SKIPPED = "[skipped] "
    const val PREFIX_FAILED = "[failed] "
    const val PREFIX_BLOCKED = "[blocked] "
}
