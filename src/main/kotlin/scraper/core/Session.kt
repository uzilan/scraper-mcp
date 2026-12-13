package scraper.core

import scraper.core.embed.Embedder
import scraper.core.fetch.Alternates
import scraper.core.fetch.Fetcher
import scraper.core.render.NoRenderer
import scraper.core.render.RenderMode
import scraper.core.render.Renderer
import scraper.core.files.Documents
import scraper.core.index.Indexer
import scraper.core.search.Search
import scraper.core.store.VectorStore
import kotlin.coroutines.cancellation.CancellationException

/** Per-process state: data dirs, store, embedder, fetcher and the active namespace (namespaces: Per-process session). */
class Session(
    val dirs: DataDirs,
    val store: VectorStore,
    val embedder: Embedder,
    val fetcher: Fetcher,
    val renderer: Renderer = NoRenderer,
    /** Render mode used when an operation does not pass one (fetching: JavaScript rendering mode). */
    val defaultRender: RenderMode = RenderMode.NEVER,
) {
    val alternates = Alternates(fetcher)

    @Volatile var namespace: String? = null

    val namespaces = Namespaces(this)
    val indexer = Indexer(this)
    val documents = Documents(this)
    val search = Search(this)

    /** Returns the active namespace or throws [UserError] with the standard message. */
    fun requireNamespace(): String {
        val ns = namespace ?: throw UserError(Messages.NO_NAMESPACE)
        if (!store.exists(ns)) {
            namespace = null
            throw UserError(Messages.NO_NAMESPACE)
        }
        if (!store.isCompatible(ns)) throw UserError(Messages.namespaceIncompatible(ns))
        return ns
    }

    fun close() {
        quietly { renderer.close() }
        quietly { embedder.close() }
        quietly { store.close() }
        quietly { fetcher.close() }
    }
}

/** Runs [block], turning [UserError] into [Result.Err]. */
inline fun <T> catching(block: () -> T): Result<T> = try {
    Result.Ok(block())
} catch (e: CancellationException) {
    throw e
} catch (e: UserError) {
    Result.Err(e.message ?: "")
}
