/*
 * Copyright 2026 Proify, Tomakino, Andrea-TB
 * Licensed under the Apache License, Version 2.0
 * http://www.apache.org/licenses/LICENSE-2.0
 */

package io.github.andrealtb.coloroslyrics.provider.qq

import io.github.andrealtb.coloroslyrics.provider.parser.lrc.model.LyricWord
import io.github.andrealtb.coloroslyrics.provider.parser.lrc.model.RichLyricLine

/**
 * The single lyric document behind every lane of one QQ payload.
 *
 * SystemUI lists the rows of `lyric`, and the word renderer joins them to `rawLyric` by row
 * time and text. A row that finds no partner keeps its slot but is drawn blank. QQ builds its
 * own `lyric` from the same `com.lyricengine.base.k`, but `k.z()` formats times with
 * `mm:ss.SS`, which writes 45 ms as `.45`; every row starting in the first 99 ms of a second
 * is then read up to 891 ms late. The lanes therefore never reuse the host text: all of them
 * are rendered from [rows], so a row has the same start and visible text in each lane.
 *
 * [of] is the only way to build a document and establishes that contract:
 * - every row has visible, canonical text; a word-timed row's text is exactly its joined words;
 * - rows are chronological and far enough apart that no consumer merges two of them;
 * - word starts are strictly increasing and never precede their row.
 */
class QqLyricDocument private constructor(val rows: List<Row>) {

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

    companion object {
        private const val TRANSLATION_PLACEHOLDER = "//"

        /** SystemUI keeps centiseconds, so closer rows would share one native timestamp. */
        private const val WORD_TIMED_ROW_SPACING_MS = 10L

        /** Line-timed parsing reads rows up to 150 ms apart as one bilingual row. */
        private const val LINE_TIMED_ROW_SPACING_MS = 160L

        private val TIME_TAG = Regex("""[\[<][0-9]{1,3}:[0-9]{2}(?:[.:][0-9]{1,3})?[\]>]""")

        /** Returns null when [lines] contain no visible text. */
        fun of(lines: List<RichLyricLine>): QqLyricDocument? =
            lines.sortedBy { it.begin }
                .mapNotNull(::toRow)
                .takeIf { it.isNotEmpty() }
                ?.let { QqLyricDocument(separateRows(it)) }

        private fun toRow(line: RichLyricLine): Row? {
            val source = line.words.orEmpty()
            val words = toWords(source)
            val text = if (words.isEmpty()) clean(line.text) else words.joinToString("") { it.text }
            if (text.isEmpty()) return null
            return Row(
                beginMs = line.begin.coerceAtLeast(0L),
                endMs = maxOf(line.end, source.lastOrNull()?.end ?: 0L),
                text = text,
                words = words,
                translation = clean(line.secondary).takeIf {
                    it.isNotEmpty() && it != TRANSLATION_PLACEHOLDER && it != text
                }
            )
        }

        /**
         * Gives each separator one spelling, a trailing space on the preceding word. Adjacent
         * ASCII words without a separator (`over` + `dramatic`) form one word, because consumers
         * would put a space between them.
         */
        private fun toWords(source: List<LyricWord>): List<Word> {
            val words = ArrayList<Word>(source.size)
            var separated = false
            source.forEach { word ->
                val raw = word.text.orEmpty().filterNot(::isIgnorable)
                val text = clean(raw)
                if (text.isEmpty()) {
                    separated = separated || raw.isNotEmpty()
                    return@forEach
                }
                val previous = words.lastOrNull()
                val joined = previous != null && !separated && !raw.first().isWhitespace()
                separated = raw.last().isWhitespace()
                if (previous != null && joined &&
                    isAsciiWord(previous.text.last()) && isAsciiWord(text.first())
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
         * own start; rows crowded against zero move forward instead. Equal starts in line-timed
         * lyrics are the bilingual LRC form and stay one group.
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

        /**
         * Visible text only: no time tags, no zero-width marks, single ASCII spaces, trimmed.
         * Whitespace is classified per character because `\s` matches U+3000 in Android's ICU
         * regex engine but not on the JVM.
         */
        private fun clean(text: String?): String {
            if (text.isNullOrEmpty()) return ""
            val source = if (text.any { it == '[' || it == '<' }) TIME_TAG.replace(text, "") else text
            return buildString(source.length) {
                var pendingSpace = false
                source.forEach { character ->
                    when {
                        isIgnorable(character) -> Unit
                        character.isWhitespace() -> pendingSpace = isNotEmpty()
                        else -> {
                            if (pendingSpace) append(' ')
                            pendingSpace = false
                            append(character)
                        }
                    }
                }
            }
        }

        private fun isIgnorable(character: Char): Boolean =
            character == '\u200B' || character == '\u2060' || character == '\uFEFF'

        private fun isAsciiWord(character: Char): Boolean =
            character in 'A'..'Z' || character in 'a'..'z' || character in '0'..'9'

        private fun formatTime(ms: Long): String {
            fun pad(value: Long, width: Int) = value.toString().padStart(width, '0')
            return pad(ms / 60_000L, 2) + ':' + pad(ms % 60_000L / 1_000L, 2) + '.' +
                pad(ms % 1_000L, 3)
        }
    }
}
