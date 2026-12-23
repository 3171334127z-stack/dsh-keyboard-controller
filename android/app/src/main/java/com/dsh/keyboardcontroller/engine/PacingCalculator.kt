package com.dsh.keyboardcontroller.engine

import kotlin.random.Random

/**
 * Calculates per-chunk typing delays and ETA for FAST, NORMAL, and NATURAL speed profiles.
 */
class PacingCalculator(
    private val random: Random = Random.Default
) {
    fun delayAfterChunk(chunk: TextChunk, profile: SpeedProfile, isLast: Boolean): Long {
        if (isLast) return 0L

        val baseDelay = when (profile.mode) {
            SpeedMode.FAST -> profile.chunkDelayMs
            SpeedMode.NORMAL -> profile.chunkDelayMs
            SpeedMode.NATURAL -> profile.charDelayMs
        }

        val jitter = if (profile.jitterMs > 0) {
            val span = profile.jitterMs.toInt()
            random.nextInt(-span, span + 1).toLong()
        } else {
            0L
        }

        val pause = when {
            chunk.endsWithNewline -> profile.newlinePauseMs
            chunk.endsWithPunctuation -> profile.punctuationPauseMs
            else -> 0L
        }

        return (baseDelay + jitter + pause).coerceAtLeast(0L)
    }

    fun estimateTotalRemainingMs(chunks: List<TextChunk>, startIndex: Int, profile: SpeedProfile): Long {
        if (startIndex >= chunks.size - 1) return 0L
        var total = 0L
        val baseDelay = when (profile.mode) {
            SpeedMode.FAST -> profile.chunkDelayMs
            SpeedMode.NORMAL -> profile.chunkDelayMs
            SpeedMode.NATURAL -> profile.charDelayMs
        }
        for (i in startIndex until chunks.size - 1) {
            val chunk = chunks[i]
            val pause = when {
                chunk.endsWithNewline -> profile.newlinePauseMs
                chunk.endsWithPunctuation -> profile.punctuationPauseMs
                else -> 0L
            }
            total += baseDelay + pause
        }
        return total
    }

    fun delayAfterBackspace(profile: SpeedProfile, isLast: Boolean): Long {
        if (isLast) return 0L
        return when (profile.mode) {
            SpeedMode.FAST -> profile.chunkDelayMs.coerceAtMost(20L)
            SpeedMode.NORMAL -> profile.chunkDelayMs.coerceAtMost(45L)
            SpeedMode.NATURAL -> {
                val jitter = if (profile.jitterMs > 0) {
                    val span = profile.jitterMs.toInt()
                    random.nextInt(-span, span + 1).toLong()
                } else {
                    0L
                }
                (profile.charDelayMs + jitter).coerceAtLeast(10L)
            }
        }
    }
}
