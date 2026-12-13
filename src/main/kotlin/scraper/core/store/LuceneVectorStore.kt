package scraper.core.store

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import org.apache.lucene.document.Document
import org.apache.lucene.document.Field
import org.apache.lucene.document.IntField
import org.apache.lucene.document.KnnFloatVectorField
import org.apache.lucene.document.LongField
import org.apache.lucene.document.SortedDocValuesField
import org.apache.lucene.document.StoredField
import org.apache.lucene.document.StringField
import org.apache.lucene.index.DirectoryReader
import org.apache.lucene.index.DocValues
import org.apache.lucene.index.IndexWriter
import org.apache.lucene.index.IndexWriterConfig
import org.apache.lucene.index.Term
import org.apache.lucene.index.VectorSimilarityFunction
import org.apache.lucene.search.IndexSearcher
import org.apache.lucene.search.KnnFloatVectorQuery
import org.apache.lucene.search.MatchAllDocsQuery
import org.apache.lucene.search.SearcherManager
import org.apache.lucene.search.TermQuery
import org.apache.lucene.store.ByteBuffersDirectory
import org.apache.lucene.store.Directory
import org.apache.lucene.store.FSDirectory
import org.apache.lucene.store.LockObtainFailedException
import org.apache.lucene.util.BytesRef
import scraper.core.Messages
import scraper.core.UserError
import scraper.core.quietly
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.concurrent.ConcurrentHashMap
import kotlin.io.path.exists
import kotlin.io.path.isDirectory
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.readText
import kotlin.io.path.writeText

private val log = KotlinLogging.logger {}

/**
 * Lucene-backed [VectorStore]. One index per namespace under [root].
 * With [inMemory] the Lucene index lives in a [ByteBuffersDirectory] (tests); namespace.json is still on disk.
 */
