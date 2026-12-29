/*
 * Copyright 2026 Proify, Tomakino, Andrea-TB
 * Licensed under the Apache License, Version 2.0
 * http://www.apache.org/licenses/LICENSE-2.0
 */

package io.github.andrealtb.coloroslyrics.provider.parser.yrc

import io.github.andrealtb.coloroslyrics.provider.parser.lrc.model.LyricWord
import io.github.andrealtb.coloroslyrics.provider.parser.lrc.model.RichLyricLine
import java.util.regex.Pattern

/**
 * YRC also contains blank syllables. Most merely time a rest (`"` + ` ` + `Y`), so the parser
 * resolves them: one that separates space-delimited words becomes a trailing space on the
 * preceding syllable, any other disappears. Every returned word therefore has visible text.
 */
object YrcParser {
    private val YRC_LINE_HEADER_REGEX = Pattern.compile("\\[\\s*(-?\\d+)\\s*,\\s*(\\d+)\\s*]")
    private val YRC_SYLLABLE_REGEX = Pattern.compile("\\(\\s*(-?\\d+)\\s*,\\s*(\\d+)\\s*,\\s*\\d+\\s*\\)([^()]*)")

    fun parse(raw: String?): List<RichLyricLine> {
        val entries = mutableListOf<RichLyricLine>()
        if (raw.isNullOrBlank()) return entries

        raw.lineSequence().forEach { line ->
            val trimLine = line.trim()
            if (trimLine.isBlank() || trimLine.startsWith("{")) return@forEach

            val headerMatcher = YRC_LINE_HEADER_REGEX.matcher(trimLine)
            if (headerMatcher.find()) {
                val lineStart = headerMatcher.group(1)?.toLongOrNull() ?: 0L
                val lineDuration = headerMatcher.group(2)?.toLongOrNull() ?: 0L
                val lineEnd = lineStart + lineDuration

                val words = mutableListOf<LyricWord>()
                val contentPart = trimLine.substring(headerMatcher.end())
                val wordMatcher = YRC_SYLLABLE_REGEX.matcher(contentPart)

                while (wordMatcher.find()) {
                    val start = wordMatcher.group(1)?.toLongOrNull() ?: 0L
                    val duration = wordMatcher.group(2)?.toLongOrNull() ?: 0L
                    val text = wordMatcher.group(3) ?: ""

                    if (text.isEmpty()) continue

                    words.add(
                        LyricWord(
                            begin = start,
                            end = start + duration,
                            duration = duration,
                            text = text
                        )
                    )
                }

                val safeLineBegin = lineStart.coerceAtLeast(0L)
                val safeLineDuration = lineDuration.coerceAtLeast(0L)
                val safeLineEnd = (safeLineBegin + safeLineDuration).coerceAtLeast(safeLineBegin)
                val sorted = words
                    .map { word ->
                        val clampedBegin = word.begin.coerceAtLeast(safeLineBegin)
                        val clampedDuration = word.duration.coerceAtLeast(0L)
                        word.copy(
                            begin = clampedBegin,
                            duration = clampedDuration,
                            end = (clampedBegin + clampedDuration).coerceAtLeast(clampedBegin)
                        )
                    }
                    .sortedBy { it.begin }
                    .let(::resolveRests)
                entries.add(
                    RichLyricLine(
                        begin = safeLineBegin,
                        end = safeLineEnd,
                        duration = safeLineDuration,
                        text = sorted.joinToString("") { it.text.orEmpty() },
                        words = sorted
                    )
                )
            }
        }

        return entries.sortedBy { it.begin }
    }

    private fun resolveRests(syllables: List<LyricWord>): List<LyricWord> {
        val words = ArrayList<LyricWord>(syllables.size)
        var rest = ""
        syllables.forEach { syllable ->
            val text = syllable.text.orEmpty()
            if (text.none(::isVisible)) {
                rest += text
                return@forEach
            }
            val previous = words.lastOrNull()
            if (previous != null && separatesWords(rest, previous.text.orEmpty(), text)) {
                words[words.lastIndex] = previous.copy(text = previous.text.orEmpty() + ' ')
            }
            words += syllable
            rest = ""
        }
        return words
    }

    /** An ideographic space is written on purpose; an ASCII one only counts between words. */
    private fun separatesWords(rest: String, before: String, after: String): Boolean =
        rest.any { it.isWhitespace() && it != ' ' } ||
            rest.any { it == ' ' } &&
            isSpaceDelimitedWord(before.last(::isVisible)) &&
            isSpaceDelimitedWord(after.first(::isVisible))

    private fun isVisible(character: Char): Boolean =
        !character.isWhitespace() &&
            character != '\u200B' && character != '\u2060' && character != '\uFEFF'

    /** Letters and digits of scripts that separate words with spaces, such as Latin or Hangul. */
    private fun isSpaceDelimitedWord(character: Char): Boolean =
        character.isLetterOrDigit() && !isCjk(character)

    private fun isCjk(character: Char): Boolean =
        character in '\u3000'..'\u31FF' && character !in '\u3130'..'\u318F' ||
            character in '\u3400'..'\u4DBF' ||
            character in '\u4E00'..'\u9FFF' ||
            character in '\uF900'..'\uFAFF' ||
            character in '\uFF66'..'\uFF9F'
}
