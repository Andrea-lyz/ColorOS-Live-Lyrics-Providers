/*
 * Copyright 2026 Proify, Tomakino, Andrea-TB
 * Licensed under the Apache License, Version 2.0
 * http://www.apache.org/licenses/LICENSE-2.0
 */

package io.github.andrealtb.coloroslyrics.provider.core.model

import io.github.andrealtb.coloroslyrics.provider.core.text.LyricText
import io.github.andrealtb.coloroslyrics.provider.parser.lrc.model.LyricWord
import io.github.andrealtb.coloroslyrics.provider.parser.lrc.model.RichLyricLine

/**
 * The single lyric document behind every lane of one `lyricInfo` payload.
 *
 * SystemUI lists the rows of `lyric`, and the word renderer joins them to `rawLyric` by row
 * time and text. A row that finds no partner keeps its slot but is drawn blank. Lanes that are
 * serialized separately, or taken from different host documents, drift apart in time or
 * spelling, so all lanes are rendered from [rows]; each row has the same start and the same
 * visible text in each lane.
 *
 * [of] is the only way to build a document and establishes that contract:
 * - every row has visible, canonical text; a word-timed row's text is exactly its joined words;
 * - rows are chronological and far enough apart that no consumer merges two of them;
 * - word starts are strictly increasing and never precede their row.
 */
class LyricDocument private constructor(val rows: List<Row>) {

    data class Word(val beginMs: Long, val text: String)

    /** [words] is empty for a line-timed row; line timing is never dressed up as word timing. */
    data class Row(
        val beginMs: Long,
        val endMs: Long,
        val text: String,
        val words: List<Word>,
        val translation: String?
    )

    val translatedRowCount: Int
        get() = rows.count { it.translation != null }

    val displayLrc: String by lazy { render { row -> guard(row.text) } }

    val rawLrc: String by lazy {
        render { row -> if (row.words.isEmpty()) guard(row.text) else renderWords(row) }
    }

    /** Empty when no row is translated. */
    val translationLrc: String by lazy { render { row -> row.translation?.let(::guard) } }

    private fun render(body: (Row) -> String?): String = buildString {
        rows.forEach { row ->
            val content = body(row) ?: return@forEach
            append('[').append(formatTime(row.beginMs)).append(']').append(content).append('\n')
        }
    }

    private fun renderWords(row: Row): String = buildString {
        row.words.forEach { word ->
            append('<').append(formatTime(word.beginMs)).append('>').append(word.text)
        }
        append('<').append(formatTime(row.endMs)).append('>')
    }

    /** LRC parsers consume every leading `[...]` group, including lyric text such as `[Intro]`. */
    private fun guard(text: String): String = if (text.startsWith('[')) "\u200B$text" else text

    override fun equals(other: Any?): Boolean = other is LyricDocument && rows == other.rows

    override fun hashCode(): Int = rows.hashCode()

