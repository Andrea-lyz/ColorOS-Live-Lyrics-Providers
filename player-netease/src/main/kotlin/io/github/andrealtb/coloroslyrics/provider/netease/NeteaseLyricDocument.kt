/*
 * Copyright 2026 Proify, Tomakino, Andrea-TB
 * Licensed under the Apache License, Version 2.0
 * http://www.apache.org/licenses/LICENSE-2.0
 */

package io.github.andrealtb.coloroslyrics.provider.netease

import io.github.andrealtb.coloroslyrics.provider.parser.lrc.model.LyricWord
import io.github.andrealtb.coloroslyrics.provider.parser.lrc.model.RichLyricLine

/**
 * The single lyric document behind every lane of one NetEase payload.
 *
 * SystemUI lists the rows of `lyric`, and the word renderer joins them to `rawLyric` by row
 * time and text. A row that finds no partner keeps its slot but is drawn blank. NetEase ships
 * LRC and YRC as two independently timed and spelled documents (seconds apart on some songs),
 * so lanes taken from different documents cannot be joined reliably. All lanes are therefore
 * rendered from [rows]; each row has the same start and the same visible text in each lane.
 *
 * [of] is the only way to build a document and establishes that contract:
 * - every row has visible, canonical text; a word-timed row's text is exactly its joined words;
 * - rows are chronological and far enough apart that no consumer merges two of them;
 * - word starts are strictly increasing and never precede their row.
 */
class NeteaseLyricDocument private constructor(val rows: List<Row>) {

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

    override fun equals(other: Any?): Boolean = other is NeteaseLyricDocument && rows == other.rows

    override fun hashCode(): Int = rows.hashCode()

    companion object {
        /** SystemUI keeps centiseconds, so closer rows would share one native timestamp. */
        private const val WORD_TIMED_ROW_SPACING_MS = 10L

        /** Line-timed parsing reads rows up to 150 ms apart as one bilingual row. */
        private const val LINE_TIMED_ROW_SPACING_MS = 160L

        /** Returns null when [lines] contain no visible text. */
        fun of(lines: List<RichLyricLine>): NeteaseLyricDocument? =
            lines.sortedBy { it.begin }
                .mapNotNull(::toRow)
                .takeIf { it.isNotEmpty() }
                ?.let { NeteaseLyricDocument(separateRows(it)) }

        private fun toRow(line: RichLyricLine): Row? {
            val words = toWords(line.words.orEmpty())
            val text = if (words.isEmpty()) {
                NeteaseLyricText.clean(line.text)
            } else {
                words.joinToString("") { it.text }
            }
            if (text.isEmpty()) return null
            return Row(
                beginMs = line.begin.coerceAtLeast(0L),
                endMs = line.end,
                text = text,
                words = words,
                translation = NeteaseLyricText.usableTranslation(line.secondary, text)
            )
        }

        /**
         * Gives each separator one spelling, a trailing space on the preceding word, and keeps
         * only syllables that carry visible text. YRC also contains blank syllables that merely
         * time a rest (`"` + ` ` + `Y`); those are spaces only between space-delimited words.
         * Adjacent ASCII syllables form one word, because consumers put a space between them.
         */
        private fun toWords(source: List<LyricWord>): List<Word> {
            val words = ArrayList<Word>(source.size)
            var space = false
            var rest = false
            source.forEach { syllable ->
                val raw = syllable.text.orEmpty().filterNot(NeteaseLyricText::isIgnorable)
                val text = NeteaseLyricText.clean(raw)
                if (text.isEmpty()) {
                    if (raw.any { it.isWhitespace() && it != ' ' }) space = true
                    if (raw.isNotEmpty()) rest = true
                    return@forEach
                }
                val previous = words.lastOrNull()
                if (previous != null) {
                    val before = previous.text.last()
                    val after = text.first()
                    val separated = space || raw.first().isWhitespace() ||
                        rest && NeteaseLyricText.isSpaceDelimitedWord(before) &&
                        NeteaseLyricText.isSpaceDelimitedWord(after)
                    if (separated) {
                        words[words.lastIndex] = previous.copy(text = previous.text + ' ')
                    } else if (NeteaseLyricText.isAsciiWord(before) &&
                        NeteaseLyricText.isAsciiWord(after)
                    ) {
                        words[words.lastIndex] = previous.copy(text = previous.text + text)
                        space = raw.last().isWhitespace()
                        rest = false
                        return@forEach
                    }
                }
                words += Word(syllable.begin, text)
                space = raw.last().isWhitespace()
                rest = false
            }
            return words
        }

        /**
         * Moves the earlier of two crowded rows back, so the row that stays on screen keeps its
         * own start; rows crowded against zero move forward instead. Equal starts in line-timed
         * lyrics are NetEase's bilingual form and stay one group.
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
            starts[0] = starts[0].coerceAtLeast(0L)
            for (index in 1..rows.lastIndex) {
                starts[index] = maxOf(starts[index], starts[index - 1] + distance(index))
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
