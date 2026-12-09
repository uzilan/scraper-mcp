package scraper.core

import scraper.core.store.LuceneVectorStore

class Namespaces(private val session: Session) {
    private val store get() = session.store

    fun isValid(name: String) = LuceneVectorStore.NAME_REGEX.matches(name)

    /** Error message for an invalid name, or null if valid (used by the TUI validator). */
    fun validate(name: String): String? = if (isValid(name)) null else Messages.invalidName(name)

    private fun canonical(name: String): String? {
        val all = store.listNamespaces()
        return all.firstOrNull { it == name } ?: all.firstOrNull { it.equals(name, ignoreCase = true) }
    }

    fun create(name: String): Result<String> {
        if (!isValid(name)) return Result.Err(Messages.invalidName(name))
        val existing = canonical(name)
        val ns = existing ?: name.also { store.create(it) }
        session.namespace = ns
        return Result.Ok(Messages.namespaceCreated(ns))
    }

    fun use(name: String): Result<String> {
        val ns = canonical(name) ?: return Result.Err(Messages.namespaceMissingUse(name))
        session.namespace = ns
        return Result.Ok(Messages.usingNamespace(ns))
    }

    fun delete(name: String): Result<String> {
        val ns = canonical(name) ?: return Result.Err(Messages.namespaceMissing(name))
        store.delete(ns)
        session.dirs.uploads(ns).toFile().deleteRecursively()
        if (session.namespace == ns) session.namespace = null
        return Result.Ok(Messages.namespaceDeleted(ns))
    }

    fun list(): List<String> = store.listNamespaces()

    fun isCompatible(name: String) = store.isCompatible(name)

    fun current(): String = session.namespace ?: Messages.NO_NAMESPACE_CURRENT
}
