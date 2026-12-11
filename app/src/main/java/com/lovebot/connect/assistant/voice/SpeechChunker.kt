package com.lovebot.connect.assistant.voice

/**
 * Incremental multilingual text chunker for low-latency streaming TTS.
 * Feeds streamed LLM deltas and immediately emits complete sentences (or long opening clauses)
 * in strict FIFO order without waiting for the full AI reply.
 *
 * Handles spaced scripts (English, Tamil, Hindi, Telugu, Spanish, French, German, Russian,
 * Arabic, Korean, Polish, Italian, Portuguese) as well as unspaced CJK scripts (Japanese, Chinese).
 */
class SpeechChunker(
    private val firstClauseSplitChars: Int = 26,
    private val firstPhraseWordSplitChars: Int = 48,
    private val maxChunkChars: Int = 160
) {
    private val buffer = StringBuilder()
    private var hasEmittedFirstChunk = false

    fun append(delta: String): List<String> {
        if (delta.isEmpty()) return emptyList()
        buffer.append(delta)
        return extractReadyChunks(flushAll = false)
    }

    fun flush(): List<String> {
        return extractReadyChunks(flushAll = true)
    }

    fun reset() {
        buffer.setLength(0)
        hasEmittedFirstChunk = false
    }

    private fun extractReadyChunks(flushAll: Boolean): List<String> {
        val emitted = mutableListOf<String>()

        while (true) {
            val current = buffer.toString()
            if (current.isBlank()) {
                if (flushAll) buffer.setLength(0)
                break
            }

            val splitIndex = findNextSplitIndex(current, flushAll)
            if (splitIndex <= 0) {
                break
            }

            val rawPiece = current.substring(0, splitIndex).trim()
            val remainder = current.substring(splitIndex).trimStart()
            buffer.setLength(0)
            buffer.append(remainder)

            if (rawPiece.isNotEmpty() && cleanBotSpeechText(rawPiece).isNotEmpty()) {
                emitted.add(rawPiece)
                hasEmittedFirstChunk = true
            }
        }

        return emitted
    }

    private fun findNextSplitIndex(text: String, flushAll: Boolean): Int {
        val len = text.length
        if (len == 0) return -1

        // 1. Scan for sentence-ending punctuation or newlines
        var i = 0
        while (i < len) {
            val ch = text[i]
            if (ch == '\n' || ch == '\r') {
                val end = advancePastNewlines(text, i)
                val trimmedLen = text.substring(0, i).trim().length
                if (trimmedLen >= 2 || flushAll) {
                    return end
                }
            } else if (isStrongSentenceTerminator(ch)) {
                val candidateLen = text.substring(0, i + 1).trim().length
                val minRequired = when {
                    hasCjkChar(text, i + 1) -> 4
                    !hasEmittedFirstChunk -> 4
                    else -> 8
                }
                val nextChar = if (i + 1 < len) text[i + 1] else null

                // Avoid splitting inside numbers (e.g. 3.14) or waiting blindly on trailing '.'
                val isDecimal = ch == '.' &&
                    i > 0 && text[i - 1].isDigit() &&
                    nextChar != null && nextChar.isDigit()

                val isTerminated = when {
                    isDecimal -> false
                    flushAll -> true
                    nextChar == null -> isImmediateTerminator(ch)
                    nextChar.isWhitespace() -> true
                    hasCjkChar(text, i + 1) && !nextChar.isDigit() -> true
                    ch == '.' && nextChar in charArrayOf('"', '\'', ')', '」', '』') -> {
                        i + 2 < len && text[i + 2].isWhitespace()
                    }
                    else -> isImmediateTerminator(ch) && !nextChar.isLetterOrDigit()
                }

                if (isTerminated && (candidateLen >= minRequired || flushAll)) {
                    var end = i + 1
                    while (end < len && text[end] in charArrayOf('"', '\'', ')', '」', '』', ' ', '\t')) {
                        if (text[end] == ' ' || text[end] == '\t') {
                            end++
                            break
                        }
                        end++
                    }
                    return end
                }
            }
            i++
        }

        // 2. For the very first chunk, split on clause punctuation (, ; : — – 、 ， ؛ ،)
        // as soon as >= firstClauseSplitChars so audio starts almost immediately.
        val softLimit = if (!hasEmittedFirstChunk) firstClauseSplitChars else maxChunkChars
        if (len >= softLimit) {
            for (j in 0 until minOf(len, maxChunkChars)) {
                val ch = text[j]
                if (isClauseBoundary(ch)) {
                    val minClause = when {
                        hasCjkChar(text, j + 1) -> 6
                        !hasEmittedFirstChunk -> 14
                        else -> 24
                    }
                    val nextChar = if (j + 1 < len) text[j + 1] else null
                    val readyAfterClause = nextChar != null &&
                        (nextChar.isWhitespace() || isImmediateClause(ch)) &&
                        !(ch == ',' && j > 0 && text[j - 1].isDigit() && nextChar.isDigit())
                    if (j + 1 >= minClause && (readyAfterClause || flushAll)) {
                        return j + 1
                    }
                }
            }
        }

        // 2b. If chunk 0 has no punctuation at all after ~48 chars, split cleanly at a word boundary
        // so the bot begins speaking within the first ~6-8 words instead of waiting for 160 chars.
        if (!hasEmittedFirstChunk && len >= firstPhraseWordSplitChars) {
            val window = text.substring(0, minOf(len, firstPhraseWordSplitChars))
            val spaceAt = window.lastIndexOf(' ')
            if (spaceAt >= 20) {
                return spaceAt + 1
            }
        }

        // 3. Hard bound if a run-on text exceeds maxChunkChars without punctuation
        if (len > maxChunkChars) {
            val window = text.substring(0, maxChunkChars)
            val spaceAt = window.lastIndexOf(' ')
            if (spaceAt > maxChunkChars / 3) {
                return spaceAt + 1
            }
            return maxChunkChars
        }

        if (flushAll) {
            return len
        }
        return -1
    }

    private fun advancePastNewlines(text: String, start: Int): Int {
        var idx = start
        while (idx < text.length && (text[idx] == '\n' || text[idx] == '\r')) {
            idx++
        }
        return idx
    }

    private fun isStrongSentenceTerminator(ch: Char): Boolean =
        ch == '.' || ch == '!' || ch == '?' || ch == '。' || ch == '！' ||
            ch == '？' || ch == '।' || ch == '؟'

    private fun isImmediateTerminator(ch: Char): Boolean =
        ch == '。' || ch == '！' || ch == '？' || ch == '।' || ch == '؟'

    private fun isClauseBoundary(ch: Char): Boolean =
        ch == ',' || ch == ';' || ch == ':' || ch == '、' || ch == '，' ||
            ch == '؛' || ch == '،'

    private fun isImmediateClause(ch: Char): Boolean =
        ch == '、' || ch == '，' || ch == '؛' || ch == '،'

    private fun hasCjkChar(text: String, endExclusive: Int): Boolean {
        val limit = minOf(endExclusive, text.length)
        for (i in 0 until limit) {
            val code = text[i].code
            if (code in 0x3040..0x30FF || code in 0x4E00..0x9FFF || code in 0xAC00..0xD7AF) {
                return true
            }
        }
        return false
    }

    companion object {
        fun chunkAll(text: String): List<String> {
            val chunker = SpeechChunker()
            val out = mutableListOf<String>()
            out.addAll(chunker.append(text))
            out.addAll(chunker.flush())
            return out
        }
    }
}
