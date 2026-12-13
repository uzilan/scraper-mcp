package scraper.core.search

import kotlinx.serialization.Serializable
import scraper.core.Messages
import scraper.core.Result
import scraper.core.Session
import scraper.core.UserError
import scraper.core.catching
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToLong

@Serializable
data class SearchResult(val text: String, val source_url: String, val relevance_score: Double)

@Serializable
data class SearchResponse(val results: List<SearchResult>, val references: List<String>)

class Search(private val session: Session) {

    suspend fun searchDocs(query: String, nResults: Int = 5): Result<SearchResponse> = catching {
        val ns = session.requireNamespace()
        val count = session.store.count(ns)
        if (count == 0) throw UserError(Messages.NAMESPACE_EMPTY)
        val k = min(max(nResults, 1), count)
        val vector = session.embedder.embed(listOf(query)).single()
        val hits = session.store.query(ns, vector, k)
        val results = hits.mapNotNull { h ->
            val rel = relevance(h.relevance)
            if (rel <= 0.0) null else SearchResult(h.record.text, h.record.sourceUrl, rel)
        }
        SearchResponse(results, results.map { it.source_url }.distinct())
    }

    companion object {
        /** Cosine similarity, clamped at 0 and rounded to 3 decimals (vector-store: Relevance score). */
        fun relevance(cos: Double): Double = (max(0.0, cos) * 1000).roundToLong() / 1000.0

        /** Converts a Lucene COSINE score `(1 + cos)/2` to relevance. */
        fun fromLuceneScore(score: Double): Double = relevance(2 * score - 1)
    }
}