class LuceneVectorStore(
    private val root: Path,
    private val inMemory: Boolean = false,
    private val lockTimeoutMs: Long = 5_000,
) : VectorStore {

    private class Handle(val dir: Directory) {
        val mutex = Mutex()
        var writer: IndexWriter? = null
        var refs = 0
        @Volatile var searcherManager: SearcherManager? = null
    }

    private val handles = ConcurrentHashMap<String, Handle>()
    override var busyListener: ((ns: String, busy: Boolean) -> Unit)? = null
    // encodeDefaults: model, dimensions and schema version are defaults but must be on disk for the compatibility check.
    private val json = Json { prettyPrint = true; ignoreUnknownKeys = true; encodeDefaults = true }

    private fun nsDir(ns: String): Path = root.resolve(ns)
    private fun metaFile(ns: String): Path = nsDir(ns).resolve("namespace.json")

    private fun handle(ns: String): Handle = handles.computeIfAbsent(ns) {
        Handle(if (inMemory) ByteBuffersDirectory() else FSDirectory.open(nsDir(ns)))
    }

    private fun readMeta(ns: String): NamespaceMeta? = try {
        json.decodeFromString<NamespaceMeta>(metaFile(ns).readText())
    } catch (_: Exception) {
        null
    }

    override fun listNamespaces(): List<String> {
        if (!root.isDirectory()) return emptyList()
        return root.listDirectoryEntries()
            .filter { it.isDirectory() && NAME_REGEX.matches(it.name) && it.resolve("namespace.json").exists() }
            .map { it.name }
            .sorted()
    }

    override fun exists(ns: String): Boolean = ns in listNamespaces()

    override fun isCompatible(ns: String): Boolean = readMeta(ns)?.compatible ?: false

    override fun create(ns: String) {
        if (metaFile(ns).exists()) return
        Files.createDirectories(nsDir(ns))
        val h = handle(ns)
        IndexWriter(h.dir, IndexWriterConfig()).use { it.commit() }
        val meta = NamespaceMeta(ns, Instant.now().truncatedTo(ChronoUnit.SECONDS).toString())
        val tmp = nsDir(ns).resolve("namespace.json.tmp")
        tmp.writeText(json.encodeToString(NamespaceMeta.serializer(), meta))
        Files.move(tmp, metaFile(ns), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    }

    override fun delete(ns: String) {
        handles.remove(ns)?.let { h ->
            quietly { h.searcherManager?.close() }
            quietly { h.writer?.close() }
            quietly { h.dir.close() }
        }
        val dir = nsDir(ns)
        if (dir.exists()) dir.toFile().deleteRecursively()
    }

    private fun checkUsable(ns: String) {
        if (!metaFile(ns).exists()) throw UserError(Messages.namespaceMissing(ns))
        if (!isCompatible(ns)) throw UserError(Messages.namespaceIncompatible(ns))
    }

    // ---------- reads ----------

    private suspend fun <T> read(ns: String, block: (IndexSearcher) -> T): T = withContext(Dispatchers.IO) {
        val h = handle(ns)
        val sm = h.searcherManager ?: synchronized(h) {
            h.searcherManager ?: run {
                if (!DirectoryReader.indexExists(h.dir)) return@withContext block(IndexSearcher(EmptyReader.reader))
                SearcherManager(h.dir, null).also { h.searcherManager = it }
            }
        }
        sm.maybeRefreshBlocking()
        val s = sm.acquire()
        try {
            block(s)
        } finally {
            sm.release(s)
        }
    }

    override suspend fun count(ns: String): Int = read(ns) { it.indexReader.numDocs() }

    override suspend fun hasSource(ns: String, sourceUrl: String): Boolean =
        read(ns) { it.count(TermQuery(Term(F_SOURCE, sourceUrl))) > 0 }

    override suspend fun query(ns: String, vector: FloatArray, k: Int): List<Hit> {
        checkUsable(ns)
        if (k <= 0) return emptyList()
        return read(ns) { s ->
            val top = s.search(KnnFloatVectorQuery(F_EMBEDDING, vector, k), k)
            val stored = s.storedFields()
            top.scoreDocs.map { sd ->
                Hit(toRecord(stored.document(sd.doc)), (2.0 * sd.score - 1.0))
            }
        }
    }

    override suspend fun sources(ns: String): List<SourceSummary> = read(ns) { s ->
        val counts = sortedMapOf<String, Int>()
        val openapi = mutableSetOf<String>()
        for (leaf in s.indexReader.leaves()) {
            val r = leaf.reader()
            val live = r.liveDocs
            val urls = DocValues.getSorted(r, F_SOURCE)
            val isApi = DocValues.getSortedNumeric(r, F_IS_OPENAPI)
            for (doc in 0 until r.maxDoc()) {
                if (live != null && !live.get(doc)) continue
                if (!urls.advanceExact(doc)) continue
                val url = urls.lookupOrd(urls.ordValue())!!.utf8ToString()
                counts.merge(url, 1, Int::plus)
                if (isApi.advanceExact(doc) && isApi.nextValue() == 1L) openapi += url
            }
        }
        counts.map { (url, n) -> SourceSummary(url, n, url in openapi) }
    }

    override suspend fun recordsFor(ns: String, sourceUrl: String): List<Record> = read(ns) { s ->
        val q = TermQuery(Term(F_SOURCE, sourceUrl))
        val n = maxOf(1, s.count(q))
        val stored = s.storedFields()
        s.search(q, n).scoreDocs.map { toRecord(stored.document(it.doc)) }
            .sortedWith(compareBy({ it.chunkIndex }, { it.id }))
    }

    // ---------- writes ----------

    private suspend fun openWriter(ns: String, h: Handle): IndexWriter {
        val deadline = System.currentTimeMillis() + lockTimeoutMs
        var waiting = false
        try {
            while (true) {
                try {
                    return withContext(Dispatchers.IO) {
                        IndexWriter(h.dir, IndexWriterConfig().setOpenMode(IndexWriterConfig.OpenMode.CREATE_OR_APPEND))
                    }
                } catch (e: LockObtainFailedException) {
                    if (System.currentTimeMillis() >= deadline) throw UserError(Messages.namespaceBusy(ns))
                    if (!waiting) { waiting = true; busyListener?.invoke(ns, true) }
                    delay(100)
                }
            }
        } finally {
            if (waiting) busyListener?.invoke(ns, false)
        }
    }

    override suspend fun <T> writeSession(ns: String, block: suspend (Writer) -> T): T {
        checkUsable(ns)
        val h = handle(ns)
        val iw = h.mutex.withLock {
            h.writer?.also { h.refs++ } ?: openWriter(ns, h).also { h.writer = it; h.refs = 1 }
        }
        try {
            return block(LuceneWriter(ns, iw))
        } finally {
            withContext(kotlinx.coroutines.NonCancellable) {
                h.mutex.withLock {
                    h.refs--
                    if (h.refs == 0) {
                        withContext(Dispatchers.IO) {
                            runCatching { iw.commit() }.onFailure { log.warn(it) { "commit failed" } }
                            iw.close()
                        }
                        h.writer = null
                    }
                }
            }
        }
    }

    private inner class LuceneWriter(private val ns: String, private val iw: IndexWriter) : Writer {
        override suspend fun replaceSource(sourceUrl: String, records: List<Record>): Boolean {
            if (records.isEmpty()) return false
            withContext(Dispatchers.IO) {
                val now = System.currentTimeMillis()
                iw.deleteDocuments(TermQuery(Term(F_SOURCE, sourceUrl)))
                iw.addDocuments(records.map { toDocument(it, now) })
                iw.commit()
            }
            return true
        }

        override suspend fun deleteSource(sourceUrl: String): Int {
            val n = read(ns) { it.count(TermQuery(Term(F_SOURCE, sourceUrl))) }
            if (n > 0) withContext(Dispatchers.IO) {
                iw.deleteDocuments(TermQuery(Term(F_SOURCE, sourceUrl)))
                iw.commit()
            }
            return n
        }
    }

    override suspend fun replaceSource(ns: String, sourceUrl: String, records: List<Record>): Boolean {
        if (records.isEmpty()) return false
        return writeSession(ns) { it.replaceSource(sourceUrl, records) }
    }

    override suspend fun deleteSource(ns: String, sourceUrl: String): Int =
        writeSession(ns) { it.deleteSource(sourceUrl) }

    override suspend fun deleteAll(ns: String): Int {
        val n = count(ns)
        if (n == 0) return 0
        writeSession(ns) {
            val h = handle(ns)
            withContext(Dispatchers.IO) { h.writer!!.deleteAll(); h.writer!!.commit() }
        }
        return n
    }

    override fun close() {
        for ((_, h) in handles) {
            quietly { h.searcherManager?.close() }
            quietly { h.writer?.close() }
            quietly { h.dir.close() }
        }
        handles.clear()
    }

    private fun toDocument(r: Record, now: Long): Document = Document().apply {
        add(StringField(F_ID, r.id, Field.Store.YES))
        add(StringField(F_SOURCE, r.sourceUrl, Field.Store.YES))
        add(SortedDocValuesField(F_SOURCE, BytesRef(r.sourceUrl)))
        add(IntField(F_CHUNK, r.chunkIndex, Field.Store.YES))
        add(StoredField(F_TEXT, r.text))
        requireNotNull(r.embedding) { "record ${r.id} has no embedding" }
        add(KnnFloatVectorField(F_EMBEDDING, r.embedding, VectorSimilarityFunction.COSINE))
        add(IntField(F_IS_OPENAPI, if (r.isOpenapi) 1 else 0, Field.Store.YES))
        r.apiPath?.let { add(StringField(F_API_PATH, it, Field.Store.YES)) }
        r.apiMethod?.let { add(StringField(F_API_METHOD, it, Field.Store.YES)) }
        add(LongField(F_INDEXED_AT, now, Field.Store.YES))
    }

    private fun toRecord(d: Document) = Record(
        id = d.get(F_ID),
        sourceUrl = d.get(F_SOURCE),
        chunkIndex = d.getField(F_CHUNK).numericValue().toInt(),
        text = d.get(F_TEXT),
        embedding = null,
        isOpenapi = d.getField(F_IS_OPENAPI)?.numericValue()?.toInt() == 1,
        apiPath = d.get(F_API_PATH),
        apiMethod = d.get(F_API_METHOD),
        indexedAt = d.getField(F_INDEXED_AT)?.numericValue()?.toLong() ?: 0,
    )

    private object EmptyReader {
        val reader: DirectoryReader by lazy {
            val d = ByteBuffersDirectory()
            IndexWriter(d, IndexWriterConfig()).use { it.commit() }
            DirectoryReader.open(d)
        }
    }

    companion object {
        val NAME_REGEX = Regex("^[a-zA-Z0-9][a-zA-Z0-9_-]{1,61}[a-zA-Z0-9]$")
        const val F_ID = "id"
        const val F_SOURCE = "source_url"
        const val F_CHUNK = "chunk_index"
        const val F_TEXT = "text"
        const val F_EMBEDDING = "embedding"
        const val F_IS_OPENAPI = "is_openapi"
        const val F_API_PATH = "api_path"
        const val F_API_METHOD = "api_method"
        const val F_INDEXED_AT = "indexed_at"
    }
}