    companion object {
        /** SystemUI keeps centiseconds, so closer rows would share one native timestamp. */
        private const val WORD_TIMED_ROW_SPACING_MS = 10L

        /** Line-timed parsers read rows up to 150 ms apart as one bilingual row. */
        private const val LINE_TIMED_ROW_SPACING_MS = 160L

        /** Returns null when [lines] contain no visible text. */
        fun of(lines: List<RichLyricLine>): LyricDocument? =
            lines.sortedBy { it.begin }
                .mapNotNull(::toRow)
                .takeIf { it.isNotEmpty() }
                ?.let { LyricDocument(separateRows(it)) }

        private fun toRow(line: RichLyricLine): Row? {
            val lineText = LyricText.clean(line.text)
            val source = line.words.orEmpty()
            val words = toWords(withSeparatorsOf(lineText, source))
            val text = if (words.isEmpty()) lineText else words.joinToString("") { it.text }
            if (text.isEmpty()) return null
            val beginMs = line.begin.coerceAtLeast(0L)
            return Row(
                beginMs = beginMs,
                endMs = maxOf(line.end, source.lastOrNull()?.end ?: 0L),
                text = text,
                words = words.takeIf { isProgressive(it, beginMs) }.orEmpty(),
                translation = LyricText.usableTranslation(line.secondary, text)
            )
        }

        /** Several words that all start with their row carry no word timing to show. */
        private fun isProgressive(words: List<Word>, rowBeginMs: Long): Boolean =
            words.size < 2 || words.last().beginMs > maxOf(words.first().beginMs, rowBeginMs)

        /**
         * Some hosts time the bare words (`木星も` + `月も`) and keep the separators only in the
         * line text. The words are used as they are, unless the line text spells the same
         * characters with more separators; then it says where they go.
         */
        private fun withSeparatorsOf(text: String, source: List<LyricWord>): List<LyricWord> {
            val joined = source.joinToString("") { it.text.orEmpty() }
            if (text.length <= LyricText.clean(joined).length ||
                text.filter(::isVisible) != joined.filter(::isVisible)
            ) {
                return source
            }
            var cursor = 0
            return source.map { word ->
                val start = cursor
                repeat(word.text.orEmpty().count(::isVisible)) {
                    while (!isVisible(text[cursor])) cursor += 1
                    cursor += 1
                }
                if (cursor > start && cursor < text.length && !isVisible(text[cursor])) cursor += 1
                word.copy(text = text.substring(start, cursor))
            }
        }

        private fun isVisible(character: Char): Boolean =
            !character.isWhitespace() && !LyricText.isIgnorable(character)

        /**
         * Gives each separator one spelling, a trailing space on the preceding word. Adjacent
         * ASCII words without a separator (`over` + `dramatic`) form one word, because consumers
         * would put a space between them.
         */
        private fun toWords(source: List<LyricWord>): List<Word> {
            val words = ArrayList<Word>(source.size)
            var separated = false
            source.forEach { word ->
                val raw = word.text.orEmpty().filterNot(LyricText::isIgnorable)
                val text = LyricText.clean(raw)
                if (text.isEmpty()) {
                    separated = separated || raw.isNotEmpty()
                    return@forEach
                }
                val previous = words.lastOrNull()
                val joined = previous != null && !separated && !raw.first().isWhitespace()
                separated = raw.last().isWhitespace()
                if (previous != null && joined &&
                    LyricText.isAsciiWord(previous.text.last()) && LyricText.isAsciiWord(text.first())
                ) {
                    words[words.lastIndex] = previous.copy(text = previous.text + text)
                    return@forEach
                }
                if (previous != null && !joined) {
                    words[words.lastIndex] = previous.copy(text = previous.text + ' ')
                }
                words += Word(word.begin, text)
            }
            return words
        }

        /**
         * Moves the earlier of two crowded rows back, so the row that stays on screen keeps its
         * own start. Rows crowded against zero, such as credits over a short intro, share the
         * time before the first row that can keep its start, or they would delay that row.
         * Equal starts in line-timed lyrics are the bilingual LRC form and stay one group.
         */
        private fun separateRows(rows: List<Row>): List<Row> {
            val wordTimed = rows.any { it.words.isNotEmpty() }
            val spacing = if (wordTimed) WORD_TIMED_ROW_SPACING_MS else LINE_TIMED_ROW_SPACING_MS
            val starts = LongArray(rows.size) { rows[it].beginMs }
            fun distance(index: Int): Long =
                if (!wordTimed && rows[index].beginMs == rows[index - 1].beginMs) 0L else spacing
            for (index in rows.lastIndex downTo 1) {
                starts[index - 1] = minOf(starts[index - 1], starts[index] - distance(index))
            }
            if (starts[0] < 0L) {
                val anchor = starts.indices.first { starts[it] == rows[it].beginMs }
                val gaps = (1..anchor).count { distance(it) > 0L }
                val step = maxOf(WORD_TIMED_ROW_SPACING_MS, rows[anchor].beginMs / gaps)
                starts[0] = 0L
                for (index in 1..rows.lastIndex) {
                    val next = starts[index - 1] + if (distance(index) > 0L) step else 0L
                    starts[index] = if (index < anchor) next else maxOf(starts[index], next)
                    if (index >= anchor && starts[index] == rows[index].beginMs) break
                }
            }
            return rows.mapIndexed { index, row -> anchor(row, starts[index]) }
        }

        private fun anchor(row: Row, beginMs: Long): Row {
            var previous = beginMs - 1L
            val words = row.words.map { word ->
                previous = maxOf(word.beginMs, previous + 1L)
                word.copy(beginMs = previous)
            }
            // The end stays past the last word, or a one-word row would lose its word timing.
            return row.copy(
                beginMs = beginMs,
                endMs = maxOf(row.endMs, previous + 1L, beginMs + 1L),
                words = words
            )
        }

        private fun formatTime(ms: Long): String {
            fun pad(value: Long, width: Int) = value.toString().padStart(width, '0')
            return pad(ms / 60_000L, 2) + ':' + pad(ms % 60_000L / 1_000L, 2) + '.' +
                pad(ms % 1_000L, 3)
        }
    }
}
