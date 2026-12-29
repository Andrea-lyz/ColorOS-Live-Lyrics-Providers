/*
 * Copyright 2026 Proify, Tomakino, Andrea-TB
 * Licensed under the Apache License, Version 2.0
 * http://www.apache.org/licenses/LICENSE-2.0
 */

package io.github.andrealtb.coloroslyrics.provider.core.model

import io.github.andrealtb.coloroslyrics.provider.parser.lrc.model.LyricWord
import io.github.andrealtb.coloroslyrics.provider.parser.lrc.model.RichLyricLine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LyricDocumentTest {

    @Test
    fun separatorsKeepOneSpellingWhereverTheSourcePutsThem() {
        assertEquals("너와 나", text("너와 ", "나"))
        assertEquals("너와 나", text("너와", " ", "나"))
        assertEquals("너와 나", text("너와", " 나"))
        assertEquals("너와 나", text("너와\u3000", " 나 "))
        assertEquals("잼잼 - IU", text("잼잼", " ", "-", " ", "IU"))
        assertEquals("雨下整夜", text("雨", "下", "整", "夜"))
    }

    @Test
    fun wordTextIsExactlyTheRowText() {
        val row = document(wordLine(1_000L, "I'm ", "fallin' ", "into ", "new")).rows.single()
        assertEquals(listOf("I'm ", "fallin' ", "into ", "new"), row.words.map { it.text })
        assertEquals("I'm fallin' into new", row.text)
    }

    @Test
    fun adjacentAsciiWordsFormOneWord() {
        val row = document(wordLine(1_000L, "over", "dramatic ", "and")).rows.single()
        assertEquals(listOf("overdramatic ", "and"), row.words.map { it.text })
        assertEquals(listOf(1_000L, 1_200L), row.words.map { it.beginMs })
    }

    @Test
    fun separatorsMissingFromTheWordsComeFromTheLineText() {
        val row = document(
            wordLine(1_000L, "木星も", "月も", "まわる").copy(text = "木星も 月も\u3000まわる")
        ).rows.single()
        assertEquals("木星も 月も まわる", row.text)
        assertEquals(listOf("木星も ", "月も ", "まわる"), row.words.map { it.text })
    }

    @Test
    fun separatorsMissingFromTheLineTextComeFromTheWords() {
        val row = document(wordLine(1_000L, "너와 ", "나").copy(text = "너와나")).rows.single()
        assertEquals("너와 나", row.text)
    }

    @Test
    fun wordsThatSpellAnotherTextAreTheRowText() {
        val row = document(wordLine(1_000L, "Go ", "now").copy(text = "Go! now")).rows.single()
        assertEquals("Go now", row.text)
    }

    @Test
    fun wordsThatAllStartWithTheRowAreNotWordTiming() {
        val words = listOf("词", "：", "某人").map { LyricWord(0L, 0L, 0L, it) }
        val row = document(
            RichLyricLine(begin = 5_000L, end = 6_000L, text = "词：某人", words = words)
        ).rows.single()
        assertEquals("词：某人", row.text)
        assertTrue(row.words.isEmpty())
    }

    @Test
    fun wordStartsIncreaseAndNeverPrecedeTheRow() {
        val row = document(
            RichLyricLine(
                begin = 2_000L,
                end = 2_000L,
                text = "一二三",
                words = listOf(
                    LyricWord(1_900L, 2_000L, 100L, "一"),
                    LyricWord(2_100L, 2_100L, 0L, "二"),
                    LyricWord(2_100L, 2_300L, 200L, "三")
                )
            )
        ).rows.single()
        assertEquals(listOf(2_000L, 2_100L, 2_101L), row.words.map { it.beginMs })
        assertEquals(2_300L, row.endMs)
    }

    @Test
    fun rowsAreChronologicalAndNeverShareANativeTimestamp() {
        val rows = document(
            wordLine(1_004L, "三"),
            wordLine(1_000L, "一"),
            wordLine(1_000L, "二")
        ).rows
        assertEquals(listOf("一", "二", "三"), rows.map { it.text })
        assertEquals(listOf(984L, 994L, 1_004L), rows.map { it.beginMs })
    }

    @Test
    fun lineTimedRowsKeepBilingualGroupsAndSeparateTheRest() {
        val rows = document(
            line(1_000L, "Hello"),
            line(1_000L, "你好"),
            line(1_050L, "World"),
            line(9_000L, "End")
        ).rows
        assertEquals(listOf(890L, 890L, 1_050L, 9_000L), rows.map { it.beginMs })
    }

    @Test
    fun creditsOverAShortIntroDoNotDelayTheFirstLine() {
        val rows = document(
            line(0L, "Title"), line(40L, "Lyrics by"), line(100L, "Music by"),
            line(210L, "First line"), line(4_000L, "Second line")
        ).rows
        assertEquals(listOf(0L, 70L, 140L, 210L, 4_000L), rows.map { it.beginMs })
        val allAtZero = document(
            line(0L, "One"), line(5L, "Two"), line(10L, "Three"), line(3_000L, "Four")
        ).rows
        assertEquals(listOf(0L, 10L, 20L, 3_000L), allAtZero.map { it.beginMs })
    }

    @Test
    fun lineTimedRowsAreNotDressedUpAsWordTimed() {
        assertEquals("[00:01.045]Line one\n", document(line(1_045L, "Line one")).rawLrc)
    }

    @Test
    fun bracketedLyricTextIsNotReadAsATag() {
        val document = document(line(1_000L, "[Intro]"), line(5_000L, "Line"))
        assertEquals("[Intro]", document.rows.first().text)
        assertTrue(document.displayLrc.startsWith("[00:01.000]\u200B[Intro]\n"))
        assertTrue(document.rawLrc.startsWith("[00:01.000]\u200B[Intro]\n"))
    }

    @Test
    fun unusableTranslationsAndInvisibleRowsAreDropped() {
        val document = document(
            line(1_000L, "one", "//"),
            line(3_000L, "two", " two "),
            line(5_000L, " \u200B\u3000"),
            line(7_000L, "three", "三")
        )
        assertEquals("[00:07.000]三\n", document.translationLrc)
        assertEquals(1, document.translatedRowCount)
        assertEquals(3, document.rows.size)
        assertNull(LyricDocument.of(emptyList()))
        assertNull(LyricDocument.of(listOf(line(0L, " "))))
    }

    private fun text(vararg words: String): String =
        document(wordLine(1_000L, *words)).rows.single().text

    private fun wordLine(begin: Long, vararg words: String): RichLyricLine = RichLyricLine(
        begin = begin,
        end = begin + words.size * 100L,
        text = words.joinToString(""),
        words = words.mapIndexed { index, word ->
            LyricWord(begin + index * 100L, begin + index * 100L + 100L, 100L, word)
        }
    )

    private fun line(begin: Long, text: String, translation: String? = null): RichLyricLine =
        RichLyricLine(begin = begin, end = begin + 500L, text = text, secondary = translation)

    private fun document(vararg lines: RichLyricLine): LyricDocument =
        requireNotNull(LyricDocument.of(lines.toList()))
}
