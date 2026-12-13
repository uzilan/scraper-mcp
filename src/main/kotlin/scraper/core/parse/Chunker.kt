package scraper.core.parse

import com.knuddels.jtokkit.Encodings
import com.knuddels.jtokkit.api.EncodingType
import com.knuddels.jtokkit.api.IntArrayList

/** Token-based paragraph packing with overlap (page-indexing: Chunk packing, Chunk overlap, Oversize paragraphs). */
object Chunker {
    const val MAX_TOKENS = 200
    const val OVERLAP_TOKENS = 40
    private const val STRIDE = MAX_TOKENS - OVERLAP_TOKENS

    private val enc = Encodings.newDefaultEncodingRegistry().getEncoding(EncodingType.CL100K_BASE)

    fun countTokens(s: String): Int = enc.countTokensOrdinary(s)

    fun chunk(text: String): List<String> {
        val paragraphs = text.split("\n\n").map { it.trim() }.filter { it.isNotEmpty() }
        val out = mutableListOf<String>()
        var parts = mutableListOf<String>()
        var hasNew = false

        fun current() = parts.joinToString("\n\n")
        fun flush() {
            if (hasNew) {
                val c = current()
                out += c
                parts = overlapPrefix(c).takeIf { it.isNotEmpty() }?.let { mutableListOf(it) } ?: mutableListOf()
            } else {
                parts = mutableListOf()
            }
            hasNew = false
        }
        fun fits(p: String) = countTokens((parts + p).joinToString("\n\n")) <= MAX_TOKENS

        for (p in paragraphs) {
            if (fits(p)) {
                parts += p; hasNew = true; continue
            }
            if (hasNew) flush()
            if (fits(p)) {
                parts += p; hasNew = true; continue
            }
            // Doesn't fit after the overlap prefix: drop the prefix.
            parts = mutableListOf()
            if (countTokens(p) <= MAX_TOKENS) {
                parts += p; hasNew = true; continue
            }
            val windows = windows(p)
            out += windows.dropLast(1)
            parts = mutableListOf(windows.last())
            hasNew = true
        }
        if (hasNew) out += current()
        return out
    }

    private fun windows(p: String): List<String> {
        val tokens = enc.encodeOrdinary(p)
        val result = mutableListOf<String>()
        var start = 0
        while (true) {
            val end = minOf(start + MAX_TOKENS, tokens.size())
            result += decode(tokens, start, end).trim()
            if (end >= tokens.size()) break
            start += STRIDE
        }
        return result.filter { it.isNotEmpty() }
    }

    private fun overlapPrefix(chunk: String): String {
        val tokens = enc.encodeOrdinary(chunk)
        if (tokens.size() <= OVERLAP_TOKENS) return chunk.trim()
        val s = decode(tokens, tokens.size() - OVERLAP_TOKENS, tokens.size())
        if (s.firstOrNull()?.isWhitespace() == true) return s.trim()
        val cut = s.indexOfFirst { it.isWhitespace() }
        return if (cut < 0) "" else s.substring(cut).trim()
    }

    private fun decode(tokens: IntArrayList, from: Int, to: Int): String {
        val sub = IntArrayList(to - from)
        for (i in from until to) sub.add(tokens.get(i))
        return enc.decode(sub)
    }
}
