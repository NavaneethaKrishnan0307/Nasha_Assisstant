package com.lovebot.connect.assistant.voice

/**
 * Incremental multilingual text chunker for low-latency streaming TTS.
 * Feeds streamed LLM deltas and immediately emits the opening clause/sentence
 * in strict FIFO order without waiting for the full AI reply. Chunks are
 * capped at ~48 chars and later sentences buffered to >=40 chars (CJK >=28):
 * on-device synthesis is slower than realtime per call, so several small
 * chunks synthesize concurrently (aggregate throughput > playback speed),
 * which eliminates audible gaps between bursts.
 *
 * Handles spaced scripts (English, Tamil, Hindi, Telugu, Spanish, French, German, Russian,
 * Arabic, Korean, Polish, Italian, Portuguese) as well as unspaced CJK scripts (Japanese, Chinese).
 */
class SpeechChunker(
    // First chunk is deliberately NOT emitted at the first comma when deltas
    // stream in word-by-word: a ~4-word opening plays for ~1.5s and then
    // stalls waiting for chunk 2's synthesis (the perceived first gap).
    // Synthesis cost is mostly fixed per-call overhead, so waiting for a
    // ~36-48 char opening costs little extra start latency but gives ~3.5s
    // of playback runway to cover chunk 1's synthesis.
    private val firstClauseSplitChars: Int = 44,
    private val firstPhraseWordSplitChars: Int = 48,
    private val maxChunkChars: Int = 160,
    // After the first (fast-start) chunk, buffer sentences until this many
    // chars are queued. Tiny remainder sentences (e.g. "Yes!" ~0.4s of audio)
    // finish playing before the next chunk finishes synthesizing, which the
    // user hears as a gap between voice bursts. ~40-char chunks play for
    // roughly 3s each and, synthesized concurrently, their aggregate
    // throughput exceeds playback speed even when single-call synthesis is
    // slower than realtime. CJK uses a smaller minimum because each char
    // carries more spoken content.
    private val minSubsequentChunkChars: Int = 40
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

                val effectiveSubsequentMin = if (hasCjkChar(text, i + 1)) {
                    minOf(minSubsequentChunkChars, 28)
                } else {
                    minSubsequentChunkChars
                }
                // During streaming, always buffer below the minimum. During the
                // final flush, only skip this terminator when a later one exists,
                // so the buffered remainder is emitted as one grouped chunk
                // instead of being re-split into tiny per-sentence pieces.
                val belowSubsequentMinimum = hasEmittedFirstChunk &&
                    candidateLen < effectiveSubsequentMin &&
                    (!flushAll || hasLaterStrongTerminator(text, i + 1))

                if (isTerminated && !belowSubsequentMinimum && (candidateLen >= minRequired || flushAll)) {
                    // Cap chunk length even when deltas arrive in one burst and
                    // a sentence is long: one 90-140 char synthesis call takes
                    // many seconds on a single core, while several <=48-char
                    // calls run concurrently and finish sooner in aggregate.
                    val capThreshold = if (!hasEmittedFirstChunk) 48 else 55
                    if (candidateLen > capThreshold) {
                        val capEnd = findFirstChunkCapEnd(text)
                        if (capEnd > 0) return capEnd
                    }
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
        // once >= firstClauseSplitChars (~44 chars / ~7 words): long enough that
        // its playback covers chunk 1 synthesis, short enough to start fast.
        val softLimit = if (!hasEmittedFirstChunk) firstClauseSplitChars else maxChunkChars
        if (len >= softLimit) {
            for (j in 0 until minOf(len, maxChunkChars)) {
                val ch = text[j]
                if (isClauseBoundary(ch)) {
                    val minClause = when {
                        hasCjkChar(text, j + 1) -> 6
                        !hasEmittedFirstChunk -> 36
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

    private fun findFirstChunkCapEnd(text: String): Int {
        val limit = minOf(text.length, 48)
        var clauseEnd = -1
        for (j in 0 until limit) {
            val ch = text[j]
            if (!isClauseBoundary(ch)) continue
            val nextChar = if (j + 1 < text.length) text[j + 1] else null
            val ready = nextChar != null &&
                (nextChar.isWhitespace() || isImmediateClause(ch)) &&
                !(ch == ',' && j > 0 && text[j - 1].isDigit() && nextChar.isDigit())
            if (j + 1 >= 14 && ready) clauseEnd = j + 1
        }
        // Prefer the LATEST clean boundary within the cap (clause or word):
        // a 24-char comma fragment plays for under 2s, which is not enough
        // runway for the next chunk's synthesis and reintroduces a gap.
        val spaceAt = text.substring(0, limit).lastIndexOf(' ')
        val spaceEnd = if (spaceAt >= 20) spaceAt + 1 else -1
        return maxOf(clauseEnd, spaceEnd)
    }

    private fun hasLaterStrongTerminator(text: String, fromIndex: Int): Boolean {
        for (j in fromIndex until text.length) {
            if (isStrongSentenceTerminator(text[j])) return true
        }
        return false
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
