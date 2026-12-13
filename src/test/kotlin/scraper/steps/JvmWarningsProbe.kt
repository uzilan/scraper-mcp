package scraper.steps

import ai.onnxruntime.OrtEnvironment
import kotlinx.coroutines.runBlocking
import scraper.FakeEmbedder
import scraper.core.store.LuceneVectorStore
import scraper.core.store.Record
import java.nio.file.Files

/** Run in a separate JVM by the cli feature: loads ONNX Runtime's native code and runs a Lucene vector search. */
fun main() {
    OrtEnvironment.getEnvironment().close()
    val dir = Files.createTempDirectory("probe")
    val store = LuceneVectorStore(dir, inMemory = true)
    store.create("probe")
    runBlocking {
        store.replaceSource("probe", "u", listOf(Record("u::0", "u", 0, "hello", FakeEmbedder.vector("hello"))))
        check(store.query("probe", FakeEmbedder.vector("hello"), 1).isNotEmpty())
    }
    store.close()
    dir.toFile().deleteRecursively()
    println("probe ok")
}
