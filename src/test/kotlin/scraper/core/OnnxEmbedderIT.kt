package scraper.core

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir
import scraper.core.embed.OnnxMiniLmEmbedder
import scraper.core.store.LuceneVectorStore
import scraper.core.store.Record
import java.nio.file.Path
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertEquals

/** Opt-in (SCRAPER_IT=1): uses the real ONNX model. Set SCRAPER_MODEL_DIR to reuse a downloaded model. */
@EnabledIfEnvironmentVariable(named = "SCRAPER_IT", matches = "1")
class OnnxEmbedderIT {
    @TempDir lateinit var dir: Path

    @Test fun `semantically matching chunk ranks first`() = runBlocking {
        val modelDir = System.getenv("SCRAPER_MODEL_DIR")?.let { Path.of(it) } ?: dir.resolve("model")
        val e = OnnxMiniLmEmbedder(modelDir)
        val texts = listOf(
            "Our headquarters are located in Berlin, close to the river.",
            "Refunds are issued to the original payment method within five business days.",
            "Use the command line tool to deploy a new release of the service.",
        )
        val vectors = e.embed(texts)
        vectors.forEach { v ->
            assertEquals(384, v.size)
            assertEquals(1.0, sqrt(v.sumOf { (it * it).toDouble() }), 1e-3)
        }
        val store = LuceneVectorStore(dir.resolve("index"), inMemory = true).apply { create("it") }
        store.replaceSource("it", "u", texts.mapIndexed { i, t -> Record("u::$i", "u", i, t, vectors[i]) })
        val q = e.embed(listOf("How do I get my money back?")).single()
        val hits = store.query("it", q, 3)
        assertEquals(1, hits.first().record.chunkIndex)
        e.close()
    }
}
