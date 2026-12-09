package scraper.core

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.io.TempDir
import scraper.FakeEmbedder
import scraper.core.store.LuceneVectorStore
import scraper.core.store.Record
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class StoreTest {
    @TempDir lateinit var dir: Path

    private fun rec(url: String, i: Int, text: String = "text $i of $url") =
        Record("$url::$i", url, i, text, FakeEmbedder.vector(text))

    @Test fun `replaceSource removes stale chunks and has no duplicates`() = runBlocking {
        val s = LuceneVectorStore(dir, inMemory = true).apply { create("ns1") }
        assertFalse(s.replaceSource("ns1", "u", emptyList()))
        s.replaceSource("ns1", "u", (0..4).map { rec("u", it) })
        s.replaceSource("ns1", "v", listOf(rec("v", 0)))
        assertEquals(6, s.count("ns1"))
        s.replaceSource("ns1", "u", (0..1).map { rec("u", it) })
        assertEquals(3, s.count("ns1"))
        assertTrue(s.hasSource("ns1", "u"))
        assertFalse(s.hasSource("ns1", "w"))
        assertEquals(listOf(0, 1), s.recordsFor("ns1", "u").map { it.chunkIndex })
    }

    @Test fun `sources aggregation and recordsFor order`() = runBlocking {
        val s = LuceneVectorStore(dir, inMemory = true).apply { create("ns1") }
        s.replaceSource("ns1", "b", listOf(2, 0, 1).map { rec("b", it) })
        s.replaceSource("ns1", "a", listOf(
            Record("a::op2", "a", -1, "op2", FakeEmbedder.vector("op2"), true, "/x", "get"),
            Record("a::op1", "a", -1, "op1", FakeEmbedder.vector("op1"), true, "/y", "post"),
        ))
        val src = s.sources("ns1")
        assertEquals(listOf("a", "b"), src.map { it.url })
        assertEquals(listOf(2, 3), src.map { it.chunks })
        assertEquals(listOf(true, false), src.map { it.isOpenapi })
        assertEquals(listOf(0, 1, 2), s.recordsFor("ns1", "b").map { it.chunkIndex })
        assertEquals(listOf("a::op1", "a::op2"), s.recordsFor("ns1", "a").map { it.id })
        assertEquals("/y", s.recordsFor("ns1", "a")[0].apiPath)
    }

    @Test fun `deleteAll and deleteSource`() = runBlocking {
        val s = LuceneVectorStore(dir, inMemory = true).apply { create("ns1") }
        assertEquals(0, s.deleteAll("ns1"))
        s.replaceSource("ns1", "a", (0..2).map { rec("a", it) })
        s.replaceSource("ns1", "b", (0..1).map { rec("b", it) })
        assertEquals(2, s.deleteSource("ns1", "b"))
        assertEquals(3, s.deleteAll("ns1"))
        assertEquals(0, s.count("ns1"))
    }

    @Test fun `query returns cosine relevance`() = runBlocking {
        val s = LuceneVectorStore(dir, inMemory = true).apply { create("ns1") }
        s.replaceSource("ns1", "a", listOf(rec("a", 0, "refunds are issued via post"), rec("a", 1, "unrelated cats dogs")))
        val hits = s.query("ns1", FakeEmbedder.vector("refunds are issued via post"), 2)
        assertEquals("a::0", hits[0].record.id)
        assertEquals(1.0, hits[0].relevance, 0.001)
    }

    @Test fun `cross-process lock retry then busy`() = runBlocking {
        val a = LuceneVectorStore(dir, inMemory = false, lockTimeoutMs = 1500).apply { create("ns1") }
        val b = LuceneVectorStore(dir, inMemory = false, lockTimeoutMs = 1500)
        val release = CompletableDeferred<Unit>()
        val holding = CompletableDeferred<Unit>()
        val job = async { a.writeSession("ns1") { holding.complete(Unit); release.await() } }
        holding.await()
        val e = assertFailsWith<UserError> { b.replaceSource("ns1", "u", listOf(rec("u", 0))) }
        assertEquals(Messages.namespaceBusy("ns1"), e.message)
        // retry succeeds once the other writer finishes within the timeout
        val pending = async { b.replaceSource("ns1", "u", listOf(rec("u", 0))) }
        kotlinx.coroutines.delay(300)
        release.complete(Unit); job.await()
        assertTrue(pending.await())
        assertEquals(1, a.count("ns1"))
        a.close(); b.close()
    }
}
