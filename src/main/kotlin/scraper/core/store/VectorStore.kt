package scraper.core.store

interface VectorStore {
    fun listNamespaces(): List<String>
    fun exists(ns: String): Boolean
    fun create(ns: String)
    fun delete(ns: String)
    /** False when the namespace was built with a different model/schema (vector-store: Incompatible namespaces). */
    fun isCompatible(ns: String): Boolean
    suspend fun count(ns: String): Int
    suspend fun hasSource(ns: String, sourceUrl: String): Boolean
    suspend fun replaceSource(ns: String, sourceUrl: String, records: List<Record>): Boolean
    suspend fun deleteSource(ns: String, sourceUrl: String): Int
    suspend fun deleteAll(ns: String): Int
    suspend fun query(ns: String, vector: FloatArray, k: Int): List<Hit>
    suspend fun sources(ns: String): List<SourceSummary>
    suspend fun recordsFor(ns: String, sourceUrl: String): List<Record>
    suspend fun <T> writeSession(ns: String, block: suspend (Writer) -> T): T
    fun close()
    /** Called with true while a write waits for another process's lock, then false (vector-store: Cross-process write safety). */
    var busyListener: ((ns: String, busy: Boolean) -> Unit)?
}

interface Writer {
    suspend fun replaceSource(sourceUrl: String, records: List<Record>): Boolean
    suspend fun deleteSource(sourceUrl: String): Int
}

data class Record(
    val id: String,
    val sourceUrl: String,
    val chunkIndex: Int,
    val text: String,
    val embedding: FloatArray?,
    val isOpenapi: Boolean = false,
    val apiPath: String? = null,
    val apiMethod: String? = null,
    val indexedAt: Long = 0,
) {
    override fun equals(other: Any?): Boolean =
        other is Record && id == other.id && sourceUrl == other.sourceUrl && chunkIndex == other.chunkIndex &&
            text == other.text && isOpenapi == other.isOpenapi && apiPath == other.apiPath && apiMethod == other.apiMethod

    override fun hashCode(): Int = id.hashCode()
}

data class Hit(val record: Record, val relevance: Double)

data class SourceSummary(val url: String, val chunks: Int, val isOpenapi: Boolean)
