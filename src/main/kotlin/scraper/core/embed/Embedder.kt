package scraper.core.embed

import kotlinx.coroutines.Deferred
import kotlinx.coroutines.flow.StateFlow

interface Embedder {
    suspend fun embed(texts: List<String>): List<FloatArray>
    fun warmUp(): Deferred<Unit>
    val status: StateFlow<EmbedderStatus>
    fun close() {}
}

sealed interface EmbedderStatus {
    data object NotLoaded : EmbedderStatus
    data class Downloading(val bytes: Long, val total: Long) : EmbedderStatus
    data object Loading : EmbedderStatus
    data object Ready : EmbedderStatus
    data class Failed(val reason: String) : EmbedderStatus
}

/** Thrown by [Embedder.embed] / warm-up when the model cannot be downloaded or loaded. */
class ModelUnavailableException(val reason: String, cause: Throwable? = null) : RuntimeException(reason, cause)
