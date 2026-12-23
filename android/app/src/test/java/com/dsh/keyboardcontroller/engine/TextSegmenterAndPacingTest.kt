package com.dsh.keyboardcontroller.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class TextSegmenterAndPacingTest {

    @Test
    fun splitsMixedCjkEnglishNumbersPunctuationAndEmojiWithoutBreakingSurrogates() {
        val sample = "你好，DSH 2026！🚀\r\n测试𠀀完成。"
        val graphemes = TextSegmenter.splitGraphemes(sample)
        // Rejoining normalized text must be lossless.
        assertEquals("你好，DSH 2026！🚀\n测试𠀀完成。", graphemes.joinToString(""))
        // Surrogate-pair emoji 🚀 and CJK Ext-B 𠀀 must stay intact as single graphemes.
        assertTrue(graphemes.contains("🚀"))
        assertTrue(graphemes.contains("𠀀"))
        assertFalse(graphemes.contains("\r"))
    }

    @Test
    fun fastModeGroupsIntoChunksAndNeverDelaysAfterLastChunk() {
        val profile = SpeedProfile.DEFAULT_FAST.copy(chunkSize = 5, chunkDelayMs = 10)
        val chunks = TextSegmenter.segment("1234567890ab", profile)
        assertEquals(3, chunks.size)
        assertEquals("12345", chunks[0].text)
        assertEquals("67890", chunks[1].text)
        assertEquals("ab", chunks[2].text)

        val calc = PacingCalculator(Random(42))
        assertEquals(10L, calc.delayAfterChunk(chunks[0], profile, isLast = false))
        assertEquals(0L, calc.delayAfterChunk(chunks[2], profile, isLast = true))
        assertEquals(20L, calc.estimateTotalRemainingMs(chunks, 0, profile))
    }

    @Test
    fun naturalModeAppliesPunctuationNewlineAndBoundedJitter() {
        val profile = SpeedProfile(
            mode = SpeedMode.NATURAL,
            chunkSize = 1,
            charDelayMs = 60,
            chunkDelayMs = 60,
            jitterMs = 20,
            punctuationPauseMs = 200,
            newlinePauseMs = 300
        )
        val chunks = TextSegmenter.segment("好，\nA", profile)
        assertEquals(4, chunks.size)
        assertTrue(chunks[1].endsWithPunctuation)
        assertTrue(chunks[2].endsWithNewline)

        val calc = PacingCalculator(Random(7))
        repeat(20) {
            val dNormal = calc.delayAfterChunk(chunks[0], profile, false)
            assertTrue("Expected 40..80, got $dNormal", dNormal in 40..80)

            val dPunct = calc.delayAfterChunk(chunks[1], profile, false)
            assertTrue("Expected 240..280, got $dPunct", dPunct in 240..280)

            val dNl = calc.delayAfterChunk(chunks[2], profile, false)
            assertTrue("Expected 340..380, got $dNl", dNl in 340..380)
        }
    }
}
