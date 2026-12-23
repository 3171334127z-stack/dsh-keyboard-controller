package com.dsh.keyboardcontroller.engine

import java.text.BreakIterator
import java.util.Locale

data class TextChunk(
    val text: String,
    val unitCount: Int,
    val charCount: Int,
    val endsWithNewline: Boolean,
    val endsWithPunctuation: Boolean
)

/**
 * Unicode grapheme-cluster-safe segmenter for CJK, Latin, digits, punctuation, and emojis.
 * Prevents splitting UTF-16 surrogate pairs or combining sequences across typing steps.
 */
object TextSegmenter {

    private val PUNCTUATION_CHARS: Set<Char> = setOf(
        '.', ',', '!', '?', ';', ':',
        '。', '，', '！', '？', '；', '：', '、',
        '…', '—', '–', '～', '·', '」', '』', '）', '】', '》', ')'
    )

    fun normalizeNewlines(raw: String): String {
        if (!raw.contains('\r')) return raw
        return raw.replace("\r\n", "\n").replace('\r', '\n')
    }

    fun splitGraphemes(raw: String): List<String> {
        val text = normalizeNewlines(raw)
        if (text.isEmpty()) return emptyList()
        val iterator = BreakIterator.getCharacterInstance(Locale.ROOT)
        iterator.setText(text)
        val result = ArrayList<String>(text.length)
        var start = iterator.first()
        var end = iterator.next()
        while (end != BreakIterator.DONE) {
            if (end > start) {
                result.add(text.substring(start, end))
            }
            start = end
            end = iterator.next()
        }
        return result
    }

    fun segment(raw: String, profile: SpeedProfile): List<TextChunk> {
        val graphemes = splitGraphemes(raw)
        if (graphemes.isEmpty()) return emptyList()

        val chunkSize = if (profile.mode == SpeedMode.NATURAL && profile.chunkSize <= 1) {
            1
        } else {
            profile.chunkSize.coerceAtLeast(1)
        }

        val chunks = ArrayList<TextChunk>((graphemes.size + chunkSize - 1) / chunkSize)
        var idx = 0
        while (idx < graphemes.size) {
            val end = (idx + chunkSize).coerceAtMost(graphemes.size)
            val sb = StringBuilder()
            for (i in idx until end) {
                sb.append(graphemes[i])
            }
            val value = sb.toString()
            val lastChar = value.lastOrNull()
            chunks.add(
                TextChunk(
                    text = value,
                    unitCount = end - idx,
                    charCount = value.length,
                    endsWithNewline = lastChar == '\n',
                    endsWithPunctuation = lastChar != null && isPunctuation(lastChar)
                )
            )
            idx = end
        }
        return chunks
    }

    fun isPunctuation(ch: Char): Boolean = ch in PUNCTUATION_CHARS
}
