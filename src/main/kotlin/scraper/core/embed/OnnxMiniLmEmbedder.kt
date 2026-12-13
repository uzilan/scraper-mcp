package scraper.core.embed

import ai.djl.huggingface.tokenizers.HuggingFaceTokenizer
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import io.github.oshai.kotlinlogging.KotlinLogging
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.contentLength
import io.ktor.http.isSuccess
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import scraper.core.quietly
import java.nio.LongBuffer
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import kotlin.io.path.exists
import kotlin.io.path.outputStream
import kotlin.math.sqrt

private val log = KotlinLogging.logger {}

/** all-MiniLM-L6-v2 via ONNX Runtime (vector-store: Embeddings). */
class OnnxMiniLmEmbedder(
    private val modelDir: Path,
    /** Client for the model download; replaceable so tests can serve the files. */
    private val httpClient: () -> HttpClient = {
        HttpClient(CIO) { install(HttpTimeout) { requestTimeoutMillis = 30 * 60_000; connectTimeoutMillis = 30_000 } }
    },
    private val baseUrl: String = "https://huggingface.co",
) : Embedder {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _status = MutableStateFlow<EmbedderStatus>(EmbedderStatus.NotLoaded)
    override val status: StateFlow<EmbedderStatus> = _status

    @Volatile private var session: OrtSession? = null
    @Volatile private var tokenizer: HuggingFaceTokenizer? = null
    private val env: OrtEnvironment by lazy { OrtEnvironment.getEnvironment() }

    @OptIn(ExperimentalCoroutinesApi::class)
    private val compute = Dispatchers.Default.limitedParallelism(Runtime.getRuntime().availableProcessors())

    private val warm = WarmUp(scope) {
        try {
            ensureFiles()
            _status.value = EmbedderStatus.Loading
            load()
            _status.value = EmbedderStatus.Ready
        } catch (e: kotlin.coroutines.cancellation.CancellationException) {
            _status.value = EmbedderStatus.NotLoaded
            throw e
        } catch (e: Throwable) {
            val reason = (e as? ModelUnavailableException)?.reason ?: (e.message ?: e.javaClass.simpleName)
            _status.value = EmbedderStatus.Failed(reason)
            throw ModelUnavailableException(reason, e)
        }
    }

    override fun warmUp(): Deferred<Unit> = warm.start()

    override suspend fun embed(texts: List<String>): List<FloatArray> {
        if (texts.isEmpty()) return emptyList()
        warmUp().await()
        val s = session!!
        val tok = tokenizer!!
        return texts.chunked(BATCH).flatMap { batch -> withContext(compute) { runBatch(s, tok, batch) } }
    }

    private fun runBatch(s: OrtSession, tok: HuggingFaceTokenizer, batch: List<String>): List<FloatArray> {
        val encodings = tok.batchEncode(batch)
        val len = encodings.maxOf { it.ids.size }
        val n = batch.size
        val ids = LongArray(n * len)
        val mask = LongArray(n * len)
        encodings.forEachIndexed { i, e ->
            e.ids.forEachIndexed { j, v -> ids[i * len + j] = v }
            e.attentionMask.forEachIndexed { j, v -> mask[i * len + j] = v }
        }
        val shape = longArrayOf(n.toLong(), len.toLong())
        OnnxTensor.createTensor(env, LongBuffer.wrap(ids), shape).use { tIds ->
            OnnxTensor.createTensor(env, LongBuffer.wrap(mask), shape).use { tMask ->
                OnnxTensor.createTensor(env, LongBuffer.wrap(LongArray(n * len)), shape).use { tType ->
                    val inputs = mutableMapOf<String, OnnxTensor>("input_ids" to tIds, "attention_mask" to tMask)
                    if ("token_type_ids" in s.inputNames) inputs["token_type_ids"] = tType
                    s.run(inputs).use { out ->
                        @Suppress("UNCHECKED_CAST")
                        val hidden = out.get(0).value as Array<Array<FloatArray>>
                        return List(n) { i -> meanPoolNormalize(hidden[i], mask, i * len) }
                    }
                }
            }
        }
    }

    private fun load() {
        tokenizer = HuggingFaceTokenizer.newInstance(
            modelDir.resolve(TOKENIZER_FILE),
            mapOf("maxLength" to MAX_TOKENS.toString(), "truncation" to "true", "padding" to "false",
                "modelMaxLength" to MAX_TOKENS.toString()),
        )
        session = env.createSession(modelDir.resolve(MODEL_FILE).toString(), OrtSession.SessionOptions())
    }

    private suspend fun ensureFiles() {
        Files.createDirectories(modelDir)
        val missing = FILES.filter { (name, _) -> !modelDir.resolve(name).exists() }
        if (missing.isEmpty()) return
        httpClient().use { client ->
            for ((name, remote, sha) in missing.map { Triple(it.first, it.second.first, it.second.second) }) {
                download(client, remote, name, sha)
            }
        }
    }

    private suspend fun download(client: HttpClient, remote: String, name: String, sha: String) {
        val url = "$baseUrl/$REPO/resolve/$REVISION/$remote"
        val target = modelDir.resolve(name)
        val tmp = modelDir.resolve("$name.part")
        log.info { "downloading $url" }
        try {
            client.prepareGet(url).execute { resp ->
                if (!resp.status.isSuccess()) throw ModelUnavailableException("HTTP ${resp.status.value} for $url")
                val total = resp.contentLength() ?: -1
                val digest = MessageDigest.getInstance("SHA-256")
                val ch = resp.bodyAsChannel()
                val buf = ByteArray(64 * 1024)
                var read = 0L
                withContext(Dispatchers.IO) {
                    tmp.outputStream().use { out ->
                        while (true) {
                            val n = ch.readAvailable(buf)
                            if (n == -1) break
                            if (n == 0) { if (ch.isClosedForRead) break else continue }
                            out.write(buf, 0, n)
                            digest.update(buf, 0, n)
                            read += n
                            if (name == MODEL_FILE) _status.value = EmbedderStatus.Downloading(read, total)
                        }
                    }
                }
                val actual = digest.digest().joinToString("") { "%02x".format(it) }
                if (actual != sha) throw ModelUnavailableException("checksum mismatch for $name")
            }
            Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (e: ModelUnavailableException) {
            Files.deleteIfExists(tmp)
            throw e
        } catch (e: kotlin.coroutines.cancellation.CancellationException) {
            Files.deleteIfExists(tmp)
            throw e
        } catch (e: Exception) {
            Files.deleteIfExists(tmp)
            throw ModelUnavailableException(e.message ?: e.javaClass.simpleName, e)
        }
    }

    override fun close() {
        scope.cancel()
        quietly { session?.close() }
        quietly { tokenizer?.close() }
    }

    companion object {
        const val REPO = "sentence-transformers/all-MiniLM-L6-v2"
        const val REVISION = "1110a243fdf4706b3f48f1d95db1a4f5529b4d41"
        const val MODEL_FILE = "model.onnx"
        const val TOKENIZER_FILE = "tokenizer.json"
        const val MAX_TOKENS = 256
        const val BATCH = 32
        // local name -> (remote path, sha256)
        val FILES = linkedMapOf(
            TOKENIZER_FILE to ("tokenizer.json" to "be50c3628f2bf5bb5e3a7f17b1f74611b2561a3a27eeab05e5aa30f411572037"),
            MODEL_FILE to ("onnx/model.onnx" to "6fd5d72fe4589f189f8ebc006442dbb529bb7ce38f8082112682524616046452"),
        ).entries.map { it.key to it.value }

        /** Mean of the unmasked token vectors, L2-normalized to unit length. */
        internal fun meanPoolNormalize(tokens: Array<FloatArray>, mask: LongArray, offset: Int): FloatArray {
            val dim = tokens[0].size
            val v = FloatArray(dim)
            var count = 0f
            for (t in tokens.indices) {
                if (mask[offset + t] == 0L) continue
                count++
                for (d in 0 until dim) v[d] += tokens[t][d]
            }
            if (count > 0) for (d in 0 until dim) v[d] /= count
            val norm = sqrt(v.fold(0f) { a, x -> a + x * x })
            if (norm > 0) for (d in 0 until dim) v[d] /= norm
            return v
        }
    }
}
