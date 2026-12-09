package scraper.core

import scraper.core.parse.Chunker
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ChunkerTest {
    private fun para(i: Int, words: Int = 30) = (1..words).joinToString(" ") { "p${i}w$it" }

    @Test fun `empty input`() {
        assertEquals(emptyList(), Chunker.chunk(""))
        assertEquals(emptyList(), Chunker.chunk("\n\n  \n\n"))
    }

    @Test fun `single chunk source has no overlap`() {
        val text = "Hello world.\n\nSecond paragraph."
        assertEquals(listOf("Hello world.\n\nSecond paragraph."), Chunker.chunk(text))
    }

    @Test fun `packs to at most 200 tokens with overlap prefix`() {
        val text = (1..20).joinToString("\n\n") { para(it) }
        val chunks = Chunker.chunk(text)
        assertTrue(chunks.size > 1)
        chunks.forEach { assertTrue(Chunker.countTokens(it) <= Chunker.MAX_TOKENS, "chunk too big: ${Chunker.countTokens(it)}") }
        // first chunk starts with the first paragraph (no prefix)
        assertTrue(chunks[0].startsWith("p1w1 "))
        // consecutive chunks share overlap text cut at a word boundary
        for (i in 1 until chunks.size) {
            val prefix = chunks[i].substringBefore("\n\n")
            assertTrue(chunks[i - 1].endsWith(prefix), "chunk $i prefix '$prefix' not a suffix of previous")
            assertTrue(Chunker.countTokens(prefix) <= Chunker.OVERLAP_TOKENS)
            val firstWord = prefix.split(" ").first()
            assertTrue(Regex("p\\d+w\\d+").matches(firstWord), "partial word '$firstWord'")
        }
    }

    @Test fun `oversize paragraph split into windows with stride 160`() {
        val big = (1..400).joinToString(" ") { "word$it" }
        val chunks = Chunker.chunk(big)
        assertTrue(chunks.size >= 3)
        chunks.forEach { assertTrue(Chunker.countTokens(it) <= Chunker.MAX_TOKENS + 1) }
        assertTrue(chunks[0].startsWith("word1 "))
        // windows overlap
        val tail = chunks[0].split(" ").takeLast(3).joinToString(" ")
        assertTrue(chunks[1].contains(tail))
    }

    @Test fun `no chunk made only of overlap`() {
        val text = (1..8).joinToString("\n\n") { para(it) }
        val chunks = Chunker.chunk(text)
        for (i in 1 until chunks.size) assertTrue(chunks[i].contains("\n\n"), "chunk $i has no new content")
    }
}
