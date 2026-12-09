package scraper.core.store

import kotlinx.serialization.Serializable

@Serializable
data class NamespaceMeta(
    val name: String,
    val createdAt: String,
    val schemaVersion: Int = SCHEMA_VERSION,
    val embeddingModel: String = EMBEDDING_MODEL,
    val dimensions: Int = DIMENSIONS,
    val similarity: String = "COSINE",
) {
    val compatible: Boolean
        get() = schemaVersion == SCHEMA_VERSION && embeddingModel == EMBEDDING_MODEL && dimensions == DIMENSIONS

    companion object {
        const val SCHEMA_VERSION = 1
        const val EMBEDDING_MODEL = "sentence-transformers/all-MiniLM-L6-v2"
        const val DIMENSIONS = 384
    }
}
